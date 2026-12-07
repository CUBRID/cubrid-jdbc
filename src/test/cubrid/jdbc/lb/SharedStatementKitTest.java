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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.driver.KitServer;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;

/**
 * r9 m13: two threads on one statement. Core's setters and batch calls take the statement's
 * monitor, and its runs take the connection's and then the statement's, so a call made while a run
 * of the statement is under way waits for it and counts for the next run. LB's do the same. The
 * broker holds the run; the other thread must be blocked on the statement it called.
 */
public class SharedStatementKitTest {
    private static final long WAIT_MS = 3000;

    private final LbKit kit = new LbKit(2);
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @After
    public void tearDown() {
        threads.shutdownNow();
        kit.close();
    }

    interface Body {
        void run() throws Exception;
    }

    @Test
    public void anAddBatchWhileTheBatchRunsGoesInTheNextBatchAsOnCore() throws Exception {
        final Connection core =
                kit.server.getConnection(
                        "jdbc:cubrid:" + kit.rw(1) + ":kitdb:::", new Properties());
        assertEquals("core", Arrays.asList("1", "1", "1"), batchTwice(core.createStatement()));
        final Connection lb = kit.open("readWeight=slave:1");
        assertEquals("LB", Arrays.asList("1", "1", "2"), batchTwice(lb.createStatement()));
    }

    /** The first batch's length, the second's, and how many times row 2 was sent so far. */
    private List<String> batchTwice(final Statement st) throws Exception {
        st.addBatch("INSERT INTO t VALUES (1)");
        final int[][] first = new int[1][];
        assertWaitsWhileHeld(
                "BATCH 1 INSERT INTO t VALUES (1)",
                st,
                () -> first[0] = st.executeBatch(),
                () -> st.addBatch("INSERT INTO t VALUES (2)"));
        final int second = st.executeBatch().length;
        return Arrays.asList(
                String.valueOf(first[0].length),
                String.valueOf(second),
                String.valueOf(sent("BATCH 1 INSERT INTO t VALUES (2)")));
    }

    /**
     * A session SET added while the batch ran is not part of it: the read leg runs it only once the
     * write leg did, with the next batch (I3).
     */
    @Test
    public void aSetAddedWhileTheBatchRunsRunsOnTheReadLegOnlyAfterItsBatch() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        conn.createStatement().executeQuery("SELECT a FROM t").close();
        final String ro = conn.getCurrentRoEndpoint().getId();
        final String set = "SET TIMEZONE 'Asia/Seoul'";
        final Statement st = conn.createStatement();
        st.addBatch("INSERT INTO t VALUES (1)");
        assertWaitsWhileHeld(
                "BATCH 1 INSERT INTO t VALUES (1)",
                st,
                () -> st.executeBatch(),
                () -> st.addBatch(set));

        conn.createStatement().executeQuery("SELECT a FROM t").close();
        assertEquals("before its batch", 0, kit.runs(ro, set));
        assertEquals(1, st.executeBatch().length);
        conn.createStatement().executeQuery("SELECT a FROM t").close();
        assertEquals("after its batch", 1, kit.runs(ro, set));
    }

    @Test
    public void aPreparedStatementsSetterAndRowWaitForItsBatch() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?)");
        ps.setInt(1, 1);
        ps.addBatch();
        final int[][] first = new int[1][];
        assertWaitsWhileHeld(
                "BATCH 1 INSERT INTO t VALUES (?)",
                ps,
                () -> first[0] = ps.executeBatch(),
                () -> {
                    ps.setInt(1, 2);
                    ps.addBatch();
                });

        assertEquals(1, first[0].length);
        assertEquals(1, ps.executeBatch().length);
        assertEquals(2, sent("BATCH 1 INSERT INTO t VALUES (?)"));
    }

    @Test
    public void clearParametersWaitsForTheRunThatBoundThem() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?)");
        ps.setInt(1, 1);
        assertWaitsWhileHeld(
                "EXECUTE INSERT INTO t VALUES (?) [1]",
                ps,
                () -> ps.executeUpdate(),
                () -> ps.clearParameters());
    }

    @Test
    public void aCallableStatementsSetterWaitsForItsRun() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        cs.setInt(1, 1);
        assertWaitsWhileHeld("CALL CALL q(?) [1]", cs, () -> cs.execute(), () -> cs.setInt(1, 2));

        cs.execute();
        assertEquals(1, sent("CALL CALL q(?) [2]"));
    }

    /**
     * Runs {@code run} until the broker holds {@code held}, then {@code other} on another thread,
     * which must be blocked on {@code statement}'s monitor until the broker answers.
     */
    private void assertWaitsWhileHeld(
            final String held, final Object statement, final Callable<?> run, final Body other)
            throws Exception {
        final KitServer.Hold hold = kit.server.hold(held);
        final Future<?> running = threads.submit(run);
        final Throwable[] failed = new Throwable[1];
        final Thread caller =
                new Thread("other") {
                    @Override
                    public void run() {
                        try {
                            other.run();
                        } catch (Throwable t) {
                            failed[0] = t;
                        }
                    }
                };
        caller.setDaemon(true);
        try {
            assertTrue("the broker holds " + held, hold.reached.await(10, TimeUnit.SECONDS));
            caller.start();
            assertTrue("the other call waits on the statement", blockedOn(caller, statement));
        } finally {
            hold.release.countDown();
        }
        running.get(10, TimeUnit.SECONDS);
        caller.join(10000);
        assertTrue("the other call returned", !caller.isAlive());
        assertNull("the other call: " + failed[0], failed[0]);
    }

    private static boolean blockedOn(final Thread thread, final Object monitor)
            throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (System.nanoTime() < end && thread.isAlive()) {
            final ThreadInfo info =
                    ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
            if (info != null
                    && info.getThreadState() == Thread.State.BLOCKED
                    && info.getLockInfo() != null
                    && info.getLockInfo().getIdentityHashCode()
                            == System.identityHashCode(monitor)) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }

    private int sent(final String what) {
        int n = 0;
        for (KitServer.Request r : kit.server.requests()) {
            if (r.what.equals(what)) {
                n++;
            }
        }
        return n;
    }
}
