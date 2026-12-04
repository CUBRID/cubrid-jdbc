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
import cubrid.jdbc.jci.SslMode;
import cubrid.jdbc.jci.UConnection;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.Field;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Properties;
import java.util.StringTokenizer;

public class ConnectionProperties {
    static ArrayList<Field> PROPERTY_LIST = new ArrayList<Field>();

    /* Resolved once by getTrustStore(); not a ConnectionProperty, so the reflection scan below
     * leaves them alone. */
    private KeyStore resolvedTrustStore = null;
    private boolean trustStoreResolved = false;
    public static final String LB_VAL_TRUE = "true";
    public static final String LB_VAL_FALSE = "false";
    public static final String LB_VAL_SHUFFLE = "sh";
    public static final String LB_VAL_ROUND_ROBIN = "rr";

    static {
        try {
            Field[] declaredFields = ConnectionProperties.class.getDeclaredFields();

            for (int i = 0; i < declaredFields.length; i++) {
                if (ConnectionProperties.ConnectionProperty.class.isAssignableFrom(
                        declaredFields[i].getType())) {
                    PROPERTY_LIST.add(declaredFields[i]);
                }
            }
        } catch (Exception e) {
            RuntimeException rtEx = new RuntimeException();
            rtEx.initCause(e);
            throw rtEx;
        }
    }

    public void setProperties(String properties) throws SQLException {
        if (properties == null) {
            return;
        }

        Properties p = new Properties();
        StringTokenizer st = new StringTokenizer(properties, "?&;");
        while (st.hasMoreTokens()) {
            String prop = st.nextToken();
            StringTokenizer pt = new StringTokenizer(prop, "=");
            if (pt.hasMoreTokens()) {
                String name = pt.nextToken().toLowerCase();
                if (pt.hasMoreTokens()) {
                    String value = pt.nextToken();
                    p.put(name, value);
                }
            }
        }
        setProperties(p);
    }

    public void setProperties(Properties info) throws SQLException {
        if (info == null) {
            return;
        }

        int numProperties = PROPERTY_LIST.size();
        for (int i = 0; i < numProperties; i++) {
            Field propertyField = (Field) PROPERTY_LIST.get(i);

            try {
                ConnectionProperty prop = (ConnectionProperty) propertyField.get(this);
                String propName = prop.getPropertyName().toLowerCase();
                String propValue = info.getProperty(propName);
                if (propValue == null) {
                    propName = prop.getPropertyName();
                    propValue = info.getProperty(propName);
                }

                if (propValue != null) {
                    prop.setValue(propValue);
                }
            } catch (IllegalAccessException iae) {
                throw new CUBRIDException(
                        CUBRIDJDBCErrorCode.invalid_url, " illegal access properties", null);
            }
        }
        if (!this.getConnLoadBal().equals(LB_VAL_FALSE) && this.getAltHosts() == null) {
            this.connLoadBal.setValue(LB_VAL_FALSE);
        }
        if (this.getReconnectTime() < (BrokerHealthCheck.MONITORING_INTERVAL / 1000)) {
            this.rcTime.setValue((Integer) (BrokerHealthCheck.MONITORING_INTERVAL / 1000));
        }
        /* Refused rather than resolved by precedence: with a security setting, "which one applied?"
         * is the worst state to leave the operator in. */
        if (this.getSslCa() != null && this.getTrustStorePath() != null) {
            throw new CUBRIDException(
                    CUBRIDJDBCErrorCode.invalid_url,
                    "sslca and trustStore cannot be used together",
                    null);
        }
    }

    abstract class ConnectionProperty {
        String propertyName;
        Object defaultValue;
        Object valueAsObject;
        long lowerBound;
        long upperBound;

        public ConnectionProperty() {
            // dummy constructor
        }

        ConnectionProperty(
                String propertyName, Object defaultValue, long lowerBound, long upperBound) {
            this.propertyName = propertyName;
            this.defaultValue = defaultValue;
            this.valueAsObject = defaultValue;
            this.lowerBound = lowerBound;
            this.upperBound = upperBound;
        }

        abstract boolean validateValue(Object o);

        Object getValueAsObject() {
            return valueAsObject;
        }

        void setValue(Object o) throws SQLException {
            if (validateValue(o)) {
                valueAsObject = o;
            } else {
                throw new CUBRIDException(
                        CUBRIDJDBCErrorCode.invalid_url,
                        " '" + o + "' uncompitable value for the " + propertyName,
                        null);
            }
        }

        String getPropertyName() {
            return propertyName;
        }
    }

    class BooleanConnectionProperty extends ConnectionProperty {
        String[] allowableValues = {"true", "false", "yes", "no", "on", "off"};

        BooleanConnectionProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue, 0, 0);
        }

        boolean getValueAsBoolean() {
            if (valueAsObject instanceof String) {
                valueAsObject = Boolean.valueOf((String) valueAsObject);
            }
            return ((Boolean) valueAsObject).booleanValue();
        }

        @Override
        boolean validateValue(Object o) {
            if (o instanceof Boolean) {
                return true;
            } else if (o instanceof String) {
                for (int i = 0; i < allowableValues.length; i++) {
                    if (allowableValues[i].equalsIgnoreCase((String) o)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    class IntegerConnectionProperty extends ConnectionProperty {
        IntegerConnectionProperty(
                String propertyName, Object defaultValue, int lowerBound, int upperBound) {
            super(propertyName, defaultValue, lowerBound, upperBound);
        }

        int getValueAsInteger() {
            if (valueAsObject instanceof String) {
                valueAsObject = Integer.valueOf((String) valueAsObject);
            }
            return ((Integer) valueAsObject).intValue();
        }

        @Override
        boolean validateValue(Object o) {
            long value;

            if (o instanceof Integer) {
                value = ((Integer) o).intValue();
            } else if (o instanceof String) {
                try {
                    value = Integer.valueOf((String) o).intValue();
                } catch (NumberFormatException e) {
                    return false;
                }
            } else {
                return false;
            }

            if (value < this.lowerBound || value > this.upperBound) {
                return false;
            } else {
                return true;
            }
        }
    }

    class LongConnectionProperty extends ConnectionProperty {
        LongConnectionProperty(
                String propertyName, Object defaultValue, long lowerBound, long upperBound) {
            super(propertyName, defaultValue, lowerBound, upperBound);
        }

        long getValueAsLong() {
            if (valueAsObject instanceof String) {
                valueAsObject = Long.valueOf((String) valueAsObject);
            }
            return ((Long) valueAsObject).longValue();
        }

        @Override
        boolean validateValue(Object o) {
            if (o instanceof Long || o instanceof Integer) {
                return true;
            } else if (o instanceof String) {
                try {
                    Long.valueOf((String) o);
                } catch (NumberFormatException e) {
                    return false;
                }
                return true;
            }
            return false;
        }
    }

    class StringConnectionProperty extends ConnectionProperty {
        StringConnectionProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue, 0, 0);
        }

        String getValueAsString() {
            return (String) valueAsObject;
        }

        @Override
        boolean validateValue(Object o) {
            if (o != null) {
                return true;
            }
            return false;
        }
    }

    class CharSetConnectionProperty extends StringConnectionProperty {
        CharSetConnectionProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue);
        }

        String getValueAsString() {
            if (valueAsObject == null) {
                return System.getProperty("file.encoding");
            }
            return (String) valueAsObject;
        }

        @Override
        boolean validateValue(Object o) {
            if (o instanceof String) {
                try {
                    byte[] s = {0};
                    new String(s, (String) o);
                    return true;
                } catch (UnsupportedEncodingException e) {
                    return false;
                }
            }
            return false;
        }
    }

    class SslModeConnectionProperty extends StringConnectionProperty {
        SslModeConnectionProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue);
        }

        @Override
        boolean validateValue(Object o) {
            return (o instanceof String) && SslMode.fromLabel((String) o) != null;
        }
    }

    class ZeroDateTimeBehaviorConnectionProperty extends StringConnectionProperty {
        ZeroDateTimeBehaviorConnectionProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue);
        }

        @Override
        boolean validateValue(Object o) {
            if (o instanceof String) {
                String behavior = (String) o;
                if (behavior.equals(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_NULL)
                        || behavior.equals(UConnection.ZERO_DATETIME_BEHAVIOR_EXCEPTION)
                        || behavior.equals(UConnection.ZERO_DATETIME_BEHAVIOR_ROUND)
                        || behavior.equals(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_STRING)) {
                    return true;
                }
            }
            return false;
        }
    }

    class ResultWithCUBRIDTypesConnectionProperty extends StringConnectionProperty {
        ResultWithCUBRIDTypesConnectionProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue);
        }

        @Override
        boolean validateValue(Object o) {
            if (o instanceof String) {
                String support = (String) o;
                if (support.equals(UConnection.RESULT_WITH_CUBRID_TYPES_YES)
                        || support.equals(UConnection.RESULT_WITH_CUBRID_TYPES_NO)) {
                    return true;
                }
            }
            return false;
        }
    }

    class StringLoadBalanceProperty extends ConnectionProperty {
        String[] allowableValues = {LB_VAL_TRUE, LB_VAL_FALSE, LB_VAL_SHUFFLE, LB_VAL_ROUND_ROBIN};

        StringLoadBalanceProperty(String propertyName, Object defaultValue) {
            super(propertyName, defaultValue, 0, 0);
        }

        String getValueAsString() {
            return (String) valueAsObject;
        }

        @Override
        boolean validateValue(Object o) {
            if (o instanceof String) {
                for (int i = 0; i < allowableValues.length; i++) {
                    if (allowableValues[i].equalsIgnoreCase((String) o)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    BooleanConnectionProperty logOnException =
            new BooleanConnectionProperty("logOnException", true);

    BooleanConnectionProperty logSlowQueries =
            new BooleanConnectionProperty("logSlowQueries", false);

    IntegerConnectionProperty slowQueryThresholdMillis =
            new IntegerConnectionProperty("slowQueryThresholdMillis", 60000, 0, Integer.MAX_VALUE);

    CharSetConnectionProperty charSet =
            new CharSetConnectionProperty("charSet", System.getProperty("file.encoding"));

    IntegerConnectionProperty rcTime =
            new IntegerConnectionProperty("rcTime", 600, 0, Integer.MAX_VALUE);

    IntegerConnectionProperty queryTimeout =
            new IntegerConnectionProperty("queryTimeout", 0, 0, UConnection.MAX_QUERY_TIMEOUT);

    private int getDefaultConnectTimeout() {
        int timeout = java.sql.DriverManager.getLoginTimeout();
        return timeout > 0 ? timeout : 30;
    }

    IntegerConnectionProperty connectTimeout =
            new IntegerConnectionProperty(
                    "connectTimeout",
                    getDefaultConnectTimeout(),
                    0,
                    UConnection.MAX_CONNECT_TIMEOUT);

    StringConnectionProperty altHosts = new StringConnectionProperty("altHosts", null);

    StringLoadBalanceProperty connLoadBal =
            new StringLoadBalanceProperty("loadBalance", LB_VAL_FALSE);

    ZeroDateTimeBehaviorConnectionProperty zeroDateTimeBehavior =
            new ZeroDateTimeBehaviorConnectionProperty(
                    "zeroDateTimeBehavior", UConnection.ZERO_DATETIME_BEHAVIOR_EXCEPTION);

    ResultWithCUBRIDTypesConnectionProperty resultWithCUBRIDTypes =
            new ResultWithCUBRIDTypesConnectionProperty(
                    "resultWithCUBRIDTypes", UConnection.RESULT_WITH_CUBRID_TYPES_YES);

    BooleanConnectionProperty useLazyConnection =
            new BooleanConnectionProperty("useLazyConnection", false);

    BooleanConnectionProperty useOldBooleanValue =
            new BooleanConnectionProperty("useOldBooleanValue", false);

    BooleanConnectionProperty oracleStyleEmptyString =
            new BooleanConnectionProperty("oracleStyleEmptyString", false);

    BooleanConnectionProperty useSSL = new BooleanConnectionProperty("useSSL", false);

    SslModeConnectionProperty sslMode = new SslModeConnectionProperty("sslmode", null);

    StringConnectionProperty sslCa = new StringConnectionProperty("sslca", null);

    StringConnectionProperty trustStore = new StringConnectionProperty("trustStore", null);

    StringConnectionProperty trustStoreType = new StringConnectionProperty("trustStoreType", null);

    StringConnectionProperty trustStorePassword =
            new StringConnectionProperty("trustStorePassword", null);

    IntegerConnectionProperty clientCacheSize =
            new IntegerConnectionProperty("clientCacheSize", 1, 1, 1024);

    BooleanConnectionProperty holdCursor = new BooleanConnectionProperty("hold_cursor", true);

    BooleanConnectionProperty usePreparedStmtCache =
            new BooleanConnectionProperty("usePreparedStmtCache", false);

    IntegerConnectionProperty preparedStmtCacheSize =
            new IntegerConnectionProperty("preparedStmtCacheSize", 25, 1, Integer.MAX_VALUE);

    IntegerConnectionProperty preparedStmtCacheSqlLimit =
            new IntegerConnectionProperty("preparedStmtCacheSqlLimit", 256, 1, Integer.MAX_VALUE);

    public boolean getLogOnException() {
        return logOnException.getValueAsBoolean();
    }

    public boolean getLogSlowQueries() {
        return logSlowQueries.getValueAsBoolean();
    }

    public int getSlowQueryThresholdMillis() {
        return slowQueryThresholdMillis.getValueAsInteger();
    }

    public String getCharSet() {
        return charSet.getValueAsString();
    }

    public int getReconnectTime() {
        return rcTime.getValueAsInteger();
    }

    public int getQueryTimeout() {
        return queryTimeout.getValueAsInteger();
    }

    public int getConnectTimeout() {
        return connectTimeout.getValueAsInteger();
    }

    public String getAltHosts() {
        return altHosts.getValueAsString();
    }

    public String getConnLoadBal() {
        return connLoadBal.getValueAsString();
    }

    public String getZeroDateTimeBehavior() {
        return zeroDateTimeBehavior.getValueAsString();
    }

    public String getResultWithCUBRIDTypes() {
        return resultWithCUBRIDTypes.getValueAsString();
    }

    public boolean getUseLazyConnection() {
        return useLazyConnection.getValueAsBoolean();
    }

    public boolean getUseOldBooleanValue() {
        return useOldBooleanValue.getValueAsBoolean();
    }

    public boolean getOracleStyleEmptyString() {
        return oracleStyleEmptyString.getValueAsBoolean();
    }

    public boolean getUseSSL() {
        return useSSL.getValueAsBoolean();
    }

    /**
     * The TLS mode this connection runs in: {@code sslmode} when given, otherwise derived from
     * {@code useSSL} so that an URL written before this property existed keeps its behaviour.
     *
     * @return the TLS mode
     */
    public SslMode getSslMode() {
        SslMode mode = SslMode.fromLabel(sslMode.getValueAsString());

        return (mode != null) ? mode : SslMode.fromUseSSL(getUseSSL());
    }

    public String getSslCa() {
        return sslCa.getValueAsString();
    }

    public String getTrustStorePath() {
        return trustStore.getValueAsString();
    }

    /**
     * The trust anchors to verify the server certificate against, or null when the mode does not
     * verify it.
     *
     * <p>Built once and kept: a pooled connection re-opens its socket on every reconnect, and
     * re-reading the file each time would buy nothing - the anchors are configuration, not state.
     *
     * @return the store to hand to a TrustManagerFactory, or null below {@code verify-ca}
     * @throws CUBRIDException if a verifying mode names no anchors, or the file it names cannot be
     *     read as the format it claims
     */
    public KeyStore getTrustStore() throws CUBRIDException {
        if (!trustStoreResolved) {
            resolvedTrustStore = buildTrustStore();
            trustStoreResolved = true;
        }

        return resolvedTrustStore;
    }

    private KeyStore buildTrustStore() throws CUBRIDException {
        /* Below verify-ca the anchors are not read at all, so an sslca or trustStore left in a
         * required URL cannot stop the connect, even when its file is gone - cci ignores it the
         * same way. */
        if (!getSslMode().verifiesCertificate()) {
            return null;
        }

        String caPath = getSslCa();
        String storePath = getTrustStorePath();

        if (caPath != null) {
            return loadPemTrustStore(caPath);
        }
        if (storePath != null) {
            return loadKeyStoreFile(storePath);
        }
        /* No fallback to the JVM cacerts: any public CA could then vouch for the broker. cci has
         * the same rule. Checked here rather than in setProperties(), which runs once for the URL
         * and again for the Properties object, so the anchor may arrive in the second call. */
        throw new CUBRIDException(
                CUBRIDJDBCErrorCode.invalid_url,
                "sslca or trustStore is required for sslmode=" + getSslMode().getLabel(),
                null);
    }

    /** A PEM file, which may hold several concatenated certificates - all of them are anchors. */
    private KeyStore loadPemTrustStore(String caPath) throws CUBRIDException {
        try {
            Collection<? extends Certificate> certs;
            InputStream in = new FileInputStream(caPath);
            try {
                certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
            } catch (CertificateException e) {
                /* The file was readable but holds nothing the factory recognises - the same
                 * mistake as an empty file, so it gets the same message. */
                throw sslCaError(caPath, NO_CERTIFICATE, e);
            } finally {
                in.close();
            }

            if (certs.isEmpty()) {
                throw sslCaError(caPath, NO_CERTIFICATE, null);
            }

            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int i = 0;
            for (Certificate cert : certs) {
                ks.setCertificateEntry("cubrid-ca-" + (i++), cert);
            }

            return ks;
        } catch (IOException e) {
            throw sslCaError(caPath, fileErrorReason(e), e);
        } catch (GeneralSecurityException e) {
            throw sslCaError(caPath, e.getMessage(), e);
        }
    }

    /** OpenSSL's words for a file with no certificate in it, as cci reports the same file. */
    private static final String NO_CERTIFICATE = "no certificate or crl found";

    /**
     * Word for word what cci says when it cannot use the sslca file (cci_url_check_sslca()): the
     * path, then the reason in parentheses.
     */
    private static CUBRIDException sslCaError(String caPath, String reason, Throwable cause) {
        return new CUBRIDException(
                CUBRIDJDBCErrorCode.invalid_url,
                "Cannot read sslca file " + caPath + " (" + reason + ")",
                cause);
    }

    /**
     * The operating system's reason a file could not be opened - "No such file or directory",
     * "Permission denied" - which a FileNotFoundException carries in parentheses after the path,
     * and which cci prints from errno. Any other I/O error gives its message as it is.
     */
    private static String fileErrorReason(IOException e) {
        String message = e.getMessage();
        if (message == null) {
            return "unknown reason";
        }

        int open = message.lastIndexOf(" (");
        if (e instanceof FileNotFoundException && open >= 0 && message.endsWith(")")) {
            return message.substring(open + 2, message.length() - 1);
        }

        return message;
    }

    /**
     * A Java key store. The type defaults to {@link KeyStore#getDefaultType()} rather than "JKS":
     * since JDK 9 keytool writes PKCS12 even when the file is named .jks, and hard-coding JKS would
     * refuse the file the operator actually made.
     */
    private KeyStore loadKeyStoreFile(String storePath) throws CUBRIDException {
        String type =
                (trustStoreType.getValueAsString() != null)
                        ? trustStoreType.getValueAsString()
                        : KeyStore.getDefaultType();
        String password = trustStorePassword.getValueAsString();

        try {
            KeyStore ks = KeyStore.getInstance(type);
            InputStream in = new FileInputStream(storePath);
            try {
                ks.load(in, (password == null) ? null : password.toCharArray());
            } finally {
                in.close();
            }

            /* keytool encrypts the certificates in a PKCS12 store, which then loads empty, not
             * failing, without the password. */
            if (ks.size() == 0) {
                String hint = (password == null) ? "; a PKCS12 store needs trustStorePassword" : "";
                throw new CUBRIDException(
                        CUBRIDJDBCErrorCode.invalid_url,
                        "trustStore file " + storePath + " has no certificate" + hint,
                        null);
            }

            return ks;
        } catch (IOException e) {
            throw new CUBRIDException(
                    CUBRIDJDBCErrorCode.invalid_url,
                    "cannot read trustStore file " + storePath + " as " + type,
                    e);
        } catch (GeneralSecurityException e) {
            throw new CUBRIDException(
                    CUBRIDJDBCErrorCode.invalid_url,
                    "cannot read trustStore file " + storePath + " as " + type,
                    e);
        }
    }

    public int getClientCacheSize() {
        return clientCacheSize.getValueAsInteger();
    }

    public int getHoldCursor() {
        int holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT;
        if (holdCursor.getValueAsBoolean() == false) {
            holdability = ResultSet.CLOSE_CURSORS_AT_COMMIT;
        }
        return holdability;
    }

    public boolean getPrepStmtCache() {
        return usePreparedStmtCache.getValueAsBoolean();
    }

    public int getPrepStmtCacheSize() {
        return preparedStmtCacheSize.getValueAsInteger();
    }

    public int getPrepStmtCacheSqlLimit() {
        return preparedStmtCacheSqlLimit.getValueAsInteger();
    }

    /**
     * Whether the prepared-statement cache keeps a statement of {@code sql}.
     *
     * <p>For the driver's load-balance path, which is in another package; it is not an API for
     * applications.
     *
     * @param sql the statement text
     * @return whether the cache keeps it
     */
    public boolean isPrepStmtCache(String sql) {
        return getPrepStmtCache() && sql.length() <= getPrepStmtCacheSqlLimit();
    }
}
