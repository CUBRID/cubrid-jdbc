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

package cubrid.jdbc.lb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.lb.config.Endpoint;
import cubrid.jdbc.lb.config.EndpointTopology;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.connection.ConnectionTestAccess;
import cubrid.jdbc.lb.connection.JdbcConnectionFactory;
import cubrid.jdbc.lb.state.SharedSelectorState;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * abort() on a load-balanced session cuts every leg's socket before it returns and leaves the
 * session's release, the legs' close included, to the executor.
 */
public final class LoadBalanceConnectionAbortTest {

    private static final String LOGICAL_URL = "jdbc:cubrid:localhost:30000:testdb:public::";

    private final Leg rwLeg = new Leg("rw", 33000);
    private final Leg roLeg = new Leg("ro1", 33001);
    private final Leg reopenedRwLeg = new Leg("rw", 33000);
    private final AtomicInteger opens = new AtomicInteger();
    private LoadBalanceConnection conn;

    @Before
    public void setUp() throws SQLException {
        Endpoint rw = new Endpoint("rw", 33000);
        Endpoint ro1 = new Endpoint("ro1", 33001);
        // A second RW node, so that a failover would have a node to move to.
        Endpoint rw2 = new Endpoint("rw2", 33002);
        EndpointTopology topo =
                new EndpointTopology(
                        Arrays.asList(rw, rw2),
                        Arrays.asList(ro1),
                        Collections.<Endpoint>emptyList());
        JdbcConnectionFactory factory =
                new JdbcConnectionFactory() {
                    public Connection getConnection(final String url, final Properties info) {
                        opens.incrementAndGet();
                        if (url.contains("ro1:33001")) {
                            return roLeg;
                        }
                        return rwLeg.socket.isClosed() ? reopenedRwLeg : rwLeg;
                    }
                };
        LoadBalanceSettings settings = LbTestSettings.forTopology(topo);
        conn = new LoadBalanceConnection(settings);
        conn.setConnectionManager(
                ConnectionTestAccess.newSessionPhysicalConnManager(
                        LOGICAL_URL, new Properties(), settings, factory));
        conn.setSharedSelectorState(new SharedSelectorState());
        conn.initSessionBindings(topo);
    }

    @After
    public void tearDown() throws SQLException {
        conn.close();
    }

    @Test
    public void abortClosesTheSessionAndAbortsEveryLegBeforeReturning() throws SQLException {
        List<Runnable> cleanup = new ArrayList<Runnable>();

        conn.abort(cleanup::add);

        assertTrue(conn.isClosed());
        assertEquals(Arrays.asList("abort"), rwLeg.calls);
        assertEquals(Arrays.asList("abort"), roLeg.calls);
        assertEquals(1, cleanup.size());
    }

    @Test
    public void theExecutorReleasesTheLegs() throws SQLException {
        List<Runnable> cleanup = new ArrayList<Runnable>();
        conn.abort(cleanup::add);

        cleanup.get(0).run();

        assertEquals(Arrays.asList("abort", "close"), rwLeg.calls);
        assertEquals(Arrays.asList("abort", "close"), roLeg.calls);
    }

    @Test
    public void abortWithoutExecutorIsRefusedAndLeavesTheSessionOpen() throws SQLException {
        try {
            conn.abort(null);
            fail("abort(null) must be refused");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        }

        assertFalse(conn.isClosed());
        assertEquals(Collections.<String>emptyList(), rwLeg.calls);
    }

    @Test
    public void abortOnAClosedSessionDoesNothing() throws SQLException {
        conn.close();
        List<Runnable> cleanup = new ArrayList<Runnable>();

        conn.abort(cleanup::add);

        assertTrue(cleanup.isEmpty());
        assertFalse(rwLeg.calls.contains("abort"));
        assertFalse(roLeg.calls.contains("abort"));
    }

    @Test
    public void aRefusingExecutorFailsAbortAfterEveryLegIsAborted() throws SQLException {
        try {
            conn.abort(
                    command -> {
                        throw new RejectedExecutionException("full");
                    });
            fail("the executor's refusal must reach the caller");
        } catch (RejectedExecutionException e) {
            assertEquals("full", e.getMessage());
        }

        assertTrue(conn.isClosed());
        assertEquals(Arrays.asList("abort"), rwLeg.calls);
        assertEquals(Arrays.asList("abort"), roLeg.calls);
    }

    @Test
    public void aStatementMadeBeforeAbortIsRefusedWithoutOpeningALeg() throws SQLException {
        Statement stmt = conn.createStatement();
        int opened = opens.get();

        conn.abort(new ArrayList<Runnable>()::add);

        try {
            stmt.executeUpdate("UPDATE t SET v = 1");
            fail("a statement of an aborted session must be refused");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        }
        assertEquals(opened, opens.get());
    }

    @Test
    public void aPreparedStatementMadeBeforeAbortIsRefusedWithoutOpeningALeg() throws SQLException {
        PreparedStatement ps = conn.prepareStatement("UPDATE t SET v = ?");
        ps.setInt(1, 1);
        int opened = opens.get();

        conn.abort(new ArrayList<Runnable>()::add);

        try {
            ps.executeUpdate();
            fail("a statement of an aborted session must be refused");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        }
        assertEquals(opened, opens.get());
    }

    @Test
    public void aRunningStatementCutByAbortFailsAsClosedWithoutFailover() throws SQLException {
        Statement stmt = conn.createStatement();
        // As from another thread, while the leg waits for the server.
        rwLeg.whileRunning = () -> conn.abort(new ArrayList<Runnable>()::add);
        int opened = opens.get();

        try {
            stmt.executeUpdate("UPDATE t SET v = 1");
            fail("a statement cut by abort must fail");
        } catch (SQLException e) {
            assertEquals(UErrorCode.ER_IS_CLOSED, e.getErrorCode());
        }
        assertEquals(Arrays.asList("executeUpdate", "abort"), rwLeg.calls);
        assertEquals(opened, opens.get());
    }

    @Test
    public void aLegReopenedAfterAbortIsClosedWithoutRunningTheStatement() throws SQLException {
        Statement stmt = conn.createStatement();
        // As from another thread, after the update passed the session's closed check: looking the
        // RW leg up asks it whether it is closed.
        rwLeg.whenAskedIfClosed = () -> conn.abort(new ArrayList<Runnable>()::add);

        try {
            stmt.executeUpdate("UPDATE t SET v = 1");
            fail("an update must not run once its session is aborted");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        }
        assertEquals(Arrays.asList("abort"), rwLeg.calls);
        assertEquals(Arrays.asList("close"), reopenedRwLeg.calls);
    }

    @Test
    public void aLegClaimedWhileAbortRunsIsClosedWithoutRunningTheStatement() throws SQLException {
        Statement stmt = conn.createStatement();
        rwLeg.socket.abort(); // the RW leg drops, so the update opens it again
        // As from another thread, while the session takes the reopened leg as its own.
        reopenedRwLeg.whenClaimed = () -> conn.abort(new ArrayList<Runnable>()::add);

        try {
            stmt.executeUpdate("UPDATE t SET v = 1");
            fail("an update must not run on a leg opened for an aborted session");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        }
        assertEquals(Arrays.asList("close"), reopenedRwLeg.calls);
    }

    @Test
    public void aCloseAfterARefusedAbortReleasesTheSession() throws SQLException {
        try {
            conn.abort(
                    command -> {
                        throw new RejectedExecutionException("full");
                    });
            fail("the executor's refusal must reach the caller");
        } catch (RejectedExecutionException e) {
            assertEquals("full", e.getMessage());
        }

        conn.close();

        assertEquals(Arrays.asList("abort", "close"), rwLeg.calls);
        assertEquals(Arrays.asList("abort", "close"), roLeg.calls);
    }

    @Test
    public void theSessionIsReleasedOnceWhenCloseAndTheAbortTaskBothRun() throws Exception {
        Field field = LoadBalanceConnection.class.getDeclaredField("LIVE_CONNECTIONS");
        field.setAccessible(true);
        AtomicInteger live = (AtomicInteger) field.get(null);
        int before = live.get();
        List<Runnable> cleanup = new ArrayList<Runnable>();

        conn.abort(cleanup::add);
        conn.close();
        cleanup.get(0).run();

        assertEquals(before - 1, live.get());
    }

    /** A leg with a socket, so the session owns it, recording the aborts and closes it gets. */
    private static final class Leg extends FakePhysicalConnection {

        private final List<String> calls = new ArrayList<String>();

        // Runs while an update on this leg waits for the server.
        private SqlAction whileRunning = () -> {};

        // Runs when the session asks whether this leg is closed.
        private SqlAction whenAskedIfClosed = () -> {};

        // Runs when the session takes this leg's socket as its own.
        private SqlAction whenClaimed = () -> {};

        private final UConnection socket =
                new UConnection() {
                    public void endTransaction(final boolean type) {}

                    protected void closeInternal() {}

                    public void setAutoCommit(final boolean autoCommit) {}

                    public boolean getAutoCommit() {
                        return true;
                    }

                    @Override
                    public void setCUBRIDConnection(final CUBRIDConnection owner) {
                        super.setCUBRIDConnection(owner);
                        try {
                            whenClaimed.run();
                        } catch (SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                };

        private Leg(final String host, final int port) {
            socket.casIp = host;
            socket.casPort = port;
        }

        @Override
        public UConnection getUConnection() {
            return socket;
        }

        @Override
        protected Object dispatch(final String name, final Object[] args) throws SQLException {
            if ("abort".equals(name) || "close".equals(name)) {
                calls.add(name);
            }
            if ("abort".equals(name)) {
                socket.abort();
                ((Executor) args[0]).execute(() -> calls.add("leg close task"));
            }
            if ("isClosed".equals(name)) {
                whenAskedIfClosed.run();
                return Boolean.valueOf(socket.isClosed());
            }
            if ("createStatement".equals(name)) {
                return statement();
            }
            return null;
        }

        /** Its update fails as core's does when abort cuts the socket under it: as closed. */
        private Statement statement() {
            return (Statement)
                    Proxy.newProxyInstance(
                            Statement.class.getClassLoader(),
                            new Class<?>[] {Statement.class},
                            (proxy, method, args) -> {
                                if (!"executeUpdate".equals(method.getName())) {
                                    return zero(method.getReturnType());
                                }
                                calls.add("executeUpdate");
                                whileRunning.run();
                                if (socket.isClosed()) {
                                    throw new SQLException("closed", null, UErrorCode.ER_IS_CLOSED);
                                }
                                return Integer.valueOf(1);
                            });
        }
    }

    private interface SqlAction {
        void run() throws SQLException;
    }

    private static Object zero(final Class<?> type) {
        if (type == Boolean.TYPE) {
            return Boolean.FALSE;
        }
        if (type == Integer.TYPE) {
            return Integer.valueOf(0);
        }
        return null;
    }
}
