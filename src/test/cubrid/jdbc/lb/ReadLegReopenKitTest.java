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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Test;

/**
 * A read leg its node closed (a fetch timeout), reopened on the kit cluster. Core's reconnect skips
 * a host on its unreachable list; the reopen skips a node listed unreachable until its probe, as
 * the failover ladder does. A setter reaches no server in core: one checked again after its
 * statement's leg was replaced neither reopens nor fails back a read leg.
 */
public class ReadLegReopenKitTest {
    private final LbKit kit = new LbKit(2);
    private final ExecutorService timer = Executors.newSingleThreadExecutor();

    @After
    public void tearDown() {
        kit.close();
        timer.shutdownNow();
    }

    /** A read whose fetch times out: core closes its leg. */
    private static void fetchTimesOut(final ResultSet open) {
        try {
            LbKitTest.rows(open);
            fail("the fetch times out");
        } catch (SQLException closedTheLeg) {
            // core closed the read leg
        }
    }

    /** r6 m4 (a): the setter dials nothing and the execution dials the silent node once. */
    @Test(timeout = 60000)
    public void aSetterThenAnExecutionDialASilentReadNodeOnce() throws Exception {
        kit.server.dialTimeoutMillis(1500);
        final Connection c = kit.open("readWeight=slave:1");
        c.setNetworkTimeout(timer, 1000);
        final PreparedStatement ps = c.prepareStatement("SELECT a FROM t WHERE a > ?");
        ps.setInt(1, 0);
        final List<Integer> expected = LbKitTest.rows(ps.executeQuery());
        final ResultSet open = ps.executeQuery();
        assertTrue(open.next());
        kit.server.fault(kit.ro(2), KitServer.Fault.DIAL_TIMEOUT);
        fetchTimesOut(open);
        final int before = kit.server.dials(kit.ro(2));

        ps.setInt(1, 0);
        assertEquals("the setter dialed", before, kit.server.dials(kit.ro(2)));
        assertEquals(expected, LbKitTest.rows(ps.executeQuery()));

        assertEquals("dials of the silent node", before + 1, kit.server.dials(kit.ro(2)));
    }

    /** r6 m4 (b): a node one session listed unreachable is not dialed by the next one. */
    @Test(timeout = 60000)
    public void anotherSessionDoesNotDialAReadNodeListedUnreachable() throws Exception {
        kit.server.dialTimeoutMillis(1500);
        final Connection a = kit.open("readWeight=slave:1");
        final Connection b = kit.open("readWeight=slave:1");
        a.setNetworkTimeout(timer, 1000);
        b.setNetworkTimeout(timer, 1000);
        final Statement sa = a.createStatement();
        final Statement sb = b.createStatement();
        final List<Integer> expected = LbKitTest.rows(sa.executeQuery("SELECT a FROM t"));
        final ResultSet ra = sa.executeQuery("SELECT a FROM t");
        assertTrue(ra.next());
        final ResultSet rb = sb.executeQuery("SELECT a FROM t");
        assertTrue(rb.next());
        kit.server.fault(kit.ro(2), KitServer.Fault.DIAL_TIMEOUT);
        fetchTimesOut(ra);
        fetchTimesOut(rb);
        assertEquals(expected, LbKitTest.rows(sa.executeQuery("SELECT a FROM t")));
        final int afterA = kit.server.dials(kit.ro(2));

        assertEquals(expected, LbKitTest.rows(sb.executeQuery("SELECT a FROM t")));

        assertEquals("B dialed the listed node", afterA, kit.server.dials(kit.ro(2)));
    }

    /**
     * r6 m6: a setter checked again after its statement's read leg moved does not fail the leg
     * back; the execution does, under the connection's lock.
     */
    @Test(timeout = 60000)
    public void aSetterDoesNotFailTheReadLegBack() throws Exception {
        final Connection c =
                kit.open(
                        "readWeight=slave:1",
                        "readFailbackProbeIntervalMs",
                        Integer.valueOf(0),
                        "recoveryProbeIntervalMs",
                        Integer.valueOf(0));
        final PreparedStatement ps = c.prepareStatement("SELECT a FROM t WHERE a > ?");
        ps.setInt(1, 0);
        LbKitTest.rows(ps.executeQuery());
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        LbKitTest.rows(c.createStatement().executeQuery("SELECT a FROM t")); // moves the leg
        kit.brokerBack(kit.ro(2));
        final int logged = kit.log().size();

        ps.setInt(1, 1);
        for (String line : kit.log().subList(logged, kit.log().size())) {
            assertFalse("the setter failed back: " + line, line.contains("FAILBACK"));
        }

        LbKitTest.rows(ps.executeQuery());
        boolean failedBack = false;
        for (String line : kit.log().subList(logged, kit.log().size())) {
            failedBack |= line.contains("FAILBACK");
        }
        assertTrue("the execution fails the leg back", failedBack);
    }

    /**
     * r9 m23 (R2): a reopen that gets through to a node listed unreachable, once the node's probe
     * window is over, takes it off the list: another session's read goes there again.
     */
    @Test(timeout = 60000)
    public void aReopenThatGetsThroughTakesTheNodeOffTheList() throws Exception {
        kit.server.dialTimeoutMillis(300);
        final Statement[] st = new Statement[3];
        final ResultSet[] open = new ResultSet[3];
        for (int i = 0; i < 3; i++) {
            final Connection c =
                    kit.open("readWeight=slave:1", "recoveryProbeIntervalMs", Integer.valueOf(500));
            c.setNetworkTimeout(timer, 300);
            st[i] = c.createStatement();
            LbKitTest.rows(st[i].executeQuery("SELECT a FROM t"));
            open[i] = st[i].executeQuery("SELECT a FROM t");
            assertTrue(open[i].next());
        }
        kit.server.fault(kit.ro(2), KitServer.Fault.DIAL_TIMEOUT);
        for (ResultSet each : open) {
            fetchTimesOut(each);
        }
        LbKitTest.rows(st[0].executeQuery("SELECT x0 FROM t")); // the reopen fails: listed
        kit.server.fault(kit.ro(2), KitServer.Fault.UP); // before core's health check sees it
        Thread.sleep(600); // past the probe window
        LbKitTest.rows(st[1].executeQuery("SELECT x1 FROM t")); // the reopen gets through

        LbKitTest.rows(st[2].executeQuery("SELECT x2 FROM t"));

        assertEquals(0, answered(kit.ro(2), "EXECUTE SELECT x0"));
        assertEquals(1, answered(kit.ro(2), "EXECUTE SELECT x1"));
        assertEquals("the node is off the list", 1, answered(kit.ro(2), "EXECUTE SELECT x2"));
    }

    /** Successful requests on {@code endpoint} that start with {@code prefix}. */
    private int answered(final String endpoint, final String prefix) {
        int n = 0;
        for (KitServer.Request r : kit.server.requests()) {
            if (r.code == 0 && r.endpoint.equals(endpoint) && r.what.startsWith(prefix)) {
                n++;
            }
        }
        return n;
    }

    /**
     * r9 m5: a read node whose DB server is down answers a setter with a server error, -185 first
     * and then -224, while its broker stays up. Core never reaches that node: the setter succeeds
     * and drops the read leg, which reopens with the session's value on the next read.
     */
    @Test(timeout = 60000)
    public void aSetterDropsAReadLegWhoseDbServerIsDown() throws Exception {
        final LoadBalanceConnection c = kit.open("readWeight=slave:1");
        final Statement st = c.createStatement();
        final List<Integer> expected = LbKitTest.rows(st.executeQuery("SELECT a FROM t"));
        final String ro = c.getCurrentRoEndpoint().getId();
        final int[][] cases = {
            {-185, Connection.TRANSACTION_SERIALIZABLE},
            {-224, Connection.TRANSACTION_REPEATABLE_READ}
        };
        for (int[] each : cases) {
            kit.server.failRequestsOn(ro, "SET_ISOLATION", each[0]);

            c.setTransactionIsolation(each[1]);

            assertEquals(each[1], c.getTransactionIsolation());
            kit.server.failRequestsOn(ro, "SET_ISOLATION", 0);
            final int reads = kit.runs(ro, "SELECT a FROM t");
            final int levels = answered(ro, "SET_ISOLATION");
            assertEquals(expected, LbKitTest.rows(st.executeQuery("SELECT a FROM t")));
            assertEquals("reads on the read node", reads + 1, kit.runs(ro, "SELECT a FROM t"));
            assertEquals(
                    "the reopened leg took the level", levels + 1, answered(ro, "SET_ISOLATION"));
        }
        assertEquals(0, kit.runs(kit.rw(1), "SELECT a FROM t"));
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
    }

    /**
     * r9 m5: a session SET the read node answers as a broker down does (-224) drops the leg instead
     * of pinning reads to the master; the leg reopens with the SET once the node is back.
     */
    @Test(timeout = 60000)
    public void aSessionSetTheReadNodeCannotRunDoesNotPinReads() throws Exception {
        final LoadBalanceConnection c = kit.open("readWeight=slave:1");
        final Statement st = c.createStatement();
        LbKitTest.rows(st.executeQuery("SELECT a FROM t"));
        final String ro = c.getCurrentRoEndpoint().getId();
        kit.server.failRequestsOn(ro, "EXECUTE SET NAMES", -224);
        st.execute("SET NAMES utf8");
        kit.server.failRequestsOn(ro, "EXECUTE SET NAMES", 0);
        final int reads = kit.runs(ro, "SELECT a FROM t");

        for (int i = 0; i < 3; i++) {
            LbKitTest.rows(st.executeQuery("SELECT a FROM t"));
        }

        assertEquals("reads on the read node", reads + 3, kit.runs(ro, "SELECT a FROM t"));
        assertEquals("reads on the master", 0, kit.runs(kit.rw(1), "SELECT a FROM t"));
        assertEquals("the reopened leg ran the SET", 1, kit.runs(ro, "SET NAMES utf8"));
    }

    /**
     * r9 m5: a SET the read node's server rejects would be rejected again by a reopened leg, so
     * reads stay on the master, where it took effect.
     */
    @Test(timeout = 60000)
    public void aSessionSetTheReadNodeRejectsPinsReads() throws Exception {
        final LoadBalanceConnection c = kit.open("readWeight=slave:1");
        final Statement st = c.createStatement();
        LbKitTest.rows(st.executeQuery("SELECT a FROM t"));
        final String ro = c.getCurrentRoEndpoint().getId();
        kit.server.failRequestsOn(ro, "EXECUTE SET NAMES", -493);
        st.execute("SET NAMES utf8");
        kit.server.failRequestsOn(ro, "EXECUTE SET NAMES", 0);
        final int reads = kit.runs(kit.rw(1), "SELECT a FROM t");

        LbKitTest.rows(st.executeQuery("SELECT a FROM t"));

        assertEquals("reads on the master", reads + 1, kit.runs(kit.rw(1), "SELECT a FROM t"));
    }
}
