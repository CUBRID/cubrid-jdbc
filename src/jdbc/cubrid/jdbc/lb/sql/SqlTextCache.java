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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe, bounded map from the exact SQL text to a value worked out from it. Shared by the
 * classification cache and {@link SqlFacts}, so the eviction rule is written once.
 *
 * <p>Eviction rotates two generations instead of wiping the cache. New entries go into the
 * <em>hot</em> generation; when it reaches {@code maxEntries} or {@code GENERATION_CHARS} it
 * becomes <em>cold</em> and an empty hot generation takes over. Lookups try hot, then cold, and a
 * cold hit is promoted back to hot, so a frequently used entry survives rotations. Each rotation
 * drops at most one generation, and the cache holds roughly two generations at most.
 *
 * <p>A text that may hold a password is worked out each time and never kept: its credential would
 * outlive the connection on this JVM-wide heap (core keeps a statement's text no longer than the
 * statement and its connection).
 *
 * <p>The hot fill level is an {@link AtomicInteger}, so a miss needs no {@code size()} scan of the
 * map. Under concurrency the count is approximate: it only decides when to rotate, never what a
 * lookup returns.
 *
 * @param <V> the value kept for a text
 */
final class SqlTextCache<V> {
    /** Works out the value for a text the cache does not hold. */
    interface Source<V> {
        V of(String sql);
    }

    private static final int MIN_MAP_INITIAL_CAPACITY = 16;
    private static final int MAX_MAP_INITIAL_CAPACITY = 4096;
    // Longer statements are worked out each time: the cache is JVM-wide and keyed by the full text,
    // so keeping distinct bulk INSERTs would hold megabytes of SQL each. One scan costs little next
    // to sending that much.
    private static final int MAX_CACHED_SQL_LENGTH = 4096;
    // The text one generation holds, whatever its count: distinct literal SQL filled 8192 entries
    // of up to 4096 characters each.
    private static final int GENERATION_CHARS = 500000;
    private final int maxEntries;
    private final int initialCapacity;
    private final AtomicInteger hotCount = new AtomicInteger();
    private final AtomicInteger hotChars = new AtomicInteger();
    private volatile ConcurrentHashMap<String, V> hot;
    private volatile ConcurrentHashMap<String, V> cold;

    SqlTextCache(final int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
        this.initialCapacity = mapInitialCapacity(maxEntries);
        this.hot = new ConcurrentHashMap<String, V>(initialCapacity);
        this.cold = new ConcurrentHashMap<String, V>(initialCapacity);
    }

    private static int mapInitialCapacity(final int maxEntries) {
        int initial = maxEntries < MIN_MAP_INITIAL_CAPACITY ? MIN_MAP_INITIAL_CAPACITY : maxEntries;
        if (initial > MAX_MAP_INITIAL_CAPACITY) {
            initial = MAX_MAP_INITIAL_CAPACITY;
        }

        return initial;
    }

    V get(final String sql, final Source<V> source) {
        if (sql == null || sql.length() > MAX_CACHED_SQL_LENGTH) {
            return source.of(sql);
        }

        V hit = hot.get(sql);
        if (hit != null) {
            return hit;
        }

        hit = cold.get(sql);
        if (hit != null) {
            store(sql, hit); // promote into hot so it survives the next rotation
            return hit;
        }

        V computed = source.of(sql);
        if (!namesACredential(sql)) {
            store(sql, computed);
        }

        return computed;
    }

    private void store(final String sql, final V value) {
        if (hot.putIfAbsent(sql, value) == null
                && (hotCount.incrementAndGet() > maxEntries
                        || hotChars.addAndGet(sql.length()) > GENERATION_CHARS)) {
            rotate();
        }
    }

    private synchronized void rotate() {
        if (hotCount.get() <= maxEntries && hotChars.get() <= GENERATION_CHARS) {
            return; // another thread already rotated
        }
        cold = hot;
        hot = new ConcurrentHashMap<String, V>(initialCapacity);
        hotCount.set(0);
        hotChars.set(0);
    }

    /**
     * Whether {@code sql} may hold a password: a literal beside the word password or login (r8 m1);
     * a call of add_user, set_password or login, its name quoted or not, or CREATE or ALTER USER or
     * SERVER, the forms the engine hides from its logs (hide_password.cpp); or a DBLINK connection
     * string ({@code 'host:port:db:user:password:'}). A credential column read with no literal is
     * kept (r7 m6).
     */
    private static boolean namesACredential(final String sql) {
        // Either quote, as hide_password reads a literal: '"' is one where ansi_quotes is off.
        if ((sql.indexOf('\'') >= 0 || sql.indexOf('"') >= 0)
                && (holdsIgnoreCase(sql, "password") || holdsIgnoreCase(sql, "login"))) {
            return true;
        }
        final int len = sql.length();
        for (int start = 0; start < len; start++) {
            if (!isWordChar(sql.charAt(start)) || start > 0 && isWordChar(sql.charAt(start - 1))) {
                continue;
            }
            int end = start;
            while (end < len && isWordChar(sql.charAt(end))) {
                end++;
            }
            // "add_user"(, [add_user](, `add_user`(: the engine calls the method the quotes name.
            final boolean quoted =
                    start > 0 && end < len && closes(sql.charAt(start - 1), sql.charAt(end));
            final int next = SqlLexer.skipWhitespaceAndComments(sql, quoted ? end + 1 : end);
            final boolean call = next < len && sql.charAt(next) == '(';
            if (call && (is(sql, start, end, "add_user") || is(sql, start, end, "login"))
                    || call && sql.regionMatches(true, start, "set_password", 0, 12)
                    || (is(sql, start, end, "create") || is(sql, start, end, "alter"))
                            && (is(sql, next, wordEnd(sql, next), "user")
                                    || is(sql, next, wordEnd(sql, next), "server"))
                    || call && is(sql, start, end, "dblink") && holdsAConnectionString(sql, next)) {
                return true;
            }
            start = end;
        }
        return false;
    }

    /** Whether the argument list opening at {@code open} starts with a literal of four ':'. */
    private static boolean holdsAConnectionString(final String sql, final int open) {
        final int quote = SqlLexer.skipWhitespaceAndComments(sql, open + 1);
        if (quote >= sql.length() || sql.charAt(quote) != '\'') {
            return false;
        }
        int colons = 0;
        for (int i = quote + 1; i < sql.length() && sql.charAt(i) != '\''; i++) {
            if (sql.charAt(i) == ':') {
                colons++;
            }
        }
        return colons >= 4;
    }

    private static boolean holdsIgnoreCase(final String sql, final String word) {
        for (int i = 0, last = sql.length() - word.length(); i <= last; i++) {
            if (sql.regionMatches(true, i, word, 0, word.length())) {
                return true;
            }
        }
        return false;
    }

    /** The delimiters of a quoted identifier, as the engine's lexer pairs them. */
    private static boolean closes(final char open, final char close) {
        return open == '"' && close == '"'
                || open == '[' && close == ']'
                || open == '`' && close == '`';
    }

    private static boolean isWordChar(final char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }

    private static int wordEnd(final String sql, final int start) {
        int end = start;
        while (end < sql.length() && isWordChar(sql.charAt(end))) {
            end++;
        }
        return end;
    }

    private static boolean is(final String sql, final int start, final int end, final String word) {
        return end - start == word.length() && sql.regionMatches(true, start, word, 0, end - start);
    }
}
