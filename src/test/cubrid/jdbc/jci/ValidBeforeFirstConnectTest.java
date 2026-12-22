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

package cubrid.jdbc.jci;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Test;

/**
 * A connection that has never connected answers isValid() by a PING to the broker its first request
 * would reach.
 */
public final class ValidBeforeFirstConnectTest {

    private final List<AutoCloseable> opened = new ArrayList<>();

    @After
    public void closeBrokers() throws Exception {
        for (AutoCloseable c : opened) {
            c.close();
        }
    }

    @Test(timeout = 10000)
    public void aBrokerAnsweringThePingMakesTheConnectionValid() throws Exception {
        Broker broker = answering(0);
        UClientSideConnection u = connectionTo(broker.host());

        assertTrue(u.isValid(5000));
        assertEquals(Arrays.asList("PING"), broker.requests);
    }

    @Test(timeout = 10000)
    public void aHostWrittenWithColonsIsPingedAsTheFirstRequestReachesIt() throws Exception {
        Broker broker = answering(0);
        UClientSideConnection u =
                new UClientSideConnection(
                        "::ffff:127.0.0.1", broker.port(), "demodb", "dba", "", null);

        assertTrue(u.isValid(5000));
        assertEquals(Arrays.asList("PING"), broker.requests);
    }

    @Test(timeout = 10000)
    public void aBrokerRefusingThePingMakesTheConnectionInvalid() throws Exception {
        Broker broker = answering(-1018);
        UClientSideConnection u = connectionTo(broker.host());

        assertFalse(u.isValid(5000));
    }

    @Test(timeout = 10000)
    public void noBrokerMakesTheConnectionInvalid() throws Exception {
        UClientSideConnection u = connectionTo(closedHost());

        assertFalse(u.isValid(5000));
    }

    @Test(timeout = 10000)
    public void aSilentBrokerMakesTheConnectionInvalidWithinTheTimeout() throws Exception {
        UClientSideConnection u = connectionTo(silentHost());

        long begin = System.currentTimeMillis();
        assertFalse(u.isValid(1000));
        assertTrue(System.currentTimeMillis() - begin < 3000);
    }

    @Test(timeout = 10000)
    public void aSilentFirstHostLeavesTimeForTheNextHost() throws Exception {
        Broker next = answering(0);
        UClientSideConnection u = connectionTo(silentHost(), next.host());

        long begin = System.currentTimeMillis();
        assertTrue(u.isValid(2000));
        assertTrue(System.currentTimeMillis() - begin < 2000);
    }

    @Test(timeout = 10000)
    public void aRefusingFirstHostMakesTheConnectionInvalidWithoutTryingTheNextHost()
            throws Exception {
        Broker first = answering(-1018);
        Broker next = answering(0);
        UClientSideConnection u = connectionTo(first.host(), next.host());

        assertFalse(u.isValid(5000));
        assertTrue(next.requests.isEmpty());
    }

    @Test(timeout = 10000)
    public void aHostWithNoBrokerIsPassedOverAndNotRecordedAsUnreachable() throws Exception {
        String first = closedHost();
        Broker next = answering(0);
        UClientSideConnection u = connectionTo(first, next.host());

        assertTrue(u.isValid(5000));
        assertFalse(UUnreachableHostList.getInstance().contains(first));
    }

    @Test(timeout = 10000)
    public void aHostRecordedAsUnreachableIsTriedLast() throws Exception {
        Broker first = answering(-1018);
        Broker next = answering(0);
        UUnreachableHostList unreachable = UUnreachableHostList.getInstance();
        unreachable.add(first.host());
        try {
            UClientSideConnection u = connectionTo(first.host(), next.host());

            assertTrue(u.isValid(5000));
            assertTrue(first.requests.isEmpty());
            assertTrue(unreachable.contains(first.host()));
        } finally {
            unreachable.remove(first.host());
        }
    }

    @Test(timeout = 10000)
    public void silentHostsTogetherKeepToTheTimeout() throws Exception {
        UClientSideConnection u = connectionTo(silentHost(), silentHost(), silentHost());

        long begin = System.currentTimeMillis();
        assertFalse(u.isValid(900));
        assertTrue(System.currentTimeMillis() - begin < 2000);
    }

    @Test(timeout = 10000)
    public void aConnectedConnectionAsksForItsCasStatusInsteadOfAPing() throws Exception {
        Broker broker = answering(1);
        UClientSideConnection u = connectionTo(broker.host());
        u.brokerInfo = new byte[UConnection.BROKER_INFO_SIZE];

        assertTrue(u.isValid(5000));
        assertEquals(Arrays.asList("ST"), broker.requests);
    }

    private UClientSideConnection connectionTo(String... hosts) throws Exception {
        if (hosts.length == 1) {
            String[] hostPort = hosts[0].split(":");
            return new UClientSideConnection(
                    hostPort[0], Integer.parseInt(hostPort[1]), "demodb", "dba", "", null);
        }
        return new UClientSideConnection(
                new ArrayList<>(Arrays.asList(hosts)), "demodb", "dba", "", null);
    }

    /** A port where nothing listens. */
    private String closedHost() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return "127.0.0.1:" + s.getLocalPort();
        }
    }

    /** A broker whose listen queue takes the connection and that never reads or answers. */
    private String silentHost() throws IOException {
        ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        opened.add(s);
        return "127.0.0.1:" + s.getLocalPort();
    }

    private Broker answering(int reply) throws IOException {
        Broker broker = new Broker(reply);
        opened.add(broker);
        return broker;
    }

    /** Answers each request with one int and records the request's command. */
    private static final class Broker implements AutoCloseable {
        final List<String> requests = new CopyOnWriteArrayList<>();
        private final ServerSocket socket;

        Broker(final int reply) throws IOException {
            socket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
            Thread t =
                    new Thread(
                            () -> {
                                while (true) {
                                    try (Socket s = socket.accept()) {
                                        byte[] header = new byte[10];
                                        new DataInputStream(s.getInputStream()).readFully(header);
                                        String command = new String(header, 0, 4, "US-ASCII");
                                        requests.add(command.startsWith("ST") ? "ST" : command);
                                        new DataOutputStream(s.getOutputStream()).writeInt(reply);
                                    } catch (IOException e) {
                                        return;
                                    }
                                }
                            });
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        String host() {
            return "127.0.0.1:" + port();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
