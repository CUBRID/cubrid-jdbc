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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.config.LoadBalanceUrlParser;
import cubrid.jdbc.lb.connection.EndpointConnManager;
import cubrid.jdbc.lb.connection.JdbcConnectionFactory;
import cubrid.jdbc.lb.connection.LegBinding;
import cubrid.jdbc.lb.log.LbLogDedup;
import cubrid.jdbc.lb.log.LogTestAccess;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Held-back tallies are written when the last LB connection closes. The shutdown hook that also
 * writes them races {@code java.util.logging}'s own, which removes every handler first.
 */
public class LoadBalanceConnectionLogFlushTest {
    private static final String URL =
            "jdbc:cubrid:loadbalance://10.1.0.1:30000:33000,10.1.0.2:30000/tdb:dba:pw:";
    private static final Logger LB = Logger.getLogger(LoadBalanceConnection.class.getName());

    private Logger lbLogger;
    private CapturingHandler captured;

    /**
     * r9 m19: the last close is the count reaching zero, so a connection another test left open
     * would be closed by its finalize() in the middle of a test here. The class runs in its own JVM
     * (build.xml, build.gradle.kts) and every test closes what it opens.
     */
    @Before
    public void setUp() throws Exception {
        LbLogDedup.drain();
        lbLogger = Logger.getLogger("cubrid.jdbc.lb");
        lbLogger.setLevel(Level.ALL);
        lbLogger.setUseParentHandlers(false);
        captured = new CapturingHandler();
        lbLogger.addHandler(captured);
        assertEquals("runs in its own JVM", 0, LbTestAccess.liveConnections().get());
    }

    @After
    public void tearDown() {
        lbLogger.removeHandler(captured);
        lbLogger.setLevel(null);
        lbLogger.setUseParentHandlers(true);
        LbLogDedup.drain();
    }

    /**
     * One shutdown flush is kept while an LB connection is open, and removed with the last one, so
     * an undeployed application's class loader is not held by it.
     */
    @Test
    public void theShutdownFlushLivesAsLongAsAConnection() throws SQLException {
        LoadBalanceConnection first = open();
        LoadBalanceConnection second = open();
        try {
            assertTrue(
                    "an open connection has the shutdown flush",
                    LbTestAccess.exitFlushHook() != null);

            first.close();
            assertTrue("the pool is still open", LbTestAccess.exitFlushHook() != null);
            second.close();
            assertTrue("the last close removes it", LbTestAccess.exitFlushHook() == null);
        } finally {
            first.close();
            second.close();
        }
    }

    /**
     * r7 m10: a close that fails part way still takes the connection off the JVM-wide count, so the
     * last close removes the shutdown flush. Left counted, the hook stayed for good: finalize()
     * does not close a connection whose close already began.
     */
    @Test
    public void aCloseThatFailsPartWayStillRemovesTheShutdownFlush() throws SQLException {
        final LoadBalanceConnection conn = open();
        conn.setConnectionManager(managerWhoseReleaseFails());
        try {
            conn.close();
        } catch (IllegalStateException releaseFailed) {
            // what failed is reported
        }

        assertEquals(0, LbTestAccess.liveConnections().get());
        assertTrue("the last close removes it", LbTestAccess.exitFlushHook() == null);
    }

    /**
     * r7 m10: a connection that fails to bind is closed whatever it throws, so it does not stay on
     * the JVM-wide count. Only an SQLException closed it.
     */
    @Test
    public void aConnectionThatFailsToBindWithARuntimeExceptionIsNotCounted() throws SQLException {
        try {
            LoadBalanceConnection.openFromSettings(
                    URL,
                    new Properties(),
                    LoadBalanceSettings.fromUrl(LoadBalanceUrlParser.parse(URL)),
                    new JdbcConnectionFactory() {
                        public Connection getConnection(final String url, final Properties info) {
                            throw new IllegalStateException("dial failed");
                        }
                    });
            fail("the dial failed");
        } catch (IllegalStateException dialFailed) {
            // what failed is reported
        }

        assertEquals(0, LbTestAccess.liveConnections().get());
        assertTrue("no open connection keeps it", LbTestAccess.exitFlushHook() == null);
    }

    private static EndpointConnManager managerWhoseReleaseFails() {
        return (EndpointConnManager)
                Proxy.newProxyInstance(
                        EndpointConnManager.class.getClassLoader(),
                        new Class<?>[] {EndpointConnManager.class},
                        new InvocationHandler() {
                            public Object invoke(final Object p, final Method m, final Object[] a) {
                                if ("releasePhysicalConnections".equals(m.getName())) {
                                    throw new IllegalStateException("release failed");
                                }
                                if ("binding".equals(m.getName())) {
                                    return LegBinding.UNBOUND;
                                }
                                if (m.getReturnType() == Boolean.TYPE) {
                                    return Boolean.FALSE;
                                }
                                if (m.getReturnType() == Integer.TYPE) {
                                    return Integer.valueOf(0);
                                }
                                return null;
                            }
                        });
    }

    @Test
    public void closingTheLastConnectionWritesTheHeldBackTally() throws SQLException {
        LoadBalanceConnection first = open();
        LoadBalanceConnection second = open();
        try {
            for (int i = 0; i < 3; i++) {
                LbLogDedup.warn(
                        LB,
                        "conn#" + i,
                        "FAILBACK|RO|replica|slave",
                        "LB FAILBACK [RO]: replica -> slave");
            }

            first.close();
            first.close();
            assertEquals("the pool is still open: keep collapsing", 0, suppressed().size());

            second.close();
            List<String> tallies = suppressed();
            assertEquals(1, tallies.size());
            assertTrue(tallies.get(0), tallies.get(0).startsWith("LB SUPPRESSED: 2 further"));
        } finally {
            first.close();
            second.close();
        }
    }

    /**
     * r6 m8: a window that is over is reported when a connection opens or closes, so a burst no
     * other record follows is not held until the last connection closes.
     */
    @Test
    public void aWindowThatIsOverIsReportedWhenAConnectionOpensOrCloses() throws Exception {
        LoadBalanceConnection first = open();
        LoadBalanceConnection second = open();
        LoadBalanceConnection third = null;
        try {
            burst("FAILBACK|RO|replica|slave");
            Thread.sleep(250L);
            first.close();
            assertEquals("written at a close", 1, suppressed().size());

            burst("FAILBACK|RO|slave|replica");
            Thread.sleep(250L);
            third = open();
            assertEquals("written at an open", 2, suppressed().size());
        } finally {
            first.close();
            second.close();
            if (third != null) {
                third.close();
            }
        }
    }

    /** Three occurrences of {@code key} in a 100 ms window. */
    private static void burst(final String key) {
        for (int i = 0; i < 3; i++) {
            LogTestAccess.warn(LB, "conn#" + i, key, "LB FAILBACK [RO]: " + key, 100L);
        }
    }

    private static LoadBalanceConnection open() throws SQLException {
        return new LoadBalanceConnection(
                LoadBalanceSettings.fromUrl(LoadBalanceUrlParser.parse(URL)));
    }

    private List<String> suppressed() {
        List<String> out = new ArrayList<String>();
        for (LogRecord r : captured.records) {
            if (r.getMessage().startsWith("LB SUPPRESSED")) {
                out.add(r.getMessage());
            }
        }
        return out;
    }

    private static final class CapturingHandler extends Handler {
        private final List<LogRecord> records = new ArrayList<LogRecord>();

        @Override
        public void publish(final LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
