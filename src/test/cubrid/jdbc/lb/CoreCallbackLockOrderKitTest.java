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

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.driver.KitConnection;
import cubrid.jdbc.jci.KitLob;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import org.junit.After;
import org.junit.Test;

/**
 * r7 M1: core calls back into the owner of the value objects a leg produces, the LB connection,
 * while it holds that leg: a fetch decoding a CLOB asks the owner for its socket's charset. Every
 * LB path takes the LB connection before a leg, so the callback must take no lock of LB's, or a
 * thread fetching and another using the same connection wait for each other forever.
 */
public class CoreCallbackLockOrderKitTest {
    private final LbKit kit = new LbKit(2);

    @After
    public void tearDown() throws Exception {
        // A deadlocked scenario holds the connection's locks forever: close it off this thread.
        final Thread closer =
                new Thread("kit-close") {
                    @Override
                    public void run() {
                        kit.close();
                    }
                };
        closer.setDaemon(true);
        closer.start();
        closer.join(5000);
    }

    /** What the other thread does with the connection while the fetch decodes a CLOB. */
    private interface Use {
        void run(LoadBalanceConnection conn, Statement st, Connection rw) throws Exception;
    }

    private void assertNoWaitForEachOther(final Use use) throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        st.executeQuery("SELECT a FROM t").close(); // the read leg is open on its own connection
        final Connection ro = conn.getConnectionManager().boundConnection(SessionLeg.RO);
        final Connection rw = conn.getConnectionManager().boundConnection(SessionLeg.RW);
        final CountDownLatch fetching = new CountDownLatch(1);
        final Throwable[] failed = new Throwable[2];

        final Thread fetch =
                new Thread("fetch") {
                    @Override
                    public void run() {
                        try {
                            synchronized (ro) { // CUBRIDResultSet.next() holds its connection
                                fetching.countDown();
                                Thread.sleep(300); // the other thread takes its locks meanwhile
                                KitLob.decodeClob(((KitConnection) ro).kitU());
                            }
                        } catch (Throwable t) {
                            failed[0] = t;
                        }
                    }
                };
        final Thread other =
                new Thread("other") {
                    @Override
                    public void run() {
                        try {
                            fetching.await();
                            use.run(conn, st, rw);
                        } catch (Throwable t) {
                            failed[1] = t;
                        }
                    }
                };
        fetch.setDaemon(true);
        other.setDaemon(true);
        fetch.start();
        other.start();
        fetch.join(5000);
        other.join(5000);

        final long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
        if (deadlocked != null) {
            for (long id : deadlocked) {
                assertTrue(
                        "the two threads wait for each other",
                        id != fetch.getId() && id != other.getId());
            }
        }
        assertTrue("the fetch finished", !fetch.isAlive());
        assertTrue("the other thread finished", !other.isAlive());
        assertNull("fetch: " + failed[0], failed[0]);
        assertNull("other: " + failed[1], failed[1]);
    }

    @Test
    public void aClobFetchDoesNotWaitForAStatementOnTheSameConnection() throws Exception {
        assertNoWaitForEachOther(
                new Use() {
                    public void run(LoadBalanceConnection conn, Statement st, Connection rw)
                            throws Exception {
                        st.executeQuery("SELECT a FROM t").close(); // on the read leg
                    }
                });
    }

    /** A pool's reaper closes a connection another thread still reads. */
    @Test
    public void aClobFetchDoesNotWaitForACloseOnAnotherThread() throws Exception {
        assertNoWaitForEachOther(
                new Use() {
                    public void run(LoadBalanceConnection conn, Statement st, Connection rw)
                            throws Exception {
                        conn.close();
                    }
                });
    }

    /** Core commits the write leg itself when a result set of it closes in autocommit. */
    @Test
    public void aClobFetchDoesNotWaitForTheWriteLegsOwnCommit() throws Exception {
        assertNoWaitForEachOther(
                new Use() {
                    public void run(LoadBalanceConnection conn, Statement st, Connection rw)
                            throws Exception {
                        rw.commit();
                    }
                });
    }

    /**
     * r9 m13: a prepared statement's run takes its monitor after the connection's, and its setter
     * takes it alone; the callback takes neither.
     */
    @Test
    public void aClobFetchDoesNotWaitForAPreparedStatementsSetterOrRun() throws Exception {
        assertNoWaitForEachOther(
                new Use() {
                    public void run(LoadBalanceConnection conn, Statement st, Connection rw)
                            throws Exception {
                        final PreparedStatement ps =
                                conn.prepareStatement("SELECT a FROM t WHERE a = ?");
                        ps.setInt(1, 1);
                        ps.executeQuery().close(); // on the read leg
                        ps.setInt(1, 2);
                    }
                });
    }
}
