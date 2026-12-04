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

package cubrid.jdbc.lb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UUnreachableHostList;
import cubrid.jdbc.lb.config.Endpoint;
import cubrid.jdbc.lb.config.EndpointTopology;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.connection.ConnectionTestAccess;
import cubrid.jdbc.lb.connection.EndpointConnManager;
import cubrid.jdbc.lb.connection.JdbcConnectionFactory;
import cubrid.jdbc.lb.state.SharedSelectorState;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Test;

/**
 * r7 m7: the write leg's DatabaseMetaData that LB keeps for the connection. A failover that ran
 * between a metadata fetch and its caching left the closed handle of the replaced write connection
 * cached, and every metadata call failed (-21122) until the next failover.
 */
public final class MetaDataCacheRaceTest {
    private static final Endpoint NODE1 = new Endpoint("mdrnode1", 33000);
    private static final Endpoint NODE2 = new Endpoint("mdrnode2", 33000);
    private static final Endpoint NODE2_RO = new Endpoint("mdrnode2", 33002);

    private final Set<String> down = new HashSet<String>();
    // Once armed, the first time the metadata thread reads the binding without the connection's
    // monitor (after its fetch, before it is kept), another thread fails the write leg over.
    private final AtomicBoolean armed = new AtomicBoolean();
    private Thread metaDataThread;
    private LoadBalanceConnection conn;

    @After
    public void tearDown() throws SQLException {
        conn.close();
        UUnreachableHostList.getInstance().remove(NODE1.getId());
    }

    @Test
    public void aFailoverDuringAMetaDataFetchLeavesNoClosedHandleCached() throws Exception {
        open();
        final DatabaseMetaData md = conn.getMetaData();
        metaDataThread = Thread.currentThread();
        armed.set(true);
        try {
            md.getDriverName(); // the handle it fetched may be the replaced connection's
        } catch (SQLException closedUnderIt) {
            assertEquals(CUBRIDJDBCErrorCode.dbmetadata_closed, closedUnderIt.getErrorCode());
        }
        assertTrue("the failover ran in the window", !armed.get());
        assertEquals(NODE2, conn.getCurrentRwEndpoint());

        assertEquals("driver@" + NODE2.getId(), md.getDriverName());
        assertEquals("driver@" + NODE2.getId(), md.getDriverName());
    }

    private void open() throws SQLException {
        final EndpointTopology topo =
                new EndpointTopology(
                        Arrays.asList(NODE1, NODE2),
                        Arrays.asList(NODE2_RO),
                        Collections.<Endpoint>emptyList());
        final LoadBalanceSettings settings = LbTestSettings.forTopology(topo);
        conn = new LoadBalanceConnection(settings);
        final EndpointConnManager real =
                ConnectionTestAccess.newSessionPhysicalConnManager(
                        "jdbc:cubrid:localhost:30000:testdb:public::",
                        new Properties(),
                        settings,
                        new JdbcConnectionFactory() {
                            public Connection getConnection(final String url, final Properties i)
                                    throws SQLException {
                                for (Endpoint each : Arrays.asList(NODE1, NODE2, NODE2_RO)) {
                                    if (url.contains(":" + each.getId() + ":")) {
                                        if (down.contains(each.getId())) {
                                            throw new SQLException(
                                                    "down", null, UErrorCode.CAS_ER_FREE_SERVER);
                                        }
                                        return leg(each);
                                    }
                                }
                                throw new IllegalStateException(url);
                            }
                        });
        conn.setConnectionManager(
                (EndpointConnManager)
                        Proxy.newProxyInstance(
                                EndpointConnManager.class.getClassLoader(),
                                new Class<?>[] {EndpointConnManager.class},
                                new InvocationHandler() {
                                    public Object invoke(
                                            final Object p, final Method m, final Object[] a)
                                            throws Throwable {
                                        if ("binding".equals(m.getName())
                                                && Thread.currentThread() == metaDataThread
                                                && !Thread.holdsLock(conn)
                                                && armed.compareAndSet(true, false)) {
                                            failTheWriteLegOverOnAnotherThread();
                                        }
                                        try {
                                            return m.invoke(real, a);
                                        } catch (InvocationTargetException e) {
                                            throw e.getCause();
                                        }
                                    }
                                }));
        conn.setSharedSelectorState(new SharedSelectorState());
        conn.initSessionBindings(topo);
    }

    private void failTheWriteLegOverOnAnotherThread() throws InterruptedException {
        final Thread other =
                new Thread(
                        new Runnable() {
                            public void run() {
                                down.add(NODE1.getId());
                                UUnreachableHostList.getInstance().add(NODE1.getId());
                                try {
                                    conn.createStatement().executeUpdate("UPDATE t SET a = 1");
                                } catch (SQLException lost) {
                                    // a write the dead leg did not answer is reported
                                }
                            }
                        });
        other.start();
        other.join(10000);
    }

    /** A physical leg whose metadata names its node and is closed with it, as core's is. */
    private Connection leg(final Endpoint node) {
        final boolean[] closed = {false};
        return (Connection)
                Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        new InvocationHandler() {
                            public Object invoke(final Object p, final Method m, final Object[] a)
                                    throws SQLException {
                                final String name = m.getName();
                                if ("close".equals(name)) {
                                    closed[0] = true;
                                    return null;
                                }
                                if ("isClosed".equals(name)) {
                                    return Boolean.valueOf(closed[0]);
                                }
                                if ("getHoldability".equals(name)) {
                                    return Integer.valueOf(ResultSet.HOLD_CURSORS_OVER_COMMIT);
                                }
                                if ("getMetaData".equals(name)) {
                                    return metaData(node, closed);
                                }
                                if ("createStatement".equals(name)) {
                                    return statement(node);
                                }
                                return zero(m.getReturnType());
                            }
                        });
    }

    private static DatabaseMetaData metaData(final Endpoint node, final boolean[] legClosed) {
        return (DatabaseMetaData)
                Proxy.newProxyInstance(
                        DatabaseMetaData.class.getClassLoader(),
                        new Class<?>[] {DatabaseMetaData.class},
                        new InvocationHandler() {
                            public Object invoke(final Object p, final Method m, final Object[] a)
                                    throws SQLException {
                                if (legClosed[0]) {
                                    throw new SQLException(
                                            "closed", null, CUBRIDJDBCErrorCode.dbmetadata_closed);
                                }
                                if ("getDriverName".equals(m.getName())) {
                                    return "driver@" + node.getId();
                                }
                                return zero(m.getReturnType());
                            }
                        });
    }

    private Statement statement(final Endpoint node) {
        return (Statement)
                Proxy.newProxyInstance(
                        Statement.class.getClassLoader(),
                        new Class<?>[] {Statement.class},
                        new InvocationHandler() {
                            public Object invoke(final Object p, final Method m, final Object[] a)
                                    throws SQLException {
                                if (m.getName().startsWith("execute")
                                        && down.contains(node.getId())) {
                                    throw new SQLException(
                                            "lost", null, UErrorCode.ER_COMMUNICATION);
                                }
                                return zero(m.getReturnType());
                            }
                        });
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
