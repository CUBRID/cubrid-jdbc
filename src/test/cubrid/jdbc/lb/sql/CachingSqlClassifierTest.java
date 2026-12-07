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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.lb.LbTestSettings;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import org.junit.Test;

public class CachingSqlClassifierTest {

    private static final class CountingClassifier implements SqlClassifier {
        int count;

        @Override
        public SqlClassification classify(final String sql) {
            count++;
            return SqlClassification.READ;
        }
    }

    @Test
    public void secondClassifyReusesCacheForSameSql() {
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
        assertEquals(SqlClassification.READ, cache.classify("SELECT 1"));
        assertEquals(SqlClassification.READ, cache.classify("SELECT 1"));
        assertEquals(1, delegate.count);
    }

    /**
     * The cache is JVM-wide and keyed by the full text, so every distinct bulk INSERT it kept
     * stayed on the heap. A statement that long is classified each time instead.
     */
    @Test
    public void longStatementIsNotKept() {
        StringBuilder bulk = new StringBuilder("INSERT INTO t VALUES (0)");
        while (bulk.length() < 100 * 1024) {
            bulk.append(", (0)");
        }
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);

        cache.classify(bulk.toString());
        cache.classify(bulk.toString());

        assertEquals(2, delegate.count);
    }

    /**
     * r6 m7: a text that may hold a password is classified each time. The cache is JVM-wide, and a
     * password it kept outlived the connection that sent it. r7 m6: the forms are those the engine
     * hides from its logs (hide_password.cpp), and a DBLINK connection string.
     */
    @Test
    public void aTextNamingACredentialIsNotKept() {
        for (String sql :
                new String[] {
                    "CALL login('u', 'pw') ON CLASS db_user",
                    "CREATE USER u PASSWORD 'pw'",
                    "alter user u password 'pw'",
                    "CALL add_user('fred', 's3cret') ON CLASS db_user",
                    "CALL set_password('s3cret') ON (SELECT u FROM db_user u WHERE name = 'F')",
                    "{call dba.login(?, ?)}",
                    "/* c */ CREATE SERVER s (HOST='h', PORT=3300, DBNAME=d, USER=u, PASSWORD='p')",
                    "ALTER SERVER s CHANGE PASSWORD='p'",
                    "SELECT * FROM DBLINK('h:33000:db:u:s3cret:', 'SELECT a FROM t') AS t(a INT)",
                    "SELECT 1; create user u password 'pw'"
                }) {
            CountingClassifier delegate = new CountingClassifier();
            CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
            cache.classify(sql);
            cache.classify(sql);
            assertEquals(sql, 2, delegate.count);
        }
    }

    /**
     * r8 m1: the engine reads a quoted method name as the method, and hides its password too. r9
     * m20: add_user holds neither password nor login, so only the quoted name keeps it out.
     */
    @Test
    public void aCredentialCallWithAQuotedNameIsNotKept() {
        for (String sql :
                new String[] {
                    "CALL \"login\"('u', 'pw') ON CLASS db_user",
                    "CALL [add_user]('fred', 's3cret') ON CLASS db_user",
                    "CALL `set_password`('s3cret') ON CLASS db_user",
                    "{call dba.\"login\"(?, ?)}",
                    "CALL \"add_user\"('fred', 's3cret') ON CLASS db_user",
                    "CALL `add_user`('fred', 's3cret') ON CLASS db_user",
                    "CALL dba.\"add_user\" /* c */ ('fred', 's3cret') ON CLASS db_user"
                }) {
            CountingClassifier delegate = new CountingClassifier();
            CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
            cache.classify(sql);
            cache.classify(sql);
            assertEquals(sql, 2, delegate.count);
        }
    }

    /**
     * r9 m17: a literal as DBLINK's first argument is a connection string whatever it holds: one in
     * double quotes, a string where ansi_quotes is off, or one whose user name holds a quote.
     */
    @Test
    public void aDblinkConnectionStringInAnyQuoteIsNotKept() {
        for (String sql :
                new String[] {
                    "SELECT * FROM DBLINK(\"h:33000:db:u:s3cret:\", 'SELECT a FROM t') AS t(a INT)",
                    "SELECT * FROM DBLINK('h:33000:db:o''b:s3cret:', 'SELECT a FROM t') AS t(a INT)",
                    "SELECT * FROM DBLINK('h:33000:db:o\\'b:s3cret:', 'SELECT a FROM t') AS t(a INT)",
                    "SELECT * FROM DBLINK( /* c */ \"h:33000:db:u:s3cret:\", 'SELECT a') AS t(a INT)"
                }) {
            CountingClassifier delegate = new CountingClassifier();
            CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
            cache.classify(sql);
            cache.classify(sql);
            assertEquals(sql, 2, delegate.count);
        }
    }

    /** r8 m1: a literal in a text that names a password or a login may be one. */
    @Test
    public void aLiteralBesideACredentialWordIsNotKept() {
        for (String sql :
                new String[] {
                    "UPDATE accounts SET password = 's3cret' WHERE id = 1",
                    "INSERT INTO accounts (id, password) VALUES (1, 's3cret')",
                    "UPDATE accounts SET password = \"s3cret\" WHERE id = 1",
                    "SELECT id FROM accounts WHERE last_login < '2026-01-01'"
                }) {
            CountingClassifier delegate = new CountingClassifier();
            CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
            cache.classify(sql);
            cache.classify(sql);
            assertEquals(sql, 2, delegate.count);
        }
    }

    /** r7 m6: a word that only looks like a credential is kept, as any other text is. */
    @Test
    public void aTextOnlyNamingACredentialsColumnIsKept() {
        for (String sql :
                new String[] {
                    "SELECT last_login, password_hash FROM accounts WHERE id = ?",
                    "UPDATE accounts SET password = ? WHERE id = ?",
                    "SELECT * FROM DBLINK(srv1, 'SELECT a FROM t') AS t(a INT)",
                    "CREATE TABLE login_audit (id INT)"
                }) {
            CountingClassifier delegate = new CountingClassifier();
            CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
            cache.classify(sql);
            cache.classify(sql);
            assertEquals(sql, 1, delegate.count);
        }
    }

    /**
     * r6 m7: a generation also rotates on the characters it holds, so distinct literal SQL keeps
     * about a million characters at most instead of 8192 texts of up to 4096 each per generation.
     */
    @Test
    public void aGenerationRotatesOnTheCharactersItHolds() {
        StringBuilder pad = new StringBuilder();
        while (pad.length() < 3990) {
            pad.append('x');
        }
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
        for (int i = 0; i < 300; i++) {
            cache.classify("SELECT '" + pad + "', " + i);
        }
        assertEquals(300, delegate.count);

        cache.classify("SELECT '" + pad + "', 0");

        assertEquals("rotated out by characters, not by count", 301, delegate.count);
    }

    /** r9 m23 (T12): a generation rotated by characters counts its characters from 0 again. */
    @Test
    public void aGenerationRotatedByCharactersKeepsTextsAgain() {
        StringBuilder pad = new StringBuilder();
        while (pad.length() < 3990) {
            pad.append('x');
        }
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8192);
        for (int i = 0; i < 300; i++) {
            cache.classify("SELECT '" + pad + "', " + i);
        }
        final int rotated = delegate.count;

        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 10; i++) {
                cache.classify("SELECT " + i);
            }
        }

        assertEquals("ten short texts, each classified once", 10, delegate.count - rotated);
    }

    @Test
    public void entrySurvivesOneRotationWithoutFullClear() {
        // maxEntries=2: A,B fill the hot generation; C overflows and rotates {A,B,C} to cold.
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 2);
        cache.classify("A");
        cache.classify("B");
        cache.classify("C");
        assertEquals(3, delegate.count);

        // A and B are still cached in the cold generation (no full clear) — no recompute.
        assertEquals(SqlClassification.READ, cache.classify("A"));
        assertEquals(SqlClassification.READ, cache.classify("B"));
        assertEquals(3, delegate.count);
    }

    @Test
    public void promotedEntrySurvivesSecondRotationWhileColdOnlyEntryIsEvicted() {
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 2);
        cache.classify("A");
        cache.classify("B");
        cache.classify("C"); // rotate #1: cold={A,B,C}, hot={}
        assertEquals(3, delegate.count);

        cache.classify("A"); // cold hit -> promote A into hot (no recompute)
        assertEquals(3, delegate.count);

        cache.classify("D");
        cache.classify("E"); // rotate #2: cold={A,D,E}, hot={}; old cold {A,B,C} dropped
        assertEquals(5, delegate.count);

        // B was never promoted, so the second rotation evicts it -> recompute.
        assertEquals(SqlClassification.READ, cache.classify("B"));
        assertEquals(6, delegate.count);

        // A was promoted before rotation #2, so it is still cached -> no recompute.
        assertEquals(SqlClassification.READ, cache.classify("A"));
        assertEquals(6, delegate.count);
    }

    @Test
    public void nullSqlSkipsCache() {
        CountingClassifier delegate = new CountingClassifier();
        CachingSqlClassifier cache = new CachingSqlClassifier(delegate, 8);
        cache.classify(null);
        cache.classify(null);
        assertEquals(2, delegate.count);
    }

    @Test
    public void forConfigMaxZeroDisablesCaching() {
        LoadBalanceSettings cfg =
                LbTestSettings.with(
                        LbTestSettings.defaults(),
                        "sqlClassifyCacheMaxEntries",
                        Integer.valueOf(0));
        assertFalse(SqlClassifierRegistry.forConfig(cfg) instanceof CachingSqlClassifier);
    }

    @Test
    public void forConfigDefaultUsesCachingWrapper() {
        assertTrue(
                SqlClassifierRegistry.forConfig(LbTestSettings.defaults())
                        instanceof CachingSqlClassifier);
    }
}
