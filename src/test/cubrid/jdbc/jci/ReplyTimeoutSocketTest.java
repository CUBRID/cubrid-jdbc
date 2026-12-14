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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDException;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Replies that time out, against a broker that is a {@link ServerSocket} of the test. Each wait's
 * deadline has passed by the time its socket read times out, so the driver does not ask the broker
 * about the CAS.
 */
public final class ReplyTimeoutSocketTest {

    private static final int DEADLINE_MILLIS = 200;

    private static final int SOCKET_TIMEOUT_MILLIS = 300;

    /** The header of a reply whose 4-byte body never comes. */
    private static final byte[] HEADER_ONLY =
            ByteBuffer.allocate(8).putInt(4).put(new byte[4]).array();

    private ServerSocket broker;
    private Socket socket;
    private Socket brokerSide;

    @Before
    public void connect() throws IOException {
        broker = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        socket = new Socket(InetAddress.getLoopbackAddress(), broker.getLocalPort());
        brokerSide = broker.accept();
    }

    @After
    public void disconnect() throws IOException {
        socket.close();
        brokerSide.close();
        broker.close();
    }

    @Test(timeout = 10000)
    public void aRollbackWhoseReplyTimesOutEndsWithoutErrorAndClosesTheConnection()
            throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.client = socket;
        u.output = new DataOutputStream(socket.getOutputStream());
        u.input =
                new UTimedDataInputStream(
                        socket.getInputStream(), "127.0.0.1", socket.getPort(), DEADLINE_MILLIS);
        socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
        u.outBuffer = new UOutputBuffer(u);
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.casInfo[UConnection.CAS_INFO_STATUS] = UConnection.CAS_INFO_STATUS_ACTIVE;
        u.needReconnection = false;
        brokerSide.getOutputStream().write(HEADER_ONLY);

        u.endTransaction(false);

        assertEquals(UErrorCode.ER_NO_ERROR, u.getRecentError().getErrorCode());
        assertTrue(u.isClosed());
    }

    @Test(timeout = 10000)
    public void aCasCheckThatTimesOutReconnectsInsteadOfClosing() throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.client = socket;
        u.output = new DataOutputStream(socket.getOutputStream());
        u.input =
                new UTimedDataInputStream(
                        socket.getInputStream(), "127.0.0.1", socket.getPort(), DEADLINE_MILLIS);
        socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
        u.outBuffer = new UOutputBuffer(u);
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.casInfo[UConnection.CAS_INFO_STATUS] = UConnection.CAS_INFO_STATUS_INACTIVE;
        u.needReconnection = false;
        brokerSide.getOutputStream().write(HEADER_ONLY);
        broker.close();

        u.setBeginTime();
        UJciException e = assertThrows(UJciException.class, () -> u.checkReconnect());
        assertEquals(UErrorCode.ER_CONNECTION, e.getJciError());
        assertFalse(u.isClosed());
    }

    @Test(timeout = 10000)
    public void aCasCheckThatTimesOutUnderANetworkTimeoutClosesTheConnection() throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.client = socket;
        u.output = new DataOutputStream(socket.getOutputStream());
        u.input =
                new UTimedDataInputStream(
                        socket.getInputStream(), "127.0.0.1", socket.getPort(), DEADLINE_MILLIS);
        u.setNetworkTimeout(DEADLINE_MILLIS);
        socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS); // setNetworkTimeout set it to the deadline
        u.outBuffer = new UOutputBuffer(u);
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.casInfo[UConnection.CAS_INFO_STATUS] = UConnection.CAS_INFO_STATUS_INACTIVE;
        u.needReconnection = false;
        // A reconnect, which must not happen, would find no broker.
        broker.close();

        u.setBeginTime();
        UJciException e = assertThrows(UJciException.class, () -> u.checkReconnect());
        assertEquals(UErrorCode.ER_NETWORK_TIMEOUT, e.getJciError());
        assertTrue(u.isClosed());
    }

    @Test(timeout = 10000)
    public void aReconnectWhoseLoginReplyTimesOutClosesTheNewSocketAndKeepsTheConnection()
            throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.connectionProperties.setProperties("connectTimeout=1");
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.casInfo[UConnection.CAS_INFO_STATUS] = UConnection.CAS_INFO_STATUS_ACTIVE;
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            Future<Void> reconnect =
                    waiter.submit(
                            () -> {
                                u.setBeginTime();
                                u.checkReconnect();
                                return null;
                            });
            try (Socket reconnecting = broker.accept()) {
                DataInputStream fromDriver = new DataInputStream(reconnecting.getInputStream());
                fromDriver.readFully(new byte[UConnection.driverInfo.length]);
                new DataOutputStream(reconnecting.getOutputStream()).writeInt(0);

                ExecutionException e =
                        assertThrows(
                                ExecutionException.class, () -> reconnect.get(5, TimeUnit.SECONDS));
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                UJciException timeout = (UJciException) e.getCause();
                assertEquals(UErrorCode.ER_TIMEOUT, timeout.getJciError());
                assertTrue(
                        String.valueOf(timeout.getCause()),
                        timeout.getCause() instanceof SocketTimeoutException);
                reconnecting.setSoTimeout(2000);
                try {
                    while (fromDriver.read() != -1) {}
                } catch (SocketException reset) {
                    // a close with SO_LINGER 0 resets the connection
                } catch (SocketTimeoutException leftOpen) {
                    fail("the driver left the new socket open");
                }
            }
            assertFalse(u.isClosed());

            Future<Void> next =
                    waiter.submit(
                            () -> {
                                u.setBeginTime();
                                u.checkReconnect();
                                return null;
                            });
            broker.setSoTimeout(5000);
            broker.accept().close(); // the next request connects again
            ExecutionException e =
                    assertThrows(ExecutionException.class, () -> next.get(5, TimeUnit.SECONDS));
            assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
            assertEquals(UErrorCode.ER_CONNECTION, ((UJciException) e.getCause()).getJciError());
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aReconnectWhoseDeadlineRunsOutAfterTheBrokerAnswersClosesTheNewSocket()
            throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.connectionProperties.setProperties("connectTimeout=1");
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.casInfo[UConnection.CAS_INFO_STATUS] = UConnection.CAS_INFO_STATUS_ACTIVE;
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            Future<Void> reconnect =
                    waiter.submit(
                            () -> {
                                u.setBeginTime();
                                // 400 ms are left of the 1000 ms deadline when the connect starts
                                Thread.sleep(600);
                                u.checkReconnect();
                                return null;
                            });
            try (Socket reconnecting = broker.accept()) {
                DataInputStream fromDriver = new DataInputStream(reconnecting.getInputStream());
                fromDriver.readFully(new byte[UConnection.driverInfo.length]);
                // The answer comes 200 ms after the deadline and 400 ms before the first socket
                // read timeout, so the broker connect succeeds and the login is not started.
                Thread.sleep(600);
                new DataOutputStream(reconnecting.getOutputStream()).writeInt(0);

                ExecutionException e =
                        assertThrows(
                                ExecutionException.class, () -> reconnect.get(5, TimeUnit.SECONDS));
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                UJciException timeout = (UJciException) e.getCause();
                assertEquals(UErrorCode.ER_TIMEOUT, timeout.getJciError());
                assertNull(timeout.getCause());
                reconnecting.setSoTimeout(2000);
                try {
                    while (fromDriver.read() != -1) {}
                } catch (SocketException reset) {
                    // a close with SO_LINGER 0 resets the connection
                } catch (SocketTimeoutException leftOpen) {
                    fail("the driver left the new socket open");
                }
            }
            assertFalse(u.isClosed());
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aConnectWhoseLoginReplyTimesOutStillFailsWithRequestTimeout() throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.connectionProperties.setProperties("connectTimeout=1");
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            Future<Void> connect =
                    waiter.submit(
                            () -> {
                                u.tryConnect();
                                return null;
                            });
            try (Socket connecting = broker.accept()) {
                DataInputStream fromDriver = new DataInputStream(connecting.getInputStream());
                fromDriver.readFully(new byte[UConnection.driverInfo.length]);
                new DataOutputStream(connecting.getOutputStream()).writeInt(0);

                ExecutionException e =
                        assertThrows(
                                ExecutionException.class, () -> connect.get(5, TimeUnit.SECONDS));
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof CUBRIDException);
                assertEquals(
                        CUBRIDJDBCErrorCode.request_timeout,
                        ((CUBRIDException) e.getCause()).getErrorCode());
            }
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aConnectWhoseFirstCommitReplyTimesOutFails() throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.client = socket;
        u.output = new DataOutputStream(socket.getOutputStream());
        u.input =
                new UTimedDataInputStream(
                        socket.getInputStream(), "127.0.0.1", socket.getPort(), DEADLINE_MILLIS);
        socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
        u.outBuffer = new UOutputBuffer(u);
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.casInfo[UConnection.CAS_INFO_STATUS] = UConnection.CAS_INFO_STATUS_ACTIVE;
        u.needReconnection = false;
        brokerSide.getOutputStream().write(HEADER_ONLY);

        CUBRIDException e = assertThrows(CUBRIDException.class, () -> u.tryConnect());
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof SocketTimeoutException);
        assertTrue(u.isClosed());
    }
}
