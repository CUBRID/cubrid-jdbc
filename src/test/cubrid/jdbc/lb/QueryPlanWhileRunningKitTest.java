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

import cubrid.jdbc.driver.CUBRIDStatement;
import cubrid.jdbc.driver.KitServer;
import java.sql.Connection;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;

/**
 * r6 m6: getQueryplan(String) from another thread while a read runs, on the kit cluster whose
 * execution holds the physical connection's monitor as core's does. Core's plan request waits for
 * the request running on its connection; LB's waits for the running statement, so it cannot record
 * its own leg as the one a failing read ran on.
 */
public class QueryPlanWhileRunningKitTest {
    private final LbKit kit = new LbKit(2);
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @After
    public void tearDown() {
        threads.shutdownNow();
        kit.close();
    }

    @Test(timeout = 60000)
    public void aPlanRequestWaitsForTheRunningReadAndLeavesItsFailureToItsLeg() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement reader = conn.createStatement();
        final Statement planner = conn.createStatement();
        final String read = "SELECT a FROM t";
        final KitServer.Hold held = kit.server.hold("EXECUTE " + read);
        final Future<?> reading = threads.submit(() -> LbKitTest.rows(reader.executeQuery(read)));
        assertTrue(held.reached.await(10, TimeUnit.SECONDS));

        final Future<?> planning =
                threads.submit(
                        () -> {
                            try {
                                return ((CUBRIDStatement) planner)
                                        .getQueryplan("UPDATE t SET a = 9");
                            } catch (RuntimeException kitAnswersNoPlan) {
                                return null; // the kit's statement does not answer plans
                            }
                        });
        Thread.sleep(300);
        assertFalse("the plan request ran beside the read", planning.isDone());
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        held.release.countDown();
        reading.get(10, TimeUnit.SECONDS);
        planning.get(10, TimeUnit.SECONDS);
        conn.createStatement().executeUpdate("UPDATE t SET a = 5");

        assertEquals("the write connection was replaced", 1, kit.server.dials(kit.rw(1)));
        boolean readLegFailedOver = false;
        for (String line : kit.log()) {
            readLegFailedOver |= line.contains("FAILOVER [RO] failed=" + kit.ro(2));
        }
        assertTrue(kit.log().toString(), readLegFailedOver);
    }

    /**
     * r9 m23 (R6): the plan request without a SQL text waits too. Its statement's last run was on
     * the write leg, beside the held read.
     */
    @Test(timeout = 60000)
    public void aPlanRequestWithoutATextWaitsForTheRunningRead() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement reader = conn.createStatement();
        final Statement planner = conn.createStatement();
        planner.executeUpdate("UPDATE t SET a = 1");
        final String read = "SELECT a FROM t";
        final KitServer.Hold held = kit.server.hold("EXECUTE " + read);
        final Future<?> reading = threads.submit(() -> LbKitTest.rows(reader.executeQuery(read)));
        assertTrue(held.reached.await(10, TimeUnit.SECONDS));

        final Future<String> planning =
                threads.submit(() -> ((CUBRIDStatement) planner).getQueryplan());
        Thread.sleep(300);

        assertFalse("the plan request ran beside the read", planning.isDone());
        held.release.countDown();
        reading.get(10, TimeUnit.SECONDS);
        planning.get(10, TimeUnit.SECONDS);
    }
}
