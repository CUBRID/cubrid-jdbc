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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.KitServer;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.After;
import org.junit.Test;

/**
 * cancel() from another thread while a statement runs, on the kit cluster, whose execution holds
 * the physical connection's monitor as core's does. Core's cancel() and a statement's isClosed()
 * take no lock, so the cancel reaches the server while the statement still runs (spec §14.1).
 */
public class CancelWhileRunningKitTest {
    private static final long AT_ONCE_MS = 1000;

    private final LbKit kit = new LbKit(2);
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @After
    public void tearDown() {
        threads.shutdownNow();
        kit.close();
    }

    @Test(timeout = 30000)
    public void aCancelReachesTheServerWhileAWriteRuns() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement running = conn.createStatement();
        final Statement other = conn.createStatement();
        final String held = "EXECUTE UPDATE t SET a = 1";

        whileServerHolds(
                held,
                () -> running.executeUpdate("UPDATE t SET a = 1"),
                () -> {
                    running.cancel();
                    assertFalse("another statement is open", other.isClosed());
                    return other.getMaxRows();
                });

        assertCancelSentBefore(held);
    }

    @Test(timeout = 30000)
    public void aCancelReachesTheServerWhileAPreparedWriteRuns() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final PreparedStatement running = conn.prepareStatement("UPDATE t SET a = 2");
        final String held = "EXECUTE UPDATE t SET a = 2";

        whileServerHolds(held, running::executeUpdate, cancel(running));

        assertCancelSentBefore(held);
    }

    @Test(timeout = 30000)
    public void aCancelReachesTheServerWhileACallRuns() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final CallableStatement running = conn.prepareCall("CALL p()");
        final String held = "CALL CALL p()";

        whileServerHolds(held, running::execute, cancel(running));

        assertCancelSentBefore(held);
    }

    @Test(timeout = 30000)
    public void aCancelReachesTheServerWhileAReadRunsOnTheWriteConnection() throws Exception {
        final Connection conn = kit.open("readWeight=master:1");
        final Statement running = conn.createStatement();
        final String held = "EXECUTE SELECT a FROM t";

        whileServerHolds(held, () -> running.executeQuery("SELECT a FROM t"), cancel(running));

        assertCancelSentBefore(held);
    }

    /** The failover dials under the session's lock; an idle statement does not wait for it. */
    @Test(timeout = 30000)
    public void aCancelReturnsWhileAnotherStatementDialsANewWriteLeg() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement writer = conn.createStatement();
        final Statement idle = conn.createStatement();
        kit.server.dialTimeoutMillis(3000);
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        kit.server.fault(kit.rw(2), KitServer.Fault.DIAL_TIMEOUT);

        final Future<?> write = threads.submit(() -> writer.executeUpdate("UPDATE t SET a = 7"));
        while (kit.server.dials(kit.rw(2)) == 0) {
            Thread.sleep(10);
        }
        returnsAtOnce(cancel(idle));
        assertEquals(Boolean.FALSE, returnsAtOnce(writer::isClosed));

        try {
            write.get(10, TimeUnit.SECONDS);
            fail("no write broker answers");
        } catch (ExecutionException expected) {
            // both write brokers are gone
        }
    }

    private static Callable<Object> cancel(final Statement s) {
        return () -> {
            s.cancel();
            return null;
        };
    }

    /**
     * Runs {@code running} until the server holds {@code held}, then {@code other} from another
     * thread, which must return while the statement is still held.
     */
    private void whileServerHolds(
            final String held, final Callable<?> running, final Callable<?> other)
            throws Exception {
        final KitServer.Hold hold = kit.server.hold(held);
        final Future<?> run = threads.submit(running);
        try {
            assertTrue("the server holds " + held, hold.reached.await(10, TimeUnit.SECONDS));
            returnsAtOnce(other);
        } finally {
            hold.release.countDown();
        }
        run.get(10, TimeUnit.SECONDS);
    }

    private Object returnsAtOnce(final Callable<?> call) throws Exception {
        try {
            return threads.submit(call).get(AT_ONCE_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException blocked) {
            fail("the call waited for another thread's statement");
            return null;
        }
    }

    private void assertCancelSentBefore(final String held) {
        final List<String> sent = new ArrayList<String>();
        for (KitServer.Request r : kit.server.requests()) {
            sent.add(r.what);
        }
        final int cancel = sent.indexOf("CANCEL");
        assertTrue(
                "CANCEL went out while " + held + " ran: " + sent,
                cancel >= 0 && cancel < sent.lastIndexOf(held));
    }
}
