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

package cubrid.jdbc.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDDriver.UrlMode;
import cubrid.jdbc.jci.UUnreachableHostList;
import java.sql.SQLException;
import java.util.Properties;
import org.junit.Before;
import org.junit.Test;

public class CUBRIDDriverUrlModeTest {

    // The line terminators of java.util.regex, which '.' matches only with DOTALL (r9 m16).
    private static final String[] LINE_BREAKS = {"\n", "\r", "\r\n", "\u0085", " ", " "};

    private CUBRIDDriver driver;

    @Before
    public void setUp() {
        driver = new CUBRIDDriver();
    }

    @Test
    public void classicUrlWithoutSchemeSeparatorIsClassic() {
        assertEquals(
                UrlMode.CLASSIC,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid:localhost:33000:demodb:dba:pw:"));
        assertEquals(
                UrlMode.CLASSIC,
                CUBRIDDriver.detectUrlMode(
                        "jdbc:cubrid:localhost:33000:demodb:dba:pw:?charSet=utf-8"));
    }

    /**
     * Only the scheme prefix marks a URI URL. A classic URL whose password or option value contains
     * {@code ://} stays classic, as it was before the URI URL format was added.
     */
    @Test
    public void classicUrlWithSchemeSeparatorInPasswordIsClassic() {
        assertEquals(
                UrlMode.CLASSIC,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid:localhost:33000:demodb:dba://secret:"));
    }

    @Test
    public void classicUrlWithSchemeSeparatorInOptionValueIsClassic() {
        assertEquals(
                UrlMode.CLASSIC,
                CUBRIDDriver.detectUrlMode(
                        "jdbc:cubrid:localhost:33000:demodb:dba::?x=file://tmp/y"));
        assertEquals(
                UrlMode.CLASSIC,
                CUBRIDDriver.detectUrlMode(
                        "jdbc:cubrid:localhost:33000:demodb:dba::?x=loadbalance://y"));
    }

    @Test
    public void uriUrlWithoutModeIsSingleNode() {
        assertEquals(
                UrlMode.URI_SINGLE,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid://localhost:33000/demodb:::"));
        assertEquals(
                UrlMode.URI_SINGLE,
                CUBRIDDriver.detectUrlMode(
                        "jdbc:cubrid://localhost:33000/demodb:dba:pw:?charSet=utf-8"));
    }

    @Test
    public void uriUrlWithLoadbalanceModeIsLoadBalance() {
        assertEquals(
                UrlMode.URI_LOADBALANCE,
                CUBRIDDriver.detectUrlMode(
                        "jdbc:cubrid:loadbalance://node1,node2,node3;replica=rep1"
                                + "/testdb:dba:secret:?readWeight=slave:40,master:10,replica:50"));
        assertEquals(
                UrlMode.URI_LOADBALANCE,
                CUBRIDDriver.detectUrlMode(
                        "jdbc:cubrid:loadbalance://node1/testdb:::?charSet=utf-8"));
    }

    @Test
    public void detectUrlModeHandlesVariants() {
        assertEquals(
                UrlMode.URI_SINGLE, CUBRIDDriver.detectUrlMode("jdbc:cubrid-mysql://h:1/db:::"));
        assertEquals(
                UrlMode.URI_SINGLE, CUBRIDDriver.detectUrlMode("jdbc:cubrid-oracle://h:1/db:::"));
        assertEquals(
                UrlMode.URI_LOADBALANCE,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid-mysql:loadbalance://n1,n2/db:::"));
        assertEquals(
                UrlMode.URI_LOADBALANCE,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid-oracle:loadbalance://n1,n2/db:::"));
    }

    @Test
    public void detectUrlModeIsCaseInsensitive() {
        assertEquals(
                UrlMode.URI_LOADBALANCE,
                CUBRIDDriver.detectUrlMode("JDBC:CUBRID:LOADBALANCE://n1,n2/db"));
        assertEquals(
                UrlMode.URI_LOADBALANCE,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid:LoadBalance://n1/db"));
        assertEquals(UrlMode.URI_SINGLE, CUBRIDDriver.detectUrlMode("JDBC:CUBRID://h:1/db"));
    }

    /**
     * {@code loadbalance} only marks the LB mode when it is the scheme segment immediately before
     * {@code ://}; a host literally named {@code loadbalance} (after {@code ://}) is single-node.
     */
    @Test
    public void loadbalanceAsHostNameIsNotLoadBalanceMode() {
        assertEquals(
                UrlMode.URI_SINGLE,
                CUBRIDDriver.detectUrlMode("jdbc:cubrid://loadbalance:33000/db:::"));
    }

    @Test
    public void nullUrlIsClassic() {
        assertEquals(UrlMode.CLASSIC, CUBRIDDriver.detectUrlMode(null));
    }

    @Test
    public void acceptsUrlForClassicAndUriCubridUrls() throws SQLException {
        assertTrue(driver.acceptsURL("jdbc:cubrid:localhost:33000:demodb:dba:pw:"));
        assertTrue(driver.acceptsURL("jdbc:cubrid://localhost:33000/demodb:::"));
        assertTrue(driver.acceptsURL("jdbc:cubrid:loadbalance://n1,n2/db:::"));
        assertFalse(driver.acceptsURL("jdbc:mysql://localhost:3306/db"));
        assertFalse(driver.acceptsURL(null));
    }

    @Test
    public void connectReturnsNullForUnacceptedUrl() throws SQLException {
        assertNull(driver.connect("jdbc:mysql://localhost:3306/db", new Properties()));
    }

    /**
     * A {@code loadbalance} URL dispatches to the URI path (P2-T9): it is parsed into a role
     * topology / {@code LoadBalanceSettings}. Ports now default (RW=30000, RO=33000) when omitted,
     * so a URL with no ports resolves the topology and proceeds to a real connection attempt
     * against the (unreachable) hosts — failing there, not on the classic "invalid URL" regex, and
     * no longer on the old "not implemented" stub.
     */
    @Test
    public void connectOnLoadBalanceUrlDispatchesToUriPath() {
        try {
            driver.connect("jdbc:cubrid:loadbalance://n1,n2/db:::", new Properties());
            fail("expected SQLException connecting to unreachable loadbalance hosts");
        } catch (SQLException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            assertFalse(msg, msg.toLowerCase().contains("not implemented"));
            assertFalse(msg, msg.toLowerCase().contains("invalid url"));
        }
    }

    /**
     * A classic URL with {@code ://} in its password takes the classic path: it fails on the
     * (unreachable) host, not with "invalid URL", and the error does not show the password.
     */
    @Test
    public void connectOnClassicUrlWithSchemeSeparatorInPasswordUsesClassicPath() {
        try {
            driver.connect("jdbc:cubrid:localhost:1:demodb:dba://secret:", new Properties());
            fail("expected SQLException connecting to an unreachable classic host");
        } catch (SQLException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            assertFalse(msg, msg.toLowerCase().contains("invalid url"));
            assertFalse(msg, msg.contains("secret"));
        }
    }

    /**
     * A single-node URI URL differs from a classic single-node URL by format only (appendix B): it
     * is translated to the classic colon-delimited form, normalizing the {@code db:user:pw:}
     * segments.
     */
    @Test
    public void uriSingleUrlTranslatesToClassicForm() throws SQLException {
        assertEquals(
                "jdbc:cubrid:localhost:33000:demodb:::",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://localhost:33000/demodb:::"));
        assertEquals(
                "jdbc:cubrid:h:1:db:dba:pw:?charSet=utf-8",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://h:1/db:dba:pw:?charSet=utf-8"));
        assertEquals(
                "jdbc:cubrid:h::db:::",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://h/db:::"));
        assertEquals(
                "jdbc:cubrid:h::db:::",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://h:/db:::"));
        assertEquals(
                "jdbc:Cubrid:h:1:db:::",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:Cubrid://h:1/db:::"));
        assertEquals(
                "jdbc:cubrid-oracle:h:1:db:dba:pw:?a=1&b=2",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid-oracle://h:1/db:dba:pw:?a=1&b=2"));
    }

    /**
     * As in a classic URL, an absent host and/or port is an empty segment the classic path fills
     * with {@code default_hostname}/{@code default_port} - so {@code jdbc:cubrid:///db:::?p} is
     * accepted just like the classic {@code jdbc:cubrid:::db:::?p}.
     */
    @Test
    public void uriSingleUrlAllowsEmptyHostAndPort() throws SQLException {
        assertEquals(
                "jdbc:cubrid:::tdb:::?rcTime=600",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid:///tdb:::?rcTime=600"));
        assertEquals(
                "jdbc:cubrid::30000:tdb:::",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://:30000/tdb:::"));
    }

    /**
     * A URL whose classic form core's pattern refuses is rejected with the classic "invalid URL"
     * error. A second ':' in the authority is refused before that, since {@code //h:1:2/db} would
     * shift every classic field by one.
     */
    @Test
    public void uriSingleUrlRejectsMalformedFormat() {
        String[] malformed = {
            "jdbc:cubrid://h:1:2/db:::", // two ports in the authority
            "jdbc:cubrid://h:abc/db:::", // non-numeric port
            "jdbc:cubrid://h:1", // no '/<db>'
            "jdbc:cubrid://h:1/", // empty db
            "jdbc:cubrid://h_o$t:1/db:::", // host charset
            "jdbc:cubrid://h:1/db:::?a=", // empty option value (as in the classic pattern)
        };
        for (int i = 0; i < malformed.length; i++) {
            try {
                CUBRIDDriver.uriSingleToClassicUrl(malformed[i]);
                fail("expected invalid URL for " + malformed[i]);
            } catch (SQLException e) {
                assertTrue(e.getMessage(), e.getMessage().toLowerCase().contains("invalid url"));
            }
        }
    }

    /**
     * The URL recorded for logging from a URI URL shows the credentials the way the classic path's
     * {@code resolvedUrl} does ({@code db:user:********:}), so a URI-URL error message is not left
     * with the empty {@code db:::} segments when the credentials came from {@code
     * DriverManager.getConnection(url, user, password)}. The properties' user wins over an inline
     * URL user (the same precedence the connect path uses), and a classic URL is left alone.
     */
    @Test
    public void maskUriUrlPasswordRendersEffectiveCredentials() {
        Properties info = new Properties();
        info.setProperty("user", "dba");
        info.setProperty("password", "secret");

        assertEquals(
                "jdbc:cubrid:loadbalance://h1,h2;replica=h3/tdb:dba:********:?rcTime=600",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid:loadbalance://h1,h2;replica=h3/tdb:::?rcTime=600", info));
        assertEquals(
                "jdbc:cubrid://h:1/tdb:dba:********:",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/tdb:::", info));
        assertEquals(
                "jdbc:cubrid://h:1/tdb:dba:********:",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/tdb:scott:tiger:", info));
        assertEquals(
                "jdbc:cubrid://h:1/tdb:scott:********:",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/tdb:scott:tiger:", null));
        assertEquals(
                "jdbc:cubrid:h:1:tdb:scott:tiger:",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid:h:1:tdb:scott:tiger:", info));
        assertNull(CUBRIDDriver.maskUriUrlPassword(null, info));
    }

    /**
     * The classic URL hides the trustStorePassword value in the URL it reports, so the URI URL does
     * too, after a ';' as well (core ends a value there), and the value runs to the next '&' that
     * starts an option, because a value may hold a ';' or a '&'.
     */
    @Test
    public void maskUriUrlPasswordHidesTheTrustStorePasswordAsTheClassicUrlDoes() {
        assertEquals(
                "jdbc:cubrid:loadbalance://h1,h2/db:u:********:"
                        + "?sslmode=verify-ca&trustStorePassword=********&readWeight=slave:1",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid:loadbalance://h1,h2/db:u:pw:"
                                + "?sslmode=verify-ca&trustStorePassword=tp&readWeight=slave:1",
                        null));
        assertEquals(
                "jdbc:cubrid:loadbalance://h1,h2/db:u:********:"
                        + "?readWeight=slave:1;TRUSTSTOREPASSWORD=********",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid:loadbalance://h1,h2/db:u:pw:"
                                + "?readWeight=slave:1;TRUSTSTOREPASSWORD=tp",
                        null));
        assertEquals(
                "jdbc:cubrid://h:1/db:u:********:?trustStorePassword=********",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid://h:1/db:u:pw:?trustStorePassword=t;p", null));
        // r7 m5: a '&' not followed by an option name is the value's own.
        assertEquals(
                "jdbc:cubrid://h:1/db:u:********:?trustStorePassword=********&charSet=utf-8",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid://h:1/db:u:pw:?trustStorePassword=t&p&charSet=utf-8", null));
        // r9 m16: and so is a line break.
        for (String lineBreak : LINE_BREAKS) {
            assertEquals(
                    "jdbc:cubrid://h:1/db:u:********:?trustStorePassword=********&charSet=utf-8",
                    CUBRIDDriver.maskUriUrlPassword(
                            "jdbc:cubrid://h:1/db:u:pw:?trustStorePassword=t"
                                    + lineBreak
                                    + "p&charSet=utf-8",
                            null));
        }
    }

    /**
     * r9 m16: whatever character a trustStorePassword holds, the URL reported for it shows none of
     * the value core reads, and the option after it stays as written.
     */
    @Test
    public void noCharacterOfATrustStorePasswordShowsInTheReportedUrl() throws SQLException {
        StringBuilder chars = new StringBuilder("\u0085   ﻿");
        for (char c = 0; c < 0x80; c++) {
            chars.append(c);
        }
        for (int i = 0; i < chars.length(); i++) {
            String options = "?trustStorePassword=Zq7x" + chars.charAt(i) + "Wv3y&charSet=utf-8";
            ConnectionProperties core = new ConnectionProperties();
            core.setProperties(options);
            String value = core.trustStorePassword.getValueAsString();
            String reported =
                    CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/db:u:pw:" + options, null);

            String what = "U+" + Integer.toHexString(chars.charAt(i)) + " " + reported;
            assertTrue(what, value.startsWith("Zq7x"));
            assertFalse(what, reported.contains(value));
            assertFalse(what, reported.contains("Wv3y"));
            assertTrue(what, reported.endsWith("?trustStorePassword=********&charSet=utf-8"));
        }
    }

    /**
     * r9 m16: a connect quotes its URL in its errors and sends it to the broker. A classic URL, a
     * single-node URI URL and a load-balance URL hide all of a trustStorePassword that holds a line
     * break. Nothing listens on these ports.
     */
    @Test
    public void aConnectQuotesNoPartOfATrustStorePasswordWithALineBreak() {
        String[] urls = {
            "jdbc:cubrid:127.0.0.1:1:db:u:pw:",
            "jdbc:cubrid://127.0.0.1:1/db:u:pw:",
            "jdbc:cubrid:loadbalance://127.0.0.1:1:2/db:u:pw:",
        };
        try {
            for (String url : urls) {
                for (String lineBreak : LINE_BREAKS) {
                    String each = url + "?trustStorePassword=ab" + lineBreak + "Zq7x&charSet=utf-8";
                    try {
                        driver.connect(each, new Properties()).close();
                        fail("nothing listens there: " + each);
                    } catch (SQLException e) {
                        String message = String.valueOf(e.getMessage());
                        assertTrue(message, message.contains("=********&charSet=utf-8]"));
                        assertFalse(message, message.contains("Zq7x"));
                    }
                }
            }
        } finally {
            UUnreachableHostList.getInstance().remove("127.0.0.1:1");
            UUnreachableHostList.getInstance().remove("127.0.0.1:2");
        }
    }

    /**
     * As in a classic URL, a user or password may hold a '?': the options start after the third ':'
     * of {@code db:user:pw:}.
     */
    @Test
    public void questionMarkInTheCredentialsIsPartOfThem() throws SQLException {
        assertEquals(
                "jdbc:cubrid:h:1:db:u:Pa?zz=Q9x:",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://h:1/db:u:Pa?zz=Q9x:"));
        assertEquals(
                "jdbc:cubrid:h:1:db:u:Pa?z:?charSet=utf-8",
                CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://h:1/db:u:Pa?z:?charSet=utf-8"));
        assertEquals(
                "jdbc:cubrid://h:1/db:u:********:",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/db:u:Pa?zz=Q9x:", null));
        assertEquals(
                "jdbc:cubrid:loadbalance://h/db:u:********:?a=1",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid:loadbalance://h/db:u:Pa?z:?a=1", null));
    }

    /**
     * As in a classic URL, {@code db:user:pw:} is always written in full and only its values may be
     * empty ({@code db:::}), so a ':' in an option value is never read as a credential separator.
     */
    @Test
    public void credentialFieldsAreAlwaysWritten() throws SQLException {
        assertEquals(
                "jdbc:cubrid:h:33000:db:::?altHosts=h2:33000",
                CUBRIDDriver.uriSingleToClassicUrl(
                        "jdbc:cubrid://h:33000/db:::?altHosts=h2:33000"));
        assertEquals(
                "jdbc:cubrid:h:33000:db:dba::?altHosts=h2:33000",
                CUBRIDDriver.uriSingleToClassicUrl(
                        "jdbc:cubrid://h:33000/db:dba::?altHosts=h2:33000"));

        String[] shortForms = {
            "jdbc:cubrid://h:33000/db",
            "jdbc:cubrid://h:33000/db?altHosts=h2:33000",
            "jdbc:cubrid://h:33000/db:dba?altHosts=h2:33000",
            "jdbc:cubrid://h:33000/db:dba:?altHosts=h2:33000",
            "jdbc:cubrid://h:33000/db:dba:pw?altHosts=h2:33000",
        };
        for (String url : shortForms) {
            try {
                CUBRIDDriver.uriSingleToClassicUrl(url);
                fail("expected invalid URL for " + url);
            } catch (SQLException e) {
                assertTrue(e.getMessage(), e.getMessage().toLowerCase().contains("invalid url"));
            }
        }
    }

    /**
     * A short credential form does not say where its password ends, so the error quoting it hides
     * everything after the database name.
     */
    @Test
    public void shortCredentialFormErrorDoesNotQuoteThePassword() {
        assertEquals(
                "jdbc:cubrid://h:1/db:********",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/db:u:se?cret", null));
        assertEquals(
                "jdbc:cubrid://h:1/db:********",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/db:u:p?a=x:y:z", null));
        assertEquals(
                "jdbc:cubrid://h:1/db?a=1",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:1/db?a=1", null));
    }

    /**
     * m31: other drivers' URIs put user:password@ in front of the host. That is no part of the
     * CUBRID form, and its password showed in the invalid-URL message.
     */
    @Test
    public void userInfoInFrontOfTheHostIsNotQuotedInTheError() {
        String[] malformed = {
            "jdbc:cubrid://dba:S3cret@127.0.0.1:1/db",
            "jdbc:cubrid://dba:S3cret@127.0.0.1:1/db:::",
            "jdbc:cubrid://dba:S3cret@127.0.0.1:1/db?charSet=utf-8",
            "jdbc:cubrid://dba:a/S3cret@127.0.0.1:1/db" // a '/' in the password
        };
        for (String url : malformed) {
            try {
                driver.connect(url, new Properties());
                fail("must be refused: " + url);
            } catch (SQLException e) {
                assertFalse(e.getMessage(), e.getMessage().contains("S3cret"));
                assertTrue(e.getMessage(), e.getMessage().contains("jdbc:cubrid://********"));
            }
        }
    }

    /**
     * The URL logged for a single-node URI connect resolves the host/port the same way the classic
     * path's {@code resolvedUrl} does: an absent host/port is shown as the driver default (the
     * values the connect actually uses), not left empty, and the credentials are rendered {@code
     * db:user:********:}. The URI form itself is kept, so the logged URL still looks like what the
     * user wrote.
     */
    @Test
    public void uriSingleLogUrlResolvesDefaultHostAndPort() throws SQLException {
        Properties info = new Properties();
        info.setProperty("user", "dba");
        info.setProperty("password", "secret");

        assertEquals(
                "jdbc:Cubrid://localhost:30000/tdb:dba:********:?rcTime=600",
                CUBRIDDriver.uriSingleLogUrl("jdbc:Cubrid:///tdb:::?rcTime=600", info));
        assertEquals(
                "jdbc:cubrid://h:30000/tdb:dba:********:",
                CUBRIDDriver.uriSingleLogUrl("jdbc:cubrid://h/tdb:::", info));
        assertEquals(
                "jdbc:cubrid://localhost:33000/tdb:dba:********:",
                CUBRIDDriver.uriSingleLogUrl("jdbc:cubrid://:33000/tdb:::", info));
        assertEquals(
                "jdbc:cubrid://h:1/tdb:dba:********:?charSet=utf-8",
                CUBRIDDriver.uriSingleLogUrl(
                        "jdbc:cubrid://h:1/tdb:scott:tiger:?charSet=utf-8", info));
    }

    /**
     * Options written without the {@code '?'} separator (.../db:::rwPort=30000&...) make the URL
     * malformed: the classic path rejects it (its regex requires the options group to start with
     * {@code '?'}) and the LB parser rejects it, so the single-node URI path must reject it too
     * instead of silently dropping the excess segments and connecting with the options ignored.
     */
    @Test
    public void uriSingleUrlWithExcessCredSegmentsIsInvalid() {
        String[] malformed = {
            "jdbc:cubrid://h:1/db:::rwPort=30000&useSSL=true",
            "jdbc:cubrid://h:1/db:dba::rwPort=30000",
            "jdbc:cubrid://h:1/db:dba:pw:x",
            "jdbc:cubrid://h:1/db:dba:pw::",
        };
        for (int i = 0; i < malformed.length; i++) {
            try {
                CUBRIDDriver.uriSingleToClassicUrl(malformed[i]);
                fail("expected invalid URL for " + malformed[i]);
            } catch (SQLException e) {
                assertTrue(e.getMessage(), e.getMessage().toLowerCase().contains("invalid url"));
            }
        }
    }

    @Test
    public void connectOnMalformedClassicUrlThrowsInvalidUrl() {
        try {
            driver.connect("jdbc:cubrid:bad-url", new Properties());
            fail("expected SQLException for malformed classic URL");
        } catch (SQLException e) {
            assertTrue(e.getMessage(), e.getMessage().toLowerCase().contains("invalid url"));
        }
    }

    /**
     * A single-node URI URL that does not match its format is quoted in the invalid-URL error,
     * which applications log - never with its password.
     */
    @Test
    public void malformedUriUrlErrorDoesNotQuoteThePassword() {
        try {
            driver.connect("jdbc:cubrid://node1:abc/testdb:dba:s3cret:", new Properties());
            fail("a non-numeric port must be refused");
        } catch (SQLException e) {
            assertFalse(e.getMessage(), e.getMessage().contains("s3cret"));
            assertTrue(e.getMessage(), e.getMessage().contains("node1:abc/testdb:dba:********:"));
        }
    }

    /**
     * Without the {@code /<db>} separator - or with a {@code /} only in an option value - there is
     * no credential section to mask, yet the password is still in the URL. Everything after the
     * first host is hidden then: a '?' there may be the password's own (r7 m5).
     */
    @Test
    public void uriUrlWithoutDatabaseSeparatorErrorDoesNotQuoteThePassword() {
        String[] urls = {
            "jdbc:cubrid://node1:33000:testdb:dba:s3cret:",
            "jdbc:cubrid://node1:33000:testdb:dba:s3cret:?charSet=a/b:::"
        };
        for (String url : urls) {
            try {
                driver.connect(url, new Properties());
                fail("a URI URL without '/<db>' must be refused: " + url);
            } catch (SQLException e) {
                assertFalse(e.getMessage(), e.getMessage().contains("s3cret"));
                assertTrue(e.getMessage(), e.getMessage().contains("jdbc:cubrid://node1:********"));
            }
        }

        assertEquals(
                "jdbc:cubrid:loadbalance://node1:********",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid:loadbalance://node1:33000:testdb:dba:s3cret:", null));
        assertEquals(
                "jdbc:cubrid://node1:********",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid://node1:33000:testdb:dba:s3cret:?charSet=a/b:::", null));
        assertEquals(
                "jdbc:cubrid://h:********",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h:9:testdb:dba:Pa?zz=Q9x:", null));
        assertEquals(
                "jdbc:cubrid://h?trustStorePassword=********",
                CUBRIDDriver.maskUriUrlPassword("jdbc:cubrid://h?trustStorePassword=tp", null));
        assertEquals(
                "jdbc:cubrid:loadbalance://node1,node2?rcTime=600",
                CUBRIDDriver.maskUriUrlPassword(
                        "jdbc:cubrid:loadbalance://node1,node2?rcTime=600", null));
    }

    /**
     * r6 m1: forms r5 m11 left. An invalid URI URL is quoted in its error, which applications log,
     * without its password or the trustStorePassword value.
     */
    @Test
    public void invalidUriUrlErrorsQuoteNoSecret() {
        String[][] urls = {
            {"jdbc:cubrid:loadbalance://h1,h2/demodb:dba:Adm@1n?2024", "2024"},
            {"jdbc:cubrid://h1/demodb:dba:Adm@1n?2024", "2024"},
            {"jdbc:cubrid:loadbalance://h1:99999/db:dba:p@ss:?trustStorePassword=tspsecret", "tsp"},
            {"jdbc:cubrid:loadbalance://h1,h2/db?user=dba&password=secret", "secret"},
            {"jdbc:cubrid://h1/db?user=dba&password=secret", "secret"},
            {"jdbc:cubrid:loadbalance://127.0.0.1:33000:db:dba:Zq9/Wx8:", "Zq9"},
            {"jdbc:cubrid:loadbalance://127.0.0.1:33000:db:dba:Zq9/Wx8:", "Wx8"},
            // r7 m5: a '?' in a password written without '/<db>', a '&' in a trustStorePassword
            {"jdbc:cubrid://h:9:testdb:dba:Pa?zz=Q9x:", "Q9x"},
            {"jdbc:cubrid:loadbalance://h:9:testdb:dba:Pa?zz=Q9x:", "Q9x"},
            {"jdbc:cubrid://h1:99999/db:dba:pw:?trustStorePassword=ab&Zq7x", "Zq7x"},
            {"jdbc:cubrid:loadbalance://h1:99999/db:dba:pw:?trustStorePassword=ab&Zq7x", "Zq7x"},
            // r9 m16: a line break in a trustStorePassword
            {"jdbc:cubrid://h1:99999/db:dba:pw:?trustStorePassword=ab\nZq7x&cd", "Zq7x"},
            {"jdbc:cubrid:loadbalance://h1:99999/db:dba:pw:?trustStorePassword=ab Zq7x", "Zq7x"},
        };
        for (String[] each : urls) {
            try {
                driver.connect(each[0], new Properties());
                fail("must be refused: " + each[0]);
            } catch (SQLException e) {
                assertFalse(e.getMessage(), e.getMessage().contains(each[1]));
            }
        }
    }

    /**
     * r5 m11: an invalid single-node URI with an '@' and a '?' in its password quotes none of the
     * password; the options start where core's rule says, after db:user:password:.
     */
    @Test
    public void anInvalidUriWithAnAtInThePasswordHidesAllOfThePassword() {
        try {
            CUBRIDDriver.uriSingleToClassicUrl("jdbc:cubrid://h1:1:2/demodb:dba:Adm@1n?2024:");
            fail("an authority with two ':' is invalid");
        } catch (SQLException e) {
            assertFalse(e.getMessage(), e.getMessage().contains("2024"));
        }
        assertEquals(
                "jdbc:cubrid://********?charSet=utf-8",
                CUBRIDDriver.maskInvalidUriUrl(
                        "jdbc:cubrid://h1/db:dba:Adm@1n?2024:?charSet=utf-8"));
    }
}
