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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.driver.KitServer;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.After;
import org.junit.Test;

/**
 * r9 m12: a PreparedStatement's getMetaData() and setters while another thread's statement runs on
 * the same connection. Core answers both from what its prepare returned and waits for no other
 * statement; LB's getMetaData() does too while the statement it prepared is open. The first setter
 * after a leg change prepares the statement again there, and so waits for the statement running on
 * that leg (spec §15.5.14).
 */
public class PreparedStatementWhileRunningKitTest {
    private final LbKit kit = new LbKit(2);
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @After
    public void tearDown() {
        threads.shutdownNow();
        kit.close();
    }

    @Test(timeout = 60000)
    public void getMetaDataAnswersBesideARunningStatement() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        final PreparedStatement ps = conn.prepareStatement("SELECT b FROM t WHERE b = ?");
        final Statement reader = conn.createStatement();
        final String read = "SELECT a FROM t";
        final KitServer.Hold held = kit.server.hold("EXECUTE " + read);
        final Future<?> reading = threads.submit(() -> LbKitTest.rows(reader.executeQuery(read)));
        assertTrue(held.reached.await(10, TimeUnit.SECONDS));
        try {
            final Future<ResultSetMetaData> meta = threads.submit(ps::getMetaData);
            assertNull("the kit's prepare returns no columns", meta.get(5, TimeUnit.SECONDS));
        } finally {
            held.release.countDown();
        }
        reading.get(10, TimeUnit.SECONDS);

        // Its read leg replaced, the statement it prepared is closed: prepared again to answer.
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        LbKitTest.rows(reader.executeQuery(read));
        assertNull(ps.getMetaData());
    }

    @Test(timeout = 60000)
    public void theFirstSetterAfterALegChangeWaitsForTheStatementRunningThere() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        final PreparedStatement ps = conn.prepareStatement("UPDATE t SET a = ?");
        ps.setInt(1, 1);
        ps.executeUpdate();
        final Statement other = conn.createStatement();
        final String update = "UPDATE t SET c = 1";

        assertTrue("without a leg change", setterReturnsWithin(5000, other, update, ps));

        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        try {
            conn.createStatement().executeUpdate("UPDATE t SET b = 1");
        } catch (SQLException lost) {
            // a write sent is not run again; the write leg moved
        }
        assertEquals(kit.rw(2), conn.getCurrentRwEndpoint().getId());
        assertFalse("after a leg change", setterReturnsWithin(300, other, update, ps));
    }

    /** Whether {@code ps.setInt} returns within {@code ms} while {@code other} runs {@code sql}. */
    private boolean setterReturnsWithin(
            final long ms, final Statement other, final String sql, final PreparedStatement ps)
            throws Exception {
        final KitServer.Hold held = kit.server.hold("EXECUTE " + sql);
        final Future<?> running = threads.submit(() -> other.executeUpdate(sql));
        assertTrue(held.reached.await(10, TimeUnit.SECONDS));
        final Future<?> setting =
                threads.submit(
                        () -> {
                            ps.setInt(1, 5);
                            return null;
                        });
        boolean returned;
        try {
            setting.get(ms, TimeUnit.MILLISECONDS);
            returned = true;
        } catch (TimeoutException waiting) {
            returned = false;
        } finally {
            held.release.countDown();
        }
        running.get(10, TimeUnit.SECONDS);
        setting.get(10, TimeUnit.SECONDS);
        return returned;
    }
}
