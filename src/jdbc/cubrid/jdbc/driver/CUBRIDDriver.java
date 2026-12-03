/*
 * Copyright (C) 2008 Search Solution Corporation.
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

import cubrid.jdbc.jci.BrokerHealthCheck;
import cubrid.jdbc.jci.UClientSideConnection;
import cubrid.jdbc.jci.UJCIManager;
import cubrid.jdbc.jci.UJCIUtil;
import cubrid.jdbc.lb.LoadBalanceConnection;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.config.LoadBalanceUrlParser;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Properties;
import java.util.StringTokenizer;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Title: CUBRID JDBC Driver Description:
 *
 * @version 2.0
 */
public class CUBRIDDriver implements Driver {
    // version
    public static final String version_string = "@JDBC_DRIVER_VERSION_STRING@";
    public static final int major_version;
    public static final int minor_version;
    public static final int patch_version;

    static {
        StringTokenizer st = new StringTokenizer(version_string, ".");
        if (st.countTokens() != 4) {
            throw new RuntimeException("Could not parse version_string: " + version_string);
        }
        major_version = Integer.parseInt(st.nextToken());
        minor_version = Integer.parseInt(st.nextToken());
        patch_version = Integer.parseInt(st.nextToken());
    }

    // default connection informations
    public static final String default_hostname = "localhost";
    public static final int default_port = 30000;
    public static final String default_user = "public";
    public static final String default_password = "";

    private static final String URL_PATTERN =
            "jdbc:cubrid(-oracle|-mysql)?:([a-zA-Z_0-9\\.-]*):([0-9]*):([^:]+):([^:]*):([^:]*):(\\?[a-zA-Z_0-9]+=[^&=?]+(&[a-zA-Z_0-9]+=[^&=?]+)*)?";
    private static final String CUBRID_JDBC_URL_HEADER = "jdbc:cubrid";
    private static final String ENV_JDBC_PROP_NAME = "CUBRID_JDBC_PROP";
    // An option name and value as URL_PATTERN takes them.
    private static final Pattern PROP_FILE_KEY = Pattern.compile("[a-zA-Z_0-9]+");
    private static final Pattern PROP_FILE_VALUE = Pattern.compile("[^&=?]+");
    private static final String URL_SCHEME_SEPARATOR = "://";

    /**
     * The URI URL scheme prefix: {@code jdbc:cubrid[-variant][:loadbalance]://} at the very start
     * of the URL. Group 2 is the {@code :loadbalance} mode keyword. Anchored to the start so a
     * {@code ://} later in a classic URL (a password or an option value) does not make it a URI
     * URL.
     */
    private static final Pattern URI_SCHEME_PREFIX =
            Pattern.compile(
                    "^jdbc:cubrid(-oracle|-mysql)?(:loadbalance)?://", Pattern.CASE_INSENSITIVE);

    // Also after a ';', which ends an option value in core (ConnectionProperties.setProperties).
    // The value runs to an '&' that starts another option: a '&' or a line break it holds is masked
    // with it.
    private static final Pattern TRUST_STORE_PASSWORD =
            Pattern.compile("(?is)([?&;]truststorepassword=)(?:(?!&[a-z_][a-z0-9_]*=).)*");
    private int conn_count = 0;

    /**
     * URL dispatch mode, determined purely lexically from the URL scheme per jdbc-loadbalance-spec
     * A scheme ending in {@code ://} marks a <em>URI</em> URL; {@code loadbalance} immediately
     * before {@code ://} marks the load-balancing (multi-node) mode, otherwise it is a single-node
     * URI URL. Any other URL is the classic colon-delimited format.
     */
    enum UrlMode {
        CLASSIC,
        URI_SINGLE,
        URI_LOADBALANCE
    }

    static {
        try {
            DriverManager.registerDriver(new CUBRIDDriver());
        } catch (SQLException e) {
        }
    }

    private static PrintStream debugOutput;

    static {
        if (UJCIUtil.isConsoleDebug()) {
            try {
                debugOutput = new PrintStream(new File("cubrid.log"));
            } catch (FileNotFoundException e) {
                debugOutput = System.out;
            }
        }
        Thread brokerHealthCheck = new Thread(new BrokerHealthCheck());
        brokerHealthCheck.setDaemon(true);
        brokerHealthCheck.setContextClassLoader(null);
        brokerHealthCheck.start();
    }

    public static void printDebug(String msg) {
        Timestamp timestamp = new Timestamp(System.currentTimeMillis());
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd hh:mm:ss.SSS");

        String line = String.format("%s %s", fmt.format(timestamp), msg);
        debugOutput.println(line);
    }

    /*
     * java.sql.Driver interface
     */

    public Connection connect(String url, Properties info) throws SQLException {
        if (!acceptsURL(url)) {
            return null;
        }

        final UrlMode urlMode = detectUrlMode(url);
        if (urlMode != UrlMode.CLASSIC) {
            return connectUri(url, info, urlMode);
        }

        return connect(url, info, null, true);
    }

    /**
     * Opens a classic URL that a URI URL ({@code loadbalance://} or single-node {@code ://}) was
     * rewritten to, reporting {@code userUrl} (password-masked) instead in JDBC errors and the CAS
     * DB_INFO handshake, so they show what the user wrote.
     *
     * <p>For the driver's own URI and load-balance paths, which are in another package; it is not
     * an API for applications. {@code userUrl} is reported as given, so the caller masks it.
     *
     * @param url the classic URL to open
     * @param info the connection properties
     * @param userUrl the URL to report, already masked, or null to report {@code url}
     * @param usePropFile whether the {@code CUBRID_JDBC_PROP} file replaces the URL's options;
     *     false for a load-balanced leg, whose URL already holds the file's options it may take
     * @return the connection
     * @throws SQLException if the connect fails
     */
    public Connection connect(String url, Properties info, String userUrl, boolean usePropFile)
            throws SQLException {
        Connection conn = null;
        String holdability = null;
        String dummy = null;
        String host = null;
        String portString = null;
        String db = null;
        String user = null;
        String pass = null;
        String prop = null;
        int port = default_port;

        // Resolved before URL parsing so the invalid_url errors below report the user-written URL,
        // not the internally-rewritten one.
        if (userUrl != null && userUrl.length() == 0) {
            userUrl = null;
        }

        Pattern pattern = Pattern.compile(URL_PATTERN, Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(url);
        if (!matcher.find()) {
            throw new CUBRIDException(
                    CUBRIDJDBCErrorCode.invalid_url, userUrl != null ? userUrl : url, null);
        }

        String match = matcher.group();
        if (!match.equals(url)) {
            throw new CUBRIDException(
                    CUBRIDJDBCErrorCode.invalid_url, userUrl != null ? userUrl : url, null);
        }

        host = matcher.group(2);
        portString = matcher.group(3);
        db = matcher.group(4);
        prop = matcher.group(7);

        UClientSideConnection u_con;
        String resolvedUrl;
        ConnectionProperties connProperties;

        if (host == null || host.length() == 0) {
            host = default_hostname;
        }

        if (portString == null || portString.length() == 0) {
            port = default_port;
        } else {
            port = Integer.parseInt(portString);
        }

        user = info.getProperty("user");
        if (user == null) {
            user = matcher.group(5);
        }

        pass = info.getProperty("password");
        if (pass == null) {
            pass = matcher.group(6);
        }

        String filePath = usePropFile ? System.getenv(ENV_JDBC_PROP_NAME) : null;

        if (filePath != null) {
            prop = optionsOf(propFile(filePath));
            url =
                    "jdbc:cubrid:"
                            + host
                            + ":"
                            + port
                            + ":"
                            + db
                            + ":"
                            + user
                            + ":"
                            + pass
                            + ":"
                            + prop;

            Matcher propMatcher = pattern.matcher(url);
            if (!propMatcher.find()) {
                throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_prop_file, filePath, null);
            }

            String propMatch = propMatcher.group();
            if (!propMatch.equals(url)) {
                throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_prop_file, filePath, null);
            }
        }

        resolvedUrl = "jdbc:cubrid:" + host + ":" + port + ":" + db + ":" + user + ":********:";
        if (prop != null) {
            resolvedUrl += TRUST_STORE_PASSWORD.matcher(prop).replaceAll("$1********");
        }

        // The URL to report back (JDBC errors + CAS DB_INFO): the user's URL behind a URI connect,
        // otherwise the reconstructed per-broker resolvedUrl.
        String reportedUrl = (userUrl != null) ? userUrl : resolvedUrl;

        connProperties = new ConnectionProperties();
        connProperties.setProperties(prop);
        connProperties.setProperties(info);

        dummy = connProperties.getAltHosts();
        if (dummy != null) {
            ArrayList<String> altHostList = new ArrayList<String>();
            altHostList.add(host + ":" + port);

            StringTokenizer st = new StringTokenizer(dummy, ",", false);
            while (st.hasMoreTokens()) {
                altHostList.add(st.nextToken());
            }

            String loadBalValue = connProperties.getConnLoadBal();

            adjustHostList(loadBalValue, altHostList);
            try {
                u_con =
                        (UClientSideConnection)
                                UJCIManager.connect(altHostList, db, user, pass, reportedUrl);
            } catch (CUBRIDException e) {
                throw e;
            }
        } else {
            try {
                u_con =
                        (UClientSideConnection)
                                UJCIManager.connect(host, port, db, user, pass, reportedUrl);
            } catch (CUBRIDException e) {
                throw e;
            }
        }

        u_con.setCharset(connProperties.getCharSet());
        u_con.setZeroDateTimeBehavior(connProperties.getZeroDateTimeBehavior());
        u_con.setResultWithCUBRIDTypes(connProperties.getResultWithCUBRIDTypes());

        u_con.setConnectionProperties(connProperties);
        u_con.tryConnect();

        conn = new CUBRIDConnection(u_con, url, user);
        if (conn != null) {
            conn.setHoldability(connProperties.getHoldCursor());
        }
        return conn;
    }

    /**
     * Classify an accepted CUBRID JDBC URL into its dispatch mode. Detection is purely lexical and
     * does not validate the rest of the URL — URI parsing/validation is done later by the URI URL
     * parser.
     *
     * <ul>
     *   <li>{@code jdbc:cubrid[-variant]:loadbalance://} → {@link UrlMode#URI_LOADBALANCE}
     *   <li>{@code jdbc:cubrid[-variant]://} → {@link UrlMode#URI_SINGLE}
     *   <li>otherwise → {@link UrlMode#CLASSIC}. Only the scheme prefix is checked: a classic URL
     *       may still contain {@code ://} in its password (e.g. {@code dba:pa://ss:}) or in an
     *       option value, and it stays classic.
     * </ul>
     */
    static UrlMode detectUrlMode(String url) {
        if (url == null) {
            return UrlMode.CLASSIC;
        }

        Matcher matcher = URI_SCHEME_PREFIX.matcher(url);
        if (!matcher.lookingAt()) {
            return UrlMode.CLASSIC;
        }

        return matcher.group(2) != null ? UrlMode.URI_LOADBALANCE : UrlMode.URI_SINGLE;
    }

    /**
     * Connect via a URI ({@code ://}) URL.
     *
     * <ul>
     *   <li>{@link UrlMode#URI_LOADBALANCE} → parse the role topology / readWeight ({@link
     *       LoadBalanceUrlParser}) into an in-memory {@link LoadBalanceSettings} and return a
     *       {@link LoadBalanceConnection} (write fixed to master RW, reads distributed by
     *       readWeight).
     *   <li>{@link UrlMode#URI_SINGLE} → a single-node URI URL differs from a classic single-node
     *       URL by format only: translate it to the classic colon-delimited form and connect
     *       through the normal single-node path (no LB, no role assignment).
     * </ul>
     */
    private Connection connectUri(String url, Properties info, UrlMode mode) throws SQLException {
        if (mode == UrlMode.URI_LOADBALANCE) {
            LoadBalanceSettings config =
                    LoadBalanceSettings.fromUrl(LoadBalanceUrlParser.parse(url), info);
            return LoadBalanceConnection.openFromSettings(url, info, config);
        }

        // Single-node URI URL: connect through the classic path with the rewritten colon-delimited
        // URL, reporting the URI URL so JDBC errors / CAS show the form the user wrote.
        return connect(uriSingleToClassicUrl(url), info, uriSingleLogUrl(url, info), true);
    }

    /**
     * Rewrite the credential section of a URI ({@code ://}) CUBRID JDBC URL for logging as {@code
     * db:user:********:}, the same form the classic path's {@code resolvedUrl} logs, leaving every
     * other character (scheme, hosts, ports, {@code ;replica=...}, and {@code ?} options) exactly
     * as the user wrote them, except a {@code trustStorePassword} value, masked as {@code
     * resolvedUrl} masks it. The credential section is what follows the first {@code '/'} after
     * {@code '://'}; the user shown is {@code info}'s {@code user} property (credentials passed to
     * {@link java.sql.DriverManager#getConnection(String, String, String)}) and otherwise the
     * second {@code ':'}-separated segment of the credential section — the same precedence the
     * classic path uses to pick the user it connects with — and the password is always shown
     * masked. A non-URI (classic) URL is returned unchanged. Without a {@code '/'} before the
     * options there is no credential section, but positional credentials may still follow the
     * hosts, and a {@code '?'} in them looks like the options: everything after the first {@code
     * ':'} is masked then. A credential section short of {@code db:user:pw:} does not show where
     * its password ends, so everything after the database name is masked.
     *
     * @param url the JDBC URL to mask; may be {@code null}
     * @param info connection properties supplying the effective {@code user}; may be {@code null}
     * @return the URL with its credentials rendered for logging, or the input unchanged when there
     *     is no credential section to rewrite
     */
    public static String maskUriUrlPassword(String url, Properties info) {
        if (url == null) {
            return url;
        }

        int sep = url.indexOf(URL_SCHEME_SEPARATOR);
        if (sep < 0) {
            return url;
        }

        int authStart = sep + URL_SCHEME_SEPARATOR.length();
        int qIdx = uriOptionsStart(url);
        int credEnd = qIdx >= 0 ? qIdx : url.length();
        // Only a '/' before the options starts the credential section; one in an option value
        // does not.
        int credStart = url.indexOf('/', authStart);
        if (credStart < 0 || credStart > credEnd) {
            int colon = url.indexOf(':', authStart);
            if (colon < 0 || colon > credEnd) {
                return url.substring(0, credEnd) + maskOptions(url.substring(credEnd));
            }
            return url.substring(0, colon + 1) + "********";
        }

        String[] segs = url.substring(credStart + 1, credEnd).split(":", -1); // db:user:pw:
        String db = segs[0];
        if (segs.length == 1) {
            return url; // no credentials written
        }
        if (segs.length != 4 || segs[3].length() != 0) {
            return url.substring(0, credStart + 1) + db + ":********";
        }

        // Same precedence as the classic path's resolvedUrl: the properties' user (as passed to
        // DriverManager.getConnection(url, user, password)) wins over the inline URL user.
        String user = (info == null) ? null : info.getProperty("user");
        if (user == null) {
            user = segs.length > 1 ? segs[1] : "";
        }

        return url.substring(0, credStart + 1)
                + db
                + ":"
                + user
                + ":********:"
                + maskOptions(url.substring(credEnd));
    }

    private static String maskOptions(String options) {
        return TRUST_STORE_PASSWORD.matcher(options).replaceAll("$1********");
    }

    /**
     * Masks a URI URL that could not be parsed, for its error message. Other drivers' URIs put
     * {@code user:password@} in front of the host, which {@link #maskUriUrlPassword} does not read
     * as credentials: with an {@code '@'} after the scheme, all of it up to the options is masked.
     * A host token with more ':' than a host and its ports, or a database followed by a '?', shows
     * credentials written where the CUBRID form has none; what follows is masked.
     *
     * <p>For the driver's load-balance path, which is in another package; it is not an API for
     * applications.
     *
     * @param url the URL the error quotes; may be {@code null}
     * @return the URL to quote
     */
    public static String maskInvalidUriUrl(String url) {
        if (url == null) {
            return null;
        }
        int sep = url.indexOf(URL_SCHEME_SEPARATOR);
        if (sep < 0) {
            return url;
        }
        int authStart = sep + URL_SCHEME_SEPARATOR.length();
        if (url.lastIndexOf('@') >= authStart) {
            // Core's rule finds the options after db:user:password:; short of that section, a '?'
            // is a credential's own.
            int end = credentialsEnd(url);
            return url.substring(0, authStart)
                    + "********"
                    + (end < 0 ? "" : maskOptions(url.substring(end + 1)));
        }
        int slash = url.indexOf('/', authStart);
        int options = uriOptionsStart(url);
        if (slash >= 0 && (options < 0 || slash < options)) {
            for (String token : url.substring(authStart, slash).split("[,;]", -1)) {
                if (token.length() - token.replace(":", "").length() > 2) {
                    return url.substring(0, url.indexOf(':', authStart) + 1) + "********";
                }
            }
            int dbEnd = slash + 1;
            while (dbEnd < url.length() && url.charAt(dbEnd) != ':' && url.charAt(dbEnd) != '?') {
                dbEnd++;
            }
            if (dbEnd < url.length() && url.charAt(dbEnd) == '?') {
                return url.substring(0, dbEnd) + ":********";
            }
        }
        return maskUriUrlPassword(url, null);
    }

    /** The ':' that ends {@code db:user:password:} written in full, or -1. */
    private static int credentialsEnd(String url) {
        int sep = url.indexOf(URL_SCHEME_SEPARATOR);
        int colon = url.indexOf('/', sep + URL_SCHEME_SEPARATOR.length());
        for (int i = 0; colon >= 0 && i < 3; i++) {
            colon = url.indexOf(':', colon + 1);
        }
        return colon >= 0 && (colon == url.length() - 1 || url.charAt(colon + 1) == '?')
                ? colon
                : -1;
    }

    /**
     * Translate a single-node URI URL ({@code jdbc:cubrid[-variant]://host[:port]/db:user:pw:[?p]})
     * to its classic URL ({@code jdbc:cubrid[-variant]:host:port:db:user:pw:[?p]}), which core
     * parses and checks with {@link #URL_PATTERN} as if the user had written it.
     */
    static String uriSingleToClassicUrl(String url) throws SQLException {
        return matchUriSingleUrl(url).group();
    }

    /**
     * Where the options of a URI URL start, by the classic rule: right after the ':' that ends
     * {@code db:user:password:}, so a user or password may hold a '?'. A URL without that whole
     * section is malformed; its first '?' is returned.
     *
     * @param url a URI URL
     * @return the index of the '?' that starts the options, or -1 when there are none
     */
    public static int uriOptionsStart(String url) {
        int sep = url.indexOf(URL_SCHEME_SEPARATOR);
        int authStart = sep < 0 ? 0 : sep + URL_SCHEME_SEPARATOR.length();
        int first = url.indexOf('?', authStart);
        int colon = url.indexOf('/', authStart);
        if (colon < 0 || (first >= 0 && first < colon)) {
            return first;
        }
        for (int i = 0; i < 3; i++) {
            colon = url.indexOf(':', colon + 1);
            if (colon < 0) {
                return first;
            }
        }
        if (colon == url.length() - 1) {
            return -1;
        }
        return url.charAt(colon + 1) == '?' ? colon + 1 : first;
    }

    /**
     * Match the classic form of a single-node URI URL against core's {@link #URL_PATTERN}. The two
     * differ only in {@code ://} and the {@code /} before {@code db:user:pw:}; a URI may also leave
     * out the port, which the classic form writes as an empty field.
     */
    private static Matcher matchUriSingleUrl(String url) throws SQLException {
        int sep = url.indexOf(URL_SCHEME_SEPARATOR);
        int authStart = sep + URL_SCHEME_SEPARATOR.length();
        int slash = url.indexOf('/', authStart);

        Matcher matcher = null;
        String authority = slash < 0 ? null : url.substring(authStart, slash);
        // One ':' at most in host[:port], so each classic field gets the URI field it stands for.
        if (authority != null && authority.indexOf(':') == authority.lastIndexOf(':')) {
            String classic =
                    url.substring(0, sep)
                            + ":"
                            + authority
                            + (authority.indexOf(':') < 0 ? ":" : "")
                            + ":"
                            + url.substring(slash + 1);
            matcher = Pattern.compile(URL_PATTERN, Pattern.CASE_INSENSITIVE).matcher(classic);
        }

        if (matcher == null || !matcher.matches()) {
            // Applications log this message: quote the URL, not its password.
            throw new CUBRIDException(
                    CUBRIDJDBCErrorCode.invalid_url, maskInvalidUriUrl(url), null);
        }
        return matcher;
    }

    /**
     * The URL to record for logging (JDBC errors + CAS DB_INFO) for a single-node URI connect: the
     * URI form the user wrote, but resolved the same way the classic path's {@code resolvedUrl} is
     * - an absent host/port shows the driver default ({@link #default_hostname}/{@link
     * #default_port}, the values the connect actually uses) and the credentials are rendered {@code
     * db:user:********:}.
     *
     * @param url the single-node URI URL
     * @param info connection properties supplying the effective {@code user}; may be {@code null}
     */
    static String uriSingleLogUrl(String url, Properties info) throws SQLException {
        Matcher matcher = matchUriSingleUrl(url);

        String host = nullToEmpty(matcher.group(2));
        String port = nullToEmpty(matcher.group(3));
        if (host.length() != 0 && port.length() != 0) {
            return maskUriUrlPassword(url, info); // nothing to resolve
        }

        if (host.length() == 0) {
            host = default_hostname;
        }
        if (port.length() == 0) {
            port = String.valueOf(default_port);
        }

        // Replace the authority, keeping the rest of the URL (db-cred + options) as written; the
        // credential section is then rendered by maskUriUrlPassword.
        int sep = url.indexOf(URL_SCHEME_SEPARATOR);
        int credStart = url.indexOf('/', sep + URL_SCHEME_SEPARATOR.length());
        String resolved =
                url.substring(0, sep)
                        + URL_SCHEME_SEPARATOR
                        + host
                        + ":"
                        + port
                        + url.substring(credStart);

        return maskUriUrlPassword(resolved, info);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    public boolean acceptsURL(String url) throws SQLException {
        if (url == null) {
            return false;
        }

        String urlHeader = CUBRID_JDBC_URL_HEADER;
        String className = CUBRIDDriver.class.getName();
        if (className.matches(".*mysql.*")) {
            urlHeader += "-mysql:";
        } else if (className.matches(".*oracle.*")) {
            urlHeader += "-oracle:";
        } else {
            urlHeader += ":";
        }

        if (url.toLowerCase().startsWith(urlHeader)) {
            return true;
        }

        return false;
    }

    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        return new DriverPropertyInfo[0];
    }

    public int getMajorVersion() {
        return major_version;
    }

    public int getMinorVersion() {
        return minor_version;
    }

    public boolean jdbcCompliant() {
        return true;
    }

    /* JDK 1.7 */
    public Logger getParentLogger() {
        throw new java.lang.UnsupportedOperationException();
    }

    /**
     * The options of the file {@code CUBRID_JDBC_PROP} names, which take the place of a URL's
     * options on connect, or {@code null} when the variable is not set. A load-balanced connection
     * reads them once and gives its legs the ones they may take.
     *
     * <p>For the driver's load-balance path, which is in another package; it is not an API for
     * applications.
     *
     * @return the options, or {@code null}
     * @throws SQLException if the file is missing, unreadable, empty, or holds an option a URL
     *     cannot carry
     */
    public static Properties readPropFile() throws SQLException {
        String filePath = System.getenv(ENV_JDBC_PROP_NAME);
        return filePath == null ? null : propFile(filePath);
    }

    static Properties propFile(String filePath) throws SQLException {
        if (!new File(filePath).exists()) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.file_not_found_prop, filePath, null);
        }

        Properties options = new Properties();
        try (FileInputStream in = new FileInputStream(filePath)) {
            options.load(in);
        } catch (FileNotFoundException e) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.file_not_found_prop, filePath, null);
        } catch (IOException e) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_prop_file, filePath, null);
        }

        if (options.isEmpty()) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_prop_file, filePath, null);
        }
        for (String key : options.stringPropertyNames()) {
            if (!PROP_FILE_KEY.matcher(key).matches()
                    || !PROP_FILE_VALUE.matcher(options.getProperty(key)).matches()) {
                throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_prop_file, filePath, null);
            }
        }
        return options;
    }

    /** The {@code ?k=v&...} part of a URL. */
    private static String optionsOf(Properties options) {
        StringBuilder sb = new StringBuilder();
        for (String key : options.stringPropertyNames()) {
            sb.append(sb.length() == 0 ? "?" : "&").append(key + "=" + options.getProperty(key));
        }
        return sb.toString();
    }

    private void adjustHostList(String loadBalValue, ArrayList<String> altHostList) {
        if (ConnectionProperties.LB_VAL_TRUE.equals(loadBalValue)
                || ConnectionProperties.LB_VAL_ROUND_ROBIN.equals(loadBalValue)) {
            int count = increment_conn_count();
            int dist = (count > altHostList.size()) ? (count - 1) % altHostList.size() : count - 1;
            Collections.rotate(altHostList, -dist);
        } else if (ConnectionProperties.LB_VAL_SHUFFLE.equals(loadBalValue)) {
            Collections.shuffle(altHostList);
        } else if (ConnectionProperties.LB_VAL_FALSE.equals(loadBalValue)) {
            // do nothing
        } else {
            throw new IllegalArgumentException("Invalid loadBalValue: " + loadBalValue);
        }
    }

    private synchronized int increment_conn_count() {
        conn_count = (conn_count >= Integer.MAX_VALUE) ? 1 : conn_count + 1;
        return conn_count;
    }
}
