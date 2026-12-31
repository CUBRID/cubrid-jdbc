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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDOIDImpl;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

/**
 * A port that no host can have is refused with an SQLException: an invalid URL when getConnection()
 * connects, a failed connect when a later request does.
 */
public final class InvalidPortTest {

    private static final String LAZY_URL =
            "jdbc:cubrid:127.0.0.1:99999:db:dba::?useLazyConnection=true";

    private static void assertInvalidUrl(String url, String port) {
        SQLException e =
                assertThrows(
                        url,
                        SQLException.class,
                        () -> new CUBRIDDriver().connect(url, new Properties()));
        assertEquals(url, CUBRIDJDBCErrorCode.invalid_url, e.getErrorCode());
        assertTrue(e.getMessage(), e.getMessage().contains(port));
    }

    private static void assertCannotConnect(ThrowingRunnable request) {
        SQLException e = assertThrows(SQLException.class, request);
        assertEquals(UErrorCode.ER_CONNECTION, e.getErrorCode());
        assertTrue(e.getMessage(), e.getMessage().startsWith("Cannot connect to a broker"));
        assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalArgumentException);
    }

    private static CUBRIDConnection lazyConnection() throws SQLException {
        return (CUBRIDConnection) new CUBRIDDriver().connect(LAZY_URL, new Properties());
    }

    private static <T extends CUBRIDDataSourceBase> T withPort(T dataSource, int port) {
        dataSource.setServerName("127.0.0.1");
        dataSource.setPortNumber(port);
        dataSource.setDatabaseName("db");
        dataSource.setUser("dba");
        return dataSource;
    }

    @Test
    public void portOfTheUrl() {
        assertInvalidUrl("jdbc:cubrid:127.0.0.1:65536:db:dba::", "65536");
        assertInvalidUrl("jdbc:cubrid:127.0.0.1:99999999999:db:dba::", "99999999999");
        assertInvalidUrl("jdbc:cubrid://127.0.0.1:65536/db:dba", "65536");
    }

    @Test
    public void portOfAnAltHost() {
        assertInvalidUrl("jdbc:cubrid:127.0.0.1:1:db:dba::?altHosts=127.0.0.1:65536", "65536");
        assertInvalidUrl("jdbc:cubrid:127.0.0.1:1:db:dba::?altHosts=127.0.0.1:port", "port");
    }

    @Test
    public void firstRequestOfALazyConnection() throws Exception {
        Connection conn = lazyConnection();

        assertCannotConnect(() -> conn.createStatement().executeQuery("SELECT 1"));
        assertCannotConnect(() -> conn.createStatement().executeQuery("SELECT 1"));
    }

    @Test
    public void portOfADataSource() {
        for (int port : new int[] {99999, -1}) {
            CUBRIDDataSource plain = withPort(new CUBRIDDataSource(), port);
            CUBRIDConnectionPoolDataSource pooled =
                    withPort(new CUBRIDConnectionPoolDataSource(), port);

            SQLException plainError = assertThrows(SQLException.class, () -> plain.getConnection());
            SQLException pooledError =
                    assertThrows(SQLException.class, () -> pooled.getPooledConnection());

            assertEquals(CUBRIDJDBCErrorCode.invalid_url, plainError.getErrorCode());
            assertTrue(plainError.getMessage(), plainError.getMessage().endsWith(":" + port));
            assertEquals(CUBRIDJDBCErrorCode.invalid_url, pooledError.getErrorCode());
            assertTrue(pooledError.getMessage(), pooledError.getMessage().endsWith(":" + port));
        }
    }

    @Test
    public void firstRequestOfAnXADataSource() throws Exception {
        for (int port : new int[] {99999, -1}) {
            Connection xa =
                    withPort(new CUBRIDXADataSource(), port).getXAConnection().getConnection();

            assertCannotConnect(() -> xa.createStatement().executeQuery("SELECT 1"));
        }
    }

    @Test
    public void connectionRequestsBeforeConnecting() throws Exception {
        CUBRIDConnection conn = lazyConnection();

        assertCannotConnect(() -> conn.prepareStatement("SELECT 1"));
        assertCannotConnect(() -> conn.prepareCall("{CALL p()}"));
        assertCannotConnect(() -> conn.getTransactionIsolation());
        assertCannotConnect(
                () -> conn.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE));
        assertCannotConnect(() -> conn.setLockTimeout(1));
        assertCannotConnect(() -> conn.setCASChangeMode(CUBRIDConnection.CAS_CHANGE_MODE_KEEP));
        assertCannotConnect(() -> conn.getSchema());
        assertCannotConnect(() -> conn.createBlob());
        assertCannotConnect(() -> conn.createClob());
        assertCannotConnect(() -> conn.createBfile());
        assertCannotConnect(() -> conn.createCfile());
        conn.setAutoCommit(false);
        assertCannotConnect(() -> conn.setSavepoint());
        assertCannotConnect(() -> conn.rollback(new CUBRIDSavepoint(conn, "sp")));
    }

    @Test
    public void metaDataRequestsBeforeConnecting() throws Exception {
        DatabaseMetaData md = lazyConnection().getMetaData();

        assertCannotConnect(() -> md.getDatabaseProductVersion());
        assertCannotConnect(() -> md.getTables(null, null, "t", null));
        assertCannotConnect(() -> md.getColumns(null, null, "t", null));
        assertCannotConnect(() -> md.getColumnPrivileges(null, null, "t", null));
        assertCannotConnect(() -> md.getTablePrivileges(null, null, "t"));
        assertCannotConnect(
                () ->
                        md.getBestRowIdentifier(
                                null, null, "t", DatabaseMetaData.bestRowSession, true));
        assertCannotConnect(() -> md.getPrimaryKeys(null, null, "t"));
        assertCannotConnect(() -> md.getImportedKeys(null, null, "t"));
        assertCannotConnect(() -> md.getIndexInfo(null, null, "t", false, false));
        assertCannotConnect(() -> md.getSuperTables(null, null, "t"));
        assertCannotConnect(() -> md.getSchemas());
    }

    @Test
    public void statementRequestsBeforeConnecting() throws Exception {
        CUBRIDStatement stmt = (CUBRIDStatement) lazyConnection().createStatement();

        assertCannotConnect(() -> stmt.executeQuery("SELECT 1"));
        assertCannotConnect(() -> stmt.executeUpdate("DELETE FROM t"));
        assertCannotConnect(() -> stmt.getQueryplan("SELECT 1"));
        stmt.addBatch("DELETE FROM t");
        assertCannotConnect(() -> stmt.executeBatch());
    }

    @Test
    public void aBatchThatCannotConnectIsKept() throws Exception {
        Statement stmt = lazyConnection().createStatement();
        stmt.addBatch("DELETE FROM t");

        assertCannotConnect(() -> stmt.executeBatch());
        assertCannotConnect(() -> stmt.executeBatch());
    }

    @Test
    public void oidRequestsBeforeConnecting() throws Exception {
        CUBRIDOID oid = CUBRIDOIDImpl.getNewInstance(lazyConnection(), "@1|2|3");

        assertCannotConnect(() -> oid.getValues(new String[] {"a"}));
        assertCannotConnect(() -> oid.setValues(new String[] {"a"}, new Object[] {1}));
        assertCannotConnect(() -> oid.remove());
        assertCannotConnect(() -> oid.isInstance());
        assertCannotConnect(() -> oid.setReadLock());
        assertCannotConnect(() -> oid.setWriteLock());
        assertCannotConnect(() -> oid.addToSet("a", 1));
        assertCannotConnect(() -> oid.removeFromSet("a", 1));
        assertCannotConnect(() -> oid.addToSequence("a", 1, 1));
        assertCannotConnect(() -> oid.putIntoSequence("a", 1, 1));
        assertCannotConnect(() -> oid.removeFromSequence("a", 1));
        assertCannotConnect(() -> oid.getTableName());
    }

    /**
     * On a lazy connection the schema check connects first, so the schema requests in these calls
     * connect only after the CAS is lost.
     */
    @Test
    public void requestsThatReconnect() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        DatabaseMetaData md = conn.getMetaData();
        socket.refuseReconnect(new IllegalArgumentException("port out of range:99999"));

        assertCannotConnect(() -> conn.getSchema());
        assertCannotConnect(() -> md.getSchemas());
        assertCannotConnect(() -> md.getProcedures(null, null, "p"));
    }
}
