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
import static org.junit.Assert.assertNotEquals;

import cubrid.jdbc.jci.UConnection;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/** abort() on a pooled or XA connection runs the wrapper's close() on the executor's thread. */
public final class PooledConnectionAbortTest {

    @Test(timeout = 10000)
    public void thePoolIsToldOutsideTheConnectionsLock() throws Exception {
        CUBRIDPooledConnection pooled = new CUBRIDPooledConnection(new Idle());
        Connection logical = pooled.getConnection();
        AtomicReference<Thread> executorThread = new AtomicReference<Thread>();

        synchronized (pooled) {
            logical.abort(
                    task -> {
                        Thread t = new Thread(task, "abort-executor");
                        t.setDaemon(true);
                        executorThread.set(t);
                        t.start();
                    });
            Thread t = executorThread.get();
            while (t.getState() != Thread.State.BLOCKED) {
                Thread.sleep(10);
            }

            MonitorInfo[] locked =
                    ManagementFactory.getThreadMXBean()
                            .getThreadInfo(new long[] {t.getId()}, true, false)[0]
                            .getLockedMonitors();
            for (MonitorInfo monitor : locked) {
                assertNotEquals(
                        "the pool is told while the connection's lock is held",
                        System.identityHashCode(logical),
                        monitor.getIdentityHashCode());
            }
        }
        executorThread.get().join(2000);
        assertEquals(Thread.State.TERMINATED, executorThread.get().getState());
    }

    @Test(timeout = 10000)
    public void theXaConnectionIsToldOutsideTheConnectionsLock() throws Exception {
        CUBRIDXAConnection xa =
                new CUBRIDXAConnection(
                        new CUBRIDXADataSource(), "localhost", 33000, "db", "dba", "") {
                    @Override
                    UConnection createUConnection() throws SQLException {
                        return new Idle();
                    }
                };
        Connection logical = xa.getConnection();
        AtomicReference<Thread> executorThread = new AtomicReference<Thread>();

        synchronized (xa) {
            logical.abort(
                    task -> {
                        Thread t = new Thread(task, "abort-executor");
                        t.setDaemon(true);
                        executorThread.set(t);
                        t.start();
                    });
            Thread t = executorThread.get();
            while (t.getState() != Thread.State.BLOCKED) {
                Thread.sleep(10);
            }

            MonitorInfo[] locked =
                    ManagementFactory.getThreadMXBean()
                            .getThreadInfo(new long[] {t.getId()}, true, false)[0]
                            .getLockedMonitors();
            for (MonitorInfo monitor : locked) {
                assertNotEquals(
                        "the XA connection is told while the connection's lock is held",
                        System.identityHashCode(logical),
                        monitor.getIdentityHashCode());
            }
        }
        executorThread.get().join(2000);
        assertEquals(Thread.State.TERMINATED, executorThread.get().getState());
    }

    private static final class Idle extends UConnection {
        @Override
        public int getPrepStmtCacheSize() {
            return 0;
        }

        public void endTransaction(final boolean type) {}

        protected void closeInternal() {}

        public void setAutoCommit(final boolean autoCommit) {}

        public boolean getAutoCommit() {
            return true;
        }
    }
}
