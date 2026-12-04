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

package cubrid.jdbc.lb.failover;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UUnreachableHostList;
import cubrid.jdbc.lb.config.Endpoint;
import java.net.SocketException;
import java.sql.SQLException;
import org.junit.Test;

public class UnreachableEndpointsTest {

    @Test
    public void shouldMarkUnreachableMatchesCoreAltHostsErrnos() {
        assertTrue(
                UnreachableEndpoints.shouldMarkUnreachable(
                        new SQLException("comm", null, UErrorCode.ER_COMMUNICATION)));
        assertTrue(
                UnreachableEndpoints.shouldMarkUnreachable(
                        new SQLException("conn", null, UErrorCode.ER_CONNECTION)));
        assertTrue(
                UnreachableEndpoints.shouldMarkUnreachable(
                        new SQLException("timeout", null, UErrorCode.ER_TIMEOUT)));
        assertTrue(
                UnreachableEndpoints.shouldMarkUnreachable(
                        new SQLException("free", null, UErrorCode.CAS_ER_FREE_SERVER)));
        assertFalse(
                UnreachableEndpoints.shouldMarkUnreachable(new SQLException("syntax", null, -493)));
    }

    @Test
    public void markUnreachableRegistersEndpointInSharedList() {
        UnreachableEndpoints filter = new UnreachableEndpoints("testdb");
        Endpoint bad = new Endpoint("bad-rw", 33000);

        filter.markUnreachable(bad, new SQLException("comm", null, UErrorCode.ER_COMMUNICATION));
        assertTrue(filter.isUnreachable(bad));

        filter.markReachable(bad);
        assertFalse(filter.isUnreachable(bad));
    }

    @Test
    public void markUnreachableIgnoresNonConnectionFailures() {
        UnreachableEndpoints filter = new UnreachableEndpoints("testdb");
        Endpoint bad = new Endpoint("bad-rw", 33000);

        filter.markUnreachable(bad, new SQLException("syntax", null, -493));
        assertFalse(filter.isUnreachable(bad));
    }

    /**
     * Handshake rejections mean "the broker is alive but its CAS cannot attach to a DB server that
     * is valid for this access mode" — an HA promotion moved the standby it was using, or the
     * standby is lagging past {@code ha_delay_limit}. They must count as unreachable, otherwise the
     * failover gate never fires and every statement on that leg keeps failing against the same
     * endpoint.
     */
    @Test
    public void handshakeRejectionsCountAsUnreachable() {
        int[] codes = {
            -743, // ER_NET_SERVER_HAND_SHAKE (umbrella)
            -1139, // ER_NET_HS_INCOMPAT_RW_MODE  (RO/SO reached a now-active server)
            -1140, // ER_NET_HS_HA_REPL_DELAY     (standby/replica lagging)
            -1141, // ER_NET_HS_HA_REPLICA_ONLY
            -1142, // ER_NET_HS_REMOTE_DISABLED
        };
        for (int i = 0; i < codes.length; i++) {
            assertTrue(
                    "errno " + codes[i] + " must mark the endpoint unreachable",
                    UnreachableEndpoints.shouldMarkUnreachable(
                            new SQLException("handshake", null, codes[i])));
        }

        UnreachableEndpoints filter = new UnreachableEndpoints("testdb");
        Endpoint replica = new Endpoint("replica-so", 36000);
        filter.markUnreachable(replica, new SQLException("delayed", null, -743));
        assertTrue(filter.isUnreachable(replica));
        filter.markReachable(replica);
    }

    /**
     * r7 m9: a broker that refused one database at the handshake answered, and may serve the other
     * databases on it. The refusal is kept for that database: core's JVM-wide list, which core's
     * altHosts reconnect skips by host:port, and the sessions of another database do not see it. A
     * broker that cannot be reached goes on core's list, as core puts it there.
     */
    @Test
    public void aHandshakeRejectionIsKeptForItsDatabaseOnly() {
        final UnreachableEndpoints db1 = new UnreachableEndpoints("db1");
        final UnreachableEndpoints db2 = new UnreachableEndpoints("db2");
        final Endpoint replica = new Endpoint("m9-replica", 36000);
        try {
            assertFalse(db1.markUnreachable(replica, new SQLException("delayed", null, -1140)));

            assertTrue(db1.isUnreachable(replica));
            assertFalse(db2.isUnreachable(replica));
            assertFalse(UUnreachableHostList.getInstance().contains(replica.getId()));
            assertTrue(UnreachableEndpoints.isEndpointIdUnreachable(replica.getId()));

            db1.markReachable(replica);
            assertFalse(db1.isUnreachable(replica));
            assertFalse(UnreachableEndpoints.isEndpointIdUnreachable(replica.getId()));

            assertTrue(
                    db1.markUnreachable(
                            replica, new SQLException("refused", null, UErrorCode.ER_CONNECTION)));
            assertTrue(UUnreachableHostList.getInstance().contains(replica.getId()));
            assertTrue(db2.isUnreachable(replica));
        } finally {
            db1.markReachable(replica);
        }
    }

    /**
     * Server capacity pressure is NOT a handshake rejection: marking it would push every session
     * off that node JVM-wide (writes off the master included) for a condition that usually clears
     * in seconds.
     */
    @Test
    public void clientsExceededIsNotUnreachable() {
        assertFalse(
                "max_clients pressure must stay a plain SQL error",
                UnreachableEndpoints.shouldMarkUnreachable(
                        new SQLException("clients exceeded", null, -669)));
    }

    @Test
    public void ioExceptionCauseMarksUnreachable() {
        assertTrue(
                UnreachableEndpoints.shouldMarkUnreachable(
                        new SQLException("wrap", new SocketException("reset"))));
    }
}
