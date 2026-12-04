/*
 * Copyright (c) 2016 CUBRID Corporation.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * - Redistributions of source code must retain the above copyright notice,
 *   this list of conditions and the following disclaimer.
 *
 * - Redistributions in binary form must reproduce the above copyright notice,
 *   this list of conditions and the following disclaimer in the documentation
 *   and/or other materials provided with the distribution.
 *
 * - Neither the name of the <ORGANIZATION> nor the names of its contributors
 *   may be used to endorse or promote products derived from this software without
 *   specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA,
 * OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY
 * OF SUCH DAMAGE.
 *
 */

package cubrid.jdbc.lb.sql;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Variables an {@code INTO v} / {@code TO v} clause assigns, and whether a statement names one.
 *
 * <p>{@code SELECT ... INTO v}, {@code INSERT ... INTO v} (the new row's OID), {@code CALL f() INTO
 * v}, {@code EVALUATE e INTO v} and {@code GET ... INTO v} create a variable in the server session
 * of the connection that ran them, so a later read that names it ({@code SELECT v}, {@code
 * TABLE(v)}) must run on that connection. Names are compared upper-cased, as CUBRID compares
 * identifiers.
 */
public final class IntoVariables {

    /** Leading verbs whose statement can end in an {@code INTO}/{@code TO} variable clause. */
    private static final Set<String> ASSIGNING =
            new HashSet<String>(
                    Arrays.asList(
                            "SELECT", "WITH", "INSERT", "REPLACE", "CALL", "EVALUATE", "GET"));

    private IntoVariables() {}

    /**
     * Names the top-level {@code INTO}/{@code TO} clause of each statement in {@code sql} assigns.
     * The {@code INTO} right after a leading {@code INSERT}/{@code REPLACE} names the table, not a
     * variable.
     *
     * @param sql the statement text as the application sent it
     * @param allStatements whether the call runs every statement, as {@code execute} does, or the
     *     first only
     * @return upper-cased names without a leading {@code :}; empty when there are none
     */
    public static Set<String> assignedBy(final String sql, final boolean allStatements) {
        final Set<String> read = assignedByReading(sql, allStatements);
        if (sql == null || sql.indexOf('\\') < 0) {
            return read;
        }
        // As the classifier reads it: no_backslash_escapes is the server's, so both ways.
        final String escaped = SqlLexer.withBackslashEscapes(sql);
        if (escaped == null || escaped.equals(sql)) {
            return read;
        }
        final Set<String> both = new LinkedHashSet<String>(read);
        both.addAll(assignedByReading(escaped, allStatements));
        return both;
    }

    private static Set<String> assignedByReading(final String sql, final boolean allStatements) {
        if (sql == null) {
            return Collections.emptySet();
        }

        Set<String> names = null;
        int start = 0;
        while (start <= sql.length()) {
            final int end = SqlLexer.statementEnd(sql, start);
            names = assignedIn(sql, start, end, names);
            if (!allStatements && SqlLexer.skipWhitespaceAndComments(sql, start) < end) {
                break;
            }
            start = end + 1;
        }
        return names == null ? Collections.<String>emptySet() : names;
    }

    /**
     * {@code found} with what the statement {@code [start, stop)} assigns added. A routine being
     * created starts with CREATE, so nothing its body holds is read as assigned.
     */
    private static Set<String> assignedIn(
            final String sql, final int start, final int stop, final Set<String> found) {
        Set<String> names = found;
        int depth = 0;
        int words = 0;
        boolean assigning = false;
        boolean insert = false;
        // 0: not in a list, 1: a name is expected (after INTO/TO or ','), 2: after a name
        int list = 0;
        int i = start;
        while (i < stop) {
            final char c = sql.charAt(i);
            final int after = SqlLexer.skipCommentOrQuoted(sql, i);
            if (after != i) {
                if (KeywordSqlClassifier.isQuotedIdentifierStart(c) && depth == 0 && list == 1) {
                    names = add(names, sql.substring(i + 1, after - 1));
                    list = 2;
                } else if (c == '\'' || KeywordSqlClassifier.isQuotedIdentifierStart(c)) {
                    list = 0;
                }
                i = after;
                continue;
            }

            if (KeywordSqlClassifier.isIdentifierStart(c)) {
                final int end = KeywordSqlClassifier.scanIdentifierEnd(sql, i);
                if (depth == 0) {
                    final String word = sql.substring(i, end).toUpperCase(Locale.ROOT);
                    if (words++ == 0) {
                        assigning = ASSIGNING.contains(word);
                        insert = "INSERT".equals(word) || "REPLACE".equals(word);
                    }
                    if (list == 1) {
                        names = add(names, word);
                        list = 2;
                    } else {
                        final boolean into = "INTO".equals(word) || "TO".equals(word);
                        list = assigning && into && !(insert && words == 2) ? 1 : 0;
                    }
                }
                i = end;
                continue;
            }

            if (c == '(') {
                depth++;
                list = 0;
            } else if (c == ')') {
                depth = Math.max(0, depth - 1);
                list = 0;
            } else if (c == ',' && list == 2) {
                list = 1;
            } else if (!(c == ':' && list == 1) && !Character.isWhitespace(c)) {
                list = 0;
            }
            i++;
        }

        return names;
    }

    /**
     * Names {@code DROP VARIABLE v[, ...]} removes. {@code DEALLOCATE/DROP VARIABLE @v} drops a
     * session variable, a namespace an {@code INTO/TO} clause never writes, so it names none. A
     * dropped name's reads leave RW, so only a drop both readings of a backslash find counts.
     *
     * @param sql the statement text as the application sent it
     * @param allStatements whether the call runs every statement, as {@code execute} does, or the
     *     first only
     * @return upper-cased names; empty for any other statement
     */
    public static Set<String> droppedBy(final String sql, final boolean allStatements) {
        final Set<String> read = droppedByReading(sql, allStatements);
        if (read.isEmpty() || sql.indexOf('\\') < 0) {
            return read;
        }
        final String escaped = SqlLexer.withBackslashEscapes(sql);
        if (escaped == null || escaped.equals(sql)) {
            return read;
        }
        final Set<String> both = new LinkedHashSet<String>(read);
        both.retainAll(droppedByReading(escaped, allStatements));
        return both;
    }

    private static Set<String> droppedByReading(final String sql, final boolean allStatements) {
        if (sql == null) {
            return Collections.emptySet();
        }

        Set<String> names = null;
        int start = 0;
        while (start <= sql.length()) {
            final int end = SqlLexer.statementEnd(sql, start);
            names = droppedIn(sql, start, end, names);
            if (!allStatements && SqlLexer.skipWhitespaceAndComments(sql, start) < end) {
                break;
            }
            start = end + 1;
        }
        return names == null ? Collections.<String>emptySet() : names;
    }

    /** {@code found} with what the statement {@code [start, stop)} drops added. */
    private static Set<String> droppedIn(
            final String sql, final int start, final int stop, final Set<String> found) {
        Set<String> names = found;
        String first = null;
        int words = 0;
        boolean drop = false;
        boolean sessionVariable = false;
        int i = start;
        while (i < stop) {
            final char c = sql.charAt(i);
            final int after = SqlLexer.skipCommentOrQuoted(sql, i);
            if (after != i) {
                if (drop && KeywordSqlClassifier.isQuotedIdentifierStart(c)) {
                    if (!sessionVariable) {
                        names = add(names, sql.substring(i + 1, after - 1));
                    }
                    sessionVariable = false;
                }
                i = after;
                continue;
            }

            if (KeywordSqlClassifier.isIdentifierStart(c)) {
                final int end = KeywordSqlClassifier.scanIdentifierEnd(sql, i);
                final String word = sql.substring(i, end).toUpperCase(Locale.ROOT);
                if (++words == 1) {
                    first = word;
                } else if (words == 2) {
                    drop = "DROP".equals(first) && "VARIABLE".equals(word);
                } else if (drop) {
                    if (!sessionVariable) {
                        names = add(names, word);
                    }
                    sessionVariable = false;
                }
                i = end;
                continue;
            }

            if (c == '@') {
                sessionVariable = true;
            }
            i++;
        }

        return names;
    }

    /**
     * Names a string that failed may still have assigned: CUBRID keeps what its statements before
     * the failing one did, and which of them ran is not known. One statement that failed assigned
     * nothing, as does a call that runs only the first statement.
     *
     * @param sql the statement text as the application sent it
     * @param allStatements whether the call runs every statement, as {@code execute} does, or the
     *     first only
     * @return upper-cased names; empty for a single statement
     */
    public static Set<String> assignedIfFailed(final String sql, final boolean allStatements) {
        return allStatements && sql != null && severalStatements(sql)
                ? assignedBy(sql, true)
                : Collections.<String>emptySet();
    }

    /** Whether {@code sql} holds more than one statement. */
    private static boolean severalStatements(final String sql) {
        final int len = sql.length();
        int statements = 0;
        int i = 0;
        while (i < len) {
            i = SqlLexer.skipWhitespaceAndComments(sql, i);
            if (i < len && sql.charAt(i) != ';' && ++statements > 1) {
                return true;
            }
            i = SqlLexer.statementEnd(sql, i) + 1;
        }
        return false;
    }

    /**
     * Whether {@code sql} names one of {@code upperNames} as an identifier. Literals and comments
     * do not count, nor does a name after {@code .}, which is a column of a table. A reference
     * keeps the read on RW, so one either reading of a backslash finds counts (r9 m2).
     *
     * @param sql the statement text
     * @param upperNames upper-cased variable names
     * @return whether any of them appears
     */
    public static boolean isReferencedIn(final String sql, final Set<String> upperNames) {
        if (sql == null || upperNames.isEmpty()) {
            return false;
        }
        if (isReferencedInReading(sql, upperNames)) {
            return true;
        }
        if (sql.indexOf('\\') < 0) {
            return false;
        }
        final String escaped = SqlLexer.withBackslashEscapes(sql);
        return escaped != null
                && !escaped.equals(sql)
                && isReferencedInReading(escaped, upperNames);
    }

    private static boolean isReferencedInReading(final String sql, final Set<String> upperNames) {
        final int len = sql.length();
        boolean afterDot = false;
        int i = 0;
        while (i < len) {
            final char c = sql.charAt(i);
            final int after = SqlLexer.skipCommentOrQuoted(sql, i);
            if (after != i) {
                if (KeywordSqlClassifier.isQuotedIdentifierStart(c)) {
                    final String name = sql.substring(i + 1, after - 1).toUpperCase(Locale.ROOT);
                    if (!afterDot && upperNames.contains(name)) {
                        return true;
                    }
                    afterDot = false;
                } else if (c == '\'') {
                    afterDot = false;
                }
                i = after;
                continue;
            }

            if (KeywordSqlClassifier.isIdentifierStart(c)) {
                final int end = KeywordSqlClassifier.scanIdentifierEnd(sql, i);
                final String name = sql.substring(i, end).toUpperCase(Locale.ROOT);
                if (!afterDot && upperNames.contains(name)) {
                    return true;
                }
                afterDot = false;
                i = end;
                continue;
            }

            if (c == '.') {
                afterDot = true;
            } else if (!Character.isWhitespace(c)) {
                afterDot = false;
            }
            i++;
        }

        return false;
    }

    private static Set<String> add(final Set<String> names, final String name) {
        final Set<String> out = names == null ? new HashSet<String>() : names;
        out.add(name.toUpperCase(Locale.ROOT));
        return out;
    }
}
