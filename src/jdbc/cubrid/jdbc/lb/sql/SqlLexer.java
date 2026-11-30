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

/**
 * Shared single-pass lexer for the minimal SQL lexical structure routing decisions depend on.
 *
 * <p>Both {@link KeywordSqlClassifier} (which scans the whole statement) and {@link HintParser}
 * (which locates the top-level {@code SELECT}) must skip the same comment and quoted regions, so a
 * keyword or hint hidden in a string, identifier, or comment is treated the same way. One
 * implementation keeps the two from drifting apart on quoting rules.
 *
 * <p>Recognized regions:
 *
 * <ul>
 *   <li>line comment {@code -- ...} or {@code // ...} (CUBRID supports both) to end of line
 *   <li>block comment {@code /* ... *}{@code /}
 *   <li>single-quoted string literal {@code '...'} with {@code ''} escape
 *   <li>double-quoted identifier {@code "..."} with {@code ""} escape
 *   <li>CUBRID bracket-quoted identifier {@code [...]} (no escape)
 *   <li>backtick-quoted identifier {@code `...`} (no escape)
 * </ul>
 *
 * <p>An unterminated region runs to the end of the input. A caller that treats an unterminated
 * comment as a syntax error sees the same end position and simply finds no further tokens.
 */
final class SqlLexer {
    private SqlLexer() {}

    /**
     * If a comment or quoted region begins at {@code pos}, returns the index one past its end;
     * otherwise returns {@code pos} unchanged.
     *
     * @param sql SQL text being scanned
     * @param pos index to test
     * @return index one past the skipped region, or {@code pos} if none begins there
     */
    static int skipCommentOrQuoted(final String sql, final int pos) {
        final int afterComment = skipComment(sql, pos);
        if (afterComment != pos) {
            return afterComment;
        }

        return skipQuoted(sql, pos);
    }

    /**
     * {@code sql} as a server with {@code no_backslash_escapes=no} reads it, rewritten so the
     * default scan reads it the same way: each backslash escape inside a quoted string becomes two
     * plain characters. This scanner cannot know that setting, so a caller classifies both.
     *
     * @param sql the statement text
     * @return the rewritten text, or {@code null} if a string does not close in that reading, which
     *     such a server rejects as a syntax error
     */
    static String withBackslashEscapes(final String sql) {
        final char[] text = sql.toCharArray();
        final int len = text.length;
        int i = 0;
        while (i < len) {
            final char quote = text[i];
            // Only a string: the server reads a backslash in a quoted identifier as a plain
            // character, so the default scan already reads it as that server does.
            if (quote != '\'') {
                final int after = skipCommentOrQuoted(sql, i);
                i = after == i ? i + 1 : after;
                continue;
            }
            int p = i + 1;
            while (true) {
                if (p >= len) {
                    return null;
                }
                if (text[p] == '\\' && p + 1 < len) {
                    text[p] = '_';
                    text[p + 1] = '_';
                    p += 2;
                } else if (text[p] == quote && p + 1 < len && text[p + 1] == quote) {
                    p += 2;
                } else if (text[p++] == quote) {
                    break;
                }
            }
            i = p;
        }

        return new String(text);
    }

    /**
     * Advances past leading whitespace and comments from {@code pos}. Quoted regions are not
     * skipped: a string or identifier is where a statement token begins.
     *
     * @param sql SQL text being scanned
     * @param pos index to start from
     * @return index of the first character that is neither whitespace nor part of a comment
     */
    static int skipWhitespaceAndComments(final String sql, int pos) {
        final int len = sql.length();

        while (pos < len) {
            if (Character.isWhitespace(sql.charAt(pos))) {
                pos++;
                continue;
            }

            final int afterComment = skipComment(sql, pos);
            if (afterComment != pos) {
                pos = afterComment;
                continue;
            }

            break;
        }

        return pos;
    }

    /**
     * Index of the {@code ;} that ends the statement starting at {@code from}, or the text's
     * length. A routine being created is one statement whatever {@code ;} its body holds, as the
     * server's lexer reads it ({@code csql_lexer.l} PLCSQL_TEXT).
     *
     * @param sql SQL text being scanned
     * @param from where the statement starts
     * @return the index of its {@code ;}, or {@code sql.length()}
     */
    static int statementEnd(final String sql, final int from) {
        final int len = sql.length();
        int i = routineBodyEnd(sql, from);
        while (i < len) {
            final int after = skipCommentOrQuoted(sql, i);
            if (after != i) {
                i = after;
            } else if (sql.charAt(i) == ';') {
                return i;
            } else {
                i++;
            }
        }
        return len;
    }

    /**
     * Whether the statement starting at {@code from} creates a stored routine ({@code CREATE [OR
     * REPLACE] PROCEDURE|FUNCTION}). The server compiles its body and runs none of it.
     *
     * @param sql SQL text being scanned
     * @param from where the statement starts
     * @return whether it does
     */
    static boolean createsARoutine(final String sql, final int from) {
        return afterRoutineKeyword(sql, from) >= 0;
    }

    /** Index just past PROCEDURE/FUNCTION of a statement that creates a routine, or -1. */
    private static int afterRoutineKeyword(final String sql, final int from) {
        int i = skipWhitespaceAndComments(sql, from);
        int end = wordEnd(sql, i);
        if (!isWord(sql, i, end, "CREATE")) {
            return -1;
        }
        i = skipWhitespaceAndComments(sql, end);
        end = wordEnd(sql, i);
        if (isWord(sql, i, end, "OR")) {
            i = skipWhitespaceAndComments(sql, end);
            end = wordEnd(sql, i);
            if (!isWord(sql, i, end, "REPLACE")) {
                return -1;
            }
            i = skipWhitespaceAndComments(sql, end);
            end = wordEnd(sql, i);
        }
        return isWord(sql, i, end, "PROCEDURE") || isWord(sql, i, end, "FUNCTION") ? end : -1;
    }

    /**
     * Where the server's lexer is past the body of a routine the statement at {@code from} creates,
     * or {@code from} when it creates none or one with no body. The body starts at the first AS or
     * IS after PROCEDURE/FUNCTION, wherever that stands, as the lexer switches there.
     */
    private static int routineBodyEnd(final String sql, final int from) {
        int i = afterRoutineKeyword(sql, from);
        if (i < 0) {
            return from;
        }
        final int len = sql.length();
        while (i < len && sql.charAt(i) != ';') {
            final int after = skipCommentOrQuoted(sql, i);
            final int end = wordEnd(sql, i);
            if (after != i) {
                i = after;
            } else if (end == i) {
                i++;
            } else if (isWord(sql, i, end, "AS") || isWord(sql, i, end, "IS")) {
                return plcsqlBodyEnd(sql, end);
            } else {
                i = end;
            }
        }
        return from;
    }

    /**
     * As the server's lexer reads a routine from just past its AS/IS: LANGUAGE JAVA has no body. A
     * PL/CSQL body ends at the END that closes its outermost block. BEGIN, IF, LOOP and CASE open a
     * block, END [IF|CASE|LOOP] closes one, and a local PROCEDURE/FUNCTION or a CASE outside any
     * block nests one level more. A body that never closes runs to the end of the text.
     */
    private static int plcsqlBodyEnd(final String sql, final int afterAsIs) {
        int i = skipWhitespaceAndComments(sql, afterAsIs);
        int end = bodyWordEnd(sql, i);
        while (isWord(sql, i, end, "LANGUAGE")) {
            i = skipWhitespaceAndComments(sql, end);
            end = bodyWordEnd(sql, i);
        }
        if (isWord(sql, i, end, "JAVA")) {
            return end;
        }
        if (isWord(sql, i, end, "PLCSQL")) {
            i = end;
        }
        final int len = sql.length();
        int blocks = 0;
        int nesting = 0;
        while (i < len) {
            final int after = skipCommentOrQuoted(sql, i);
            if (after != i) {
                i = after;
                continue;
            }
            end = bodyWordEnd(sql, i);
            if (end == i) {
                i++;
                continue;
            }
            if (isWord(sql, i, end, "BEGIN")
                    || isWord(sql, i, end, "IF")
                    || isWord(sql, i, end, "LOOP")) {
                blocks++;
            } else if (isWord(sql, i, end, "CASE")) {
                nesting += blocks == 0 ? 1 : 0;
                blocks++;
            } else if (isWord(sql, i, end, "PROCEDURE") || isWord(sql, i, end, "FUNCTION")) {
                nesting += blocks == 0 ? 1 : 0;
            } else if (isWord(sql, i, end, "END")) {
                end = afterEndOf(sql, end);
                blocks = Math.max(0, blocks - 1);
                if (blocks == 0 && --nesting < 0) {
                    return end;
                }
            }
            i = end;
        }
        return len;
    }

    /** Past the IF, CASE or LOOP that white space alone separates from END, as one token. */
    private static int afterEndOf(final String sql, final int afterEnd) {
        int p = afterEnd;
        while (p < sql.length() && " \t\r\n".indexOf(sql.charAt(p)) >= 0) {
            p++;
        }
        if (p > afterEnd) {
            for (String kind : new String[] {"IF", "CASE", "LOOP"}) {
                final int end = p + kind.length();
                if (end <= sql.length() && isWord(sql, p, end, kind)) {
                    return end;
                }
            }
        }
        return afterEnd;
    }

    /** End of the identifier the server reads at {@code pos} outside a routine body, or pos. */
    private static int wordEnd(final String sql, final int pos) {
        return pos < sql.length() && KeywordSqlClassifier.isIdentifierStart(sql.charAt(pos))
                ? KeywordSqlClassifier.scanIdentifierEnd(sql, pos)
                : pos;
    }

    /** End of the word the server reads at {@code pos} in a routine body, [A-Za-z0-9_]+, or pos. */
    private static int bodyWordEnd(final String sql, final int pos) {
        int p = pos;
        while (p < sql.length()) {
            final char c = sql.charAt(p);
            if (!(c >= 'A' && c <= 'Z'
                    || c >= 'a' && c <= 'z'
                    || c >= '0' && c <= '9'
                    || c == '_')) {
                break;
            }
            p++;
        }
        return p;
    }

    /** Whether {@code [start, end)} is {@code upper} in ASCII letters of either case. */
    private static boolean isWord(
            final String sql, final int start, final int end, final String upper) {
        if (end - start != upper.length()) {
            return false;
        }
        for (int k = 0; k < upper.length(); k++) {
            final char c = sql.charAt(start + k);
            if ((c >= 'a' && c <= 'z' ? (char) (c - 'a' + 'A') : c) != upper.charAt(k)) {
                return false;
            }
        }
        return true;
    }

    /**
     * End of a line/block comment beginning at {@code pos}, or {@code pos} if none begins there.
     */
    private static int skipComment(final String sql, final int pos) {
        final int len = sql.length();
        if (pos + 1 >= len) {
            return pos;
        }

        final char c = sql.charAt(pos);
        // line comment: -- or // (CUBRID supports both). The second char equals the first, so /* is
        // not swallowed here and falls to the block-comment branch below.
        if ((c == '-' || c == '/') && sql.charAt(pos + 1) == c) {
            int p = pos + 2;
            while (p < len && sql.charAt(p) != '\n' && sql.charAt(p) != '\r') {
                p++;
            }
            return p;
        }

        if (c == '/' && sql.charAt(pos + 1) == '*') {
            int p = pos + 2;
            while (p + 1 < len && !(sql.charAt(p) == '*' && sql.charAt(p + 1) == '/')) {
                p++;
            }
            if (p + 1 >= len) {
                return len;
            }
            return p + 2;
        }

        return pos;
    }

    /** End of a quoted string/identifier beginning at {@code pos}, or {@code pos} if none. */
    private static int skipQuoted(final String sql, final int pos) {
        final int len = sql.length();
        if (pos >= len) {
            return pos;
        }

        final char c = sql.charAt(pos);

        // single-quoted string ('' escape) and double-quoted identifier ("" escape).
        if (c == '\'' || c == '"') {
            int p = pos + 1;
            while (p < len) {
                if (sql.charAt(p) == c) {
                    if (p + 1 < len && sql.charAt(p + 1) == c) {
                        p += 2;
                        continue;
                    }
                    return p + 1;
                }
                p++;
            }
            return len;
        }

        // CUBRID bracket-quoted identifier [..] and MySQL-compat backtick-quoted identifier `..`.
        // Neither uses delimiter-doubling as an escape.
        if (c == '[' || c == '`') {
            final char close = c == '[' ? ']' : '`';
            int p = pos + 1;
            while (p < len && sql.charAt(p) != close) {
                p++;
            }
            return p < len ? p + 1 : len;
        }

        return pos;
    }
}
