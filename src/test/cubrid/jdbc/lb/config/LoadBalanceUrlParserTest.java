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

package cubrid.jdbc.lb.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.lb.config.LoadBalanceUrlParser.HostToken;
import cubrid.jdbc.lb.config.LoadBalanceUrlParser.ParsedUrl;
import cubrid.jdbc.lb.config.LoadBalanceUrlParser.ReplicaToken;
import java.sql.SQLException;
import org.junit.Test;

public class LoadBalanceUrlParserTest {

    /** A password may hold a '?' in the full {@code db:user:pw:} form, as in a classic URL. */
    @Test
    public void questionMarkInTheFullCredentialFormIsPartOfThePassword() throws SQLException {
        ParsedUrl p = LoadBalanceUrlParser.parse("jdbc:cubrid:loadbalance://h1/tdb:u:Pa?zz=Q9x:");
        assertEquals("u", p.getUser());
        assertEquals("Pa?zz=Q9x", p.getPassword());
        assertTrue(p.getOptions().isEmpty());

        p =
                LoadBalanceUrlParser.parse(
                        "jdbc:cubrid:loadbalance://h1/tdb:u:Pa?z:?readWeight=slave:1");
        assertEquals("Pa?z", p.getPassword());
        assertEquals("slave:1", p.getOptions().get("readWeight"));
    }

    /** A parse error quotes the URL - never with its password, which then reaches every log. */
    @Test
    public void parseErrorDoesNotQuoteThePassword() {
        String[] malformed = {
            "jdbc:cubrid:loadbalance://node1,,node2/testdb:dba:s3cret:",
            "jdbc:cubrid:loadbalance://node1,node2/testdb:dba:s3cret:extra",
            // No '/<db>' at all, or a '/' only in an option value
            "jdbc:cubrid:loadbalance://node1:33000:testdb:dba:s3cret:",
            "jdbc:cubrid:loadbalance://node1:33000:testdb:dba:s3cret:?charSet=a/b:::",
            // r7 m5: a '?' in that password, a '&' in a trustStorePassword
            "jdbc:cubrid:loadbalance://node1:33000:testdb:dba:ab?s3cret:",
            "jdbc:cubrid:loadbalance://node1:99999/testdb:dba:pw:?trustStorePassword=ab&s3cret"
        };
        for (String url : malformed) {
            try {
                LoadBalanceUrlParser.parse(url);
                fail("must be refused: " + url);
            } catch (SQLException e) {
                assertFalse(e.getMessage(), e.getMessage().contains("s3cret"));
                assertTrue(
                        "still quoted, masked: " + e.getMessage(),
                        e.getMessage().contains("********"));
            }
        }
    }

    /**
     * m31: a user:password@ in front of a host quoted its password in the host token, the URL and
     * the port error's cause. A '/' in that password moves part of it into the database name.
     */
    @Test
    public void userInfoInFrontOfAHostIsNotQuotedInTheError() {
        String[] malformed = {
            "jdbc:cubrid:loadbalance://dba:S3cret@127.0.0.1:1:2/db",
            "jdbc:cubrid:loadbalance://dba:S3cret@127.0.0.1/db:::",
            "jdbc:cubrid:loadbalance://node1,dba:S3cret@node2/db:::?readWeight=slave:1",
            "jdbc:cubrid:loadbalance://dba:a/S3cret@127.0.0.1/db:::",
            "jdbc:cubrid:loadbalance://dba:123/S3cret@127.0.0.1/db:::"
        };
        for (String url : malformed) {
            try {
                LoadBalanceUrlParser.parse(url);
                fail("must be refused: " + url);
            } catch (SQLException e) {
                assertFalse(e.getMessage(), e.getMessage().contains("S3cret"));
                for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
                    assertFalse(String.valueOf(t), String.valueOf(t).contains("S3cret"));
                }
                assertTrue(e.getMessage(), e.getMessage().contains("loadbalance://********"));
            }
        }
    }

    /**
     * r5 m11: an '@' and a '?' in a user or password written after the database, in the right
     * place, with another mistake elsewhere. The error names that mistake and quotes none of the
     * password.
     */
    @Test
    public void anAtInTheCredentialsAfterTheDatabaseKeepsTheRealErrorAndHidesThePassword() {
        final String[][] cases = {
            {
                "jdbc:cubrid:loadbalance://h1:99999/demodb:dba:Adm@1n?2024:?readWeight=master:1",
                "2024"
            },
            {"jdbc:cubrid:loadbalance://h1:99999/demodb:app@corp:pa?ss:", "pa?ss"}
        };
        for (String[] c : cases) {
            try {
                LoadBalanceUrlParser.parse(c[0]);
                fail("must be refused: " + c[0]);
            } catch (SQLException e) {
                assertFalse(e.getMessage(), e.getMessage().contains(c[1]));
                assertTrue(e.getMessage(), e.getMessage().contains("port out of range"));
            }
        }
    }

    @Test
    public void parsesGlobalPortExampleWithCredsAndOptions() throws SQLException {
        ParsedUrl p =
                LoadBalanceUrlParser.parse(
                        "jdbc:cubrid:loadbalance://node1,node2,node3;replica=rep1"
                                + "/testdb:dba:secret:"
                                + "?rwPort=33000&roPort=33002&soPort=33004"
                                + "&readWeight=slave:40,master:10,replica:50");

        assertEquals("", p.getVariant());

        assertEquals(3, p.getHosts().size());
        assertEquals("node1", p.getHosts().get(0).getHost());
        assertEquals("node2", p.getHosts().get(1).getHost());
        assertEquals("node3", p.getHosts().get(2).getHost());
        // global-port example: no inline ports on any host
        assertFalse(p.getHosts().get(0).hasRwPort());
        assertFalse(p.getHosts().get(0).hasRoPort());

        assertEquals(1, p.getReplicas().size());
        assertEquals("rep1", p.getReplicas().get(0).getHost());
        assertFalse(p.getReplicas().get(0).hasSoPort());

        assertEquals("testdb", p.getDb());
        assertEquals("dba", p.getUser());
        assertEquals("secret", p.getPassword());

        assertEquals("33000", p.getOptions().get("rwPort"));
        assertEquals("33002", p.getOptions().get("roPort"));
        assertEquals("33004", p.getOptions().get("soPort"));
        // readWeight value (with its own ':' and ',') is preserved verbatim
        assertEquals("slave:40,master:10,replica:50", p.getOptions().get("readWeight"));
        assertEquals(4, p.getOptions().size());
    }

    @Test
    public void parsesInlinePortExample() throws SQLException {
        ParsedUrl p =
                LoadBalanceUrlParser.parse(
                        "jdbc:cubrid:loadbalance://node1:33000:33002,node2:34000:34002,node3"
                                + ";replica=rep1:33004/testdb:dba:secret:"
                                + "?roPort=33002&soPort=33004&readWeight=slave:50,master:0,replica:50");

        assertEquals(3, p.getHosts().size());

        HostToken node1 = p.getHosts().get(0);
        assertEquals("node1", node1.getHost());
        assertEquals(33000, node1.getRwPort());
        assertEquals(33002, node1.getRoPort());

        HostToken node2 = p.getHosts().get(1);
        assertEquals(34000, node2.getRwPort());
        assertEquals(34002, node2.getRoPort());

        HostToken node3 = p.getHosts().get(2);
        assertEquals("node3", node3.getHost());
        assertFalse("node3 has no inline RW port (resolved later or errors)", node3.hasRwPort());
        assertFalse(node3.hasRoPort());

        ReplicaToken rep1 = p.getReplicas().get(0);
        assertEquals("rep1", rep1.getHost());
        assertEquals(33004, rep1.getSoPort());

        assertEquals("slave:50,master:0,replica:50", p.getOptions().get("readWeight"));
    }

    @Test
    public void parsesEmptyCredentials() throws SQLException {
        ParsedUrl p =
                LoadBalanceUrlParser.parse(
                        "jdbc:cubrid:loadbalance://node1,node2/testdb:::?rwPort=33000");

        assertEquals("testdb", p.getDb());
        assertNull(p.getUser());
        assertNull(p.getPassword());
        assertEquals(2, p.getHosts().size());
        assertTrue(p.getReplicas().isEmpty());
    }

    /**
     * As in a classic URL, {@code db:user:pw:} is written in full; only its values may be empty.
     */
    @Test
    public void rejectsShortCredentialForms() {
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb");
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb?rwPort=33000");
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb:dba");
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb:dba:");
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb:dba:secret");
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb:dba?readWeight=slave:1");
        assertParseFails("jdbc:cubrid:loadbalance://node1/testdb:dba:pw?readWeight=slave:1");
    }

    /** The driver connects a single-node URI URL through the classic path; it never comes here. */
    @Test
    public void rejectsSingleNodeUriUrl() {
        String[] singleNode = {
            "jdbc:cubrid://localhost:33000/demodb:::",
            "jdbc:cubrid-oracle://h1:33000,h2:33000/demodb:::"
        };
        for (String url : singleNode) {
            try {
                LoadBalanceUrlParser.parse(url);
                fail("must be refused: " + url);
            } catch (SQLException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("not a loadbalance URL"));
            }
        }
    }

    @Test
    public void parsesVariant() throws SQLException {
        assertEquals(
                "-mysql",
                LoadBalanceUrlParser.parse("jdbc:cubrid-mysql:loadbalance://n1/db:::")
                        .getVariant());
        assertEquals(
                "-oracle",
                LoadBalanceUrlParser.parse("jdbc:cubrid-oracle:loadbalance://h:1/db:::")
                        .getVariant());
    }

    /**
     * r6 m1: options as core's classic URL takes them. The URL holds name=value pairs joined by '&'
     * (a value without '&', '=' or '?'), and a value ends at its first ';', the rest dropped, none
     * set when that leaves it empty (ConnectionProperties.setProperties).
     */
    @Test
    public void optionsAreReadAsCoreReadsThem() throws SQLException {
        final String base = "jdbc:cubrid:loadbalance://n1/db:::?";
        assertEquals(
                "utf-8",
                LoadBalanceUrlParser.parse(base + "charSet=utf-8;x").getOptions().get("charSet"));
        assertEquals(
                "utf-8",
                LoadBalanceUrlParser.parse(base + "charSet=utf-8;").getOptions().get("charSet"));
        assertTrue(LoadBalanceUrlParser.parse(base + "charSet=;x").getOptions().isEmpty());
        assertEquals(
                "ab",
                LoadBalanceUrlParser.parse(base + "trustStorePassword=ab;cd")
                        .getOptions()
                        .get("trustStorePassword"));
        assertEquals(
                "slave:1",
                LoadBalanceUrlParser.parse(base + "readWeight=slave:1;master:1")
                        .getOptions()
                        .get("readWeight"));
        // A pair that sets nothing does not undo an earlier one.
        assertEquals(
                "utf-8",
                LoadBalanceUrlParser.parse(base + "charSet=utf-8&charSet=;x")
                        .getOptions()
                        .get("charSet"));

        for (String refused :
                new String[] {
                    "charSet=utf-8;rwPort=33000",
                    "metricsPrometheusBind=h?charSet=utf-8",
                    "x-y=1",
                    "charSet=utf-8&",
                    "",
                    "charSet=",
                    "=1",
                    "a==1"
                }) {
            try {
                LoadBalanceUrlParser.parse(base + refused);
                fail("core refuses ?" + refused);
            } catch (SQLException e) {
                assertEquals(refused, -23003, e.getErrorCode());
            }
        }
    }

    /** Duplicate option key (case-insensitive) → last occurrence wins, matching core. */
    @Test
    public void duplicateOptionKeyLastWins() throws SQLException {
        ParsedUrl p =
                LoadBalanceUrlParser.parse(
                        "jdbc:cubrid:loadbalance://n1/db:::?rwPort=100&RWPort=200");

        // only the last occurrence survives; lookup is case-insensitive
        assertEquals("200", p.getOptions().get("RWPort"));
        assertNull(p.getOptions().get("rwPort"));
        assertEquals(1, p.getOptions().size());
    }

    @Test
    public void noReplicaYieldsEmptyReplicaList() throws SQLException {
        ParsedUrl p = LoadBalanceUrlParser.parse("jdbc:cubrid:loadbalance://n1,n2/db:::");

        assertEquals(2, p.getHosts().size());
        assertTrue(p.getReplicas().isEmpty());
    }

    @Test
    public void rejectsNullOrEmpty() {
        assertParseFails(null);
        assertParseFails("");
        assertParseFails("   ");
    }

    @Test
    public void rejectsUrlWithoutSchemeSeparator() {
        // classic colon-format has no "://"
        assertParseFails("jdbc:cubrid:localhost:33000:demodb:dba:pw:");
    }

    @Test
    public void rejectsUrlWithoutDatabase() {
        assertParseFails("jdbc:cubrid:loadbalance://node1,node2?rwPort=33000");
    }

    @Test
    public void rejectsUnknownConnectionMode() {
        assertParseFails("jdbc:cubrid:cluster://node1/db");
    }

    @Test
    public void rejectsNonNumericPort() {
        assertParseFails("jdbc:cubrid:loadbalance://node1:abc/db:::");
    }

    @Test
    public void rejectsTooManyPortSegments() {
        assertParseFails("jdbc:cubrid:loadbalance://node1:1:2:3/db:::");
    }

    @Test
    public void rejectsEmptyHostToken() {
        assertParseFails("jdbc:cubrid:loadbalance://node1,,node2/db:::");
    }

    /** db-cred beyond db:user:pw(:) is malformed — core rejects it, so LB must too. */
    @Test
    public void rejectsExcessDbCredSegments() {
        assertParseFails("jdbc:cubrid:loadbalance://node1/db:user:password:test");
        assertParseFails("jdbc:cubrid:loadbalance://node1/db:user:password:test:");
    }

    /** Trailing colon after the password is allowed (db[:user[:pw[:]]]). */
    @Test
    public void acceptsTrailingColonAfterPassword() throws SQLException {
        ParsedUrl p = LoadBalanceUrlParser.parse("jdbc:cubrid:loadbalance://node1/db:user:pw:");
        assertEquals("db", p.getDb());
        assertEquals("user", p.getUser());
        assertEquals("pw", p.getPassword());
    }

    @Test
    public void rejectsEmptyReplicaListAfterMarker() {
        assertParseFails("jdbc:cubrid:loadbalance://node1;replica=/db:::");
    }

    @Test
    public void rejectsIpv6Host() {
        assertParseFails("jdbc:cubrid:loadbalance://::1/db:::");
    }

    @Test
    public void rejectsMalformedOption() {
        assertParseFails("jdbc:cubrid:loadbalance://n1/db:::?=novalue");
        assertParseFails("jdbc:cubrid:loadbalance://n1/db:::?novalue");
    }

    /**
     * Core does not trim the URL: white space after the last value is part of that value, and after
     * the credentials it makes the URL invalid.
     */
    @Test
    public void keepsWhiteSpaceAtTheEndAsCoreDoes() throws SQLException {
        assertParseFails("jdbc:cubrid:loadbalance://n1/db::: ");
        assertEquals(
                "1 ",
                LoadBalanceUrlParser.parse("jdbc:cubrid:loadbalance://n1/db:::?connectTimeout=1 ")
                        .getOptions()
                        .get("connectTimeout"));
    }

    /** Core's URL takes no empty value, empty '?' or empty option (-21107), whatever the key. */
    @Test
    public void rejectsAnEmptyValueOrAnEmptyOptionAsCoreDoes() {
        for (String tail :
                new String[] {
                    "?",
                    "?&",
                    "?rwPort=33000&",
                    "?rwPort=33000&&roPort=33002",
                    "?readWeight=",
                    "?lbLogSql=",
                    "?connectTimeout="
                }) {
            assertParseFails("jdbc:cubrid:loadbalance://n1/db:::" + tail);
        }
    }

    private static void assertParseFails(String url) {
        try {
            LoadBalanceUrlParser.parse(url);
            fail("expected SQLException for URL: " + url);
        } catch (SQLException expected) {
        }
    }
}
