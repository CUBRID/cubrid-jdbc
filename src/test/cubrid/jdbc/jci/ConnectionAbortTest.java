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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * abort() closes the socket without the connection's lock: a thread waiting for a reply fails as
 * closed at once, the connection does not reconnect, and the rest of the close is the executor's.
 */
public final class ConnectionAbortTest {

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
    public void aThreadWaitingForAReplyFailsAsClosed() throws Exception {
        final SilentSocket u = new SilentSocket(socket);
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            Future<UInputBuffer> reply =
                    waiter.submit(
                            () -> {
                                synchronized (u) {
                                    u.outBuffer.newRequest(u.output, UFunctionCode.CHECK_CAS);
                                    return u.send_recv_msg();
                                }
                            });
            brokerSide.getInputStream().read(); // wait until the request has arrived

            u.abort();

            try {
                reply.get(5, TimeUnit.SECONDS);
                fail("the request must fail once its socket is closed");
            } catch (ExecutionException e) {
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                assertEquals(UErrorCode.ER_IS_CLOSED, ((UJciException) e.getCause()).getJciError());
            }
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void anAbortedConnectionDoesNotReconnect() throws Exception {
        UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.abort();
        assertTrue(u.isClosed());

        try {
            u.checkReconnect();
            fail("an aborted connection must not reconnect");
        } catch (UJciException e) {
            assertEquals(UErrorCode.ER_IS_CLOSED, e.getJciError());
        }
    }

    @Test
    public void abortMarksTheConnectionClosedAndLeavesTheCloseToTheExecutor() throws Exception {
        CUBRIDConnection connection =
                new CUBRIDConnection(new SilentSocket(socket), "jdbc:cubrid:abort", "dba");
        List<Runnable> cleanup = new ArrayList<Runnable>();

        connection.abort(cleanup::add);

        assertTrue(connection.isClosed());
        assertTrue(socket.isClosed());
        assertEquals(1, cleanup.size());
        cleanup.get(0).run();
        try {
            connection.createStatement();
            fail("a closed connection must refuse new statements");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        }
    }

    @Test
    public void aRefusingExecutorFailsAbortAfterTheSocketIsClosed() throws Exception {
        CUBRIDConnection connection =
                new CUBRIDConnection(new SilentSocket(socket), "jdbc:cubrid:abort", "dba");

        try {
            connection.abort(
                    command -> {
                        throw new RejectedExecutionException("full");
                    });
            fail("the executor's refusal must reach the caller");
        } catch (RejectedExecutionException e) {
            assertEquals("full", e.getMessage());
        }

        assertTrue(connection.isClosed());
        assertTrue(socket.isClosed());
    }

    @Test(timeout = 10000)
    public void aThreadCheckingTheCasFailsAsClosed() throws Exception {
        final UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
        u.client = socket;
        u.output = new DataOutputStream(socket.getOutputStream());
        u.input = new UTimedDataInputStream(socket.getInputStream(), "127.0.0.1", socket.getPort());
        u.outBuffer = new UOutputBuffer(u);
        u.casInfo = new byte[UConnection.CAS_INFO_SIZE];
        u.needReconnection = false;
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        try {
            Future<Void> check =
                    waiter.submit(
                            () -> {
                                u.checkReconnect();
                                return null;
                            });
            brokerSide.getInputStream().read(); // wait until the CHECK_CAS request has arrived

            u.abort();

            try {
                check.get(5, TimeUnit.SECONDS);
                fail("the check must fail once its socket is closed");
            } catch (ExecutionException e) {
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                assertEquals(UErrorCode.ER_IS_CLOSED, ((UJciException) e.getCause()).getJciError());
            }
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aReconnectAbortedDuringTheHandshakeFailsAsClosedBeforeTheLogin() throws Exception {
        final UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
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
                fromDriver.readFully(new byte[UConnection.driverInfo.length]); // the handshake

                u.abort();
                // The handshake is answered only after abort, and the login would get no answer.
                new DataOutputStream(reconnecting.getOutputStream()).writeInt(0);

                try {
                    reconnect.get(5, TimeUnit.SECONDS);
                    fail("an aborted reconnect must not go on to the login");
                } catch (ExecutionException e) {
                    assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                    assertEquals(
                            UErrorCode.ER_IS_CLOSED, ((UJciException) e.getCause()).getJciError());
                }
            }
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aReconnectAbortedDuringTheLoginFailsAsClosed() throws Exception {
        final UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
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
                fromDriver.readFully(new byte[UConnection.driverInfo.length]); // the handshake
                new DataOutputStream(reconnecting.getOutputStream()).writeInt(0);
                fromDriver.read(); // wait until the login request has arrived

                u.abort();

                try {
                    reconnect.get(5, TimeUnit.SECONDS);
                    fail("the login must fail once its socket is closed");
                } catch (ExecutionException e) {
                    assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                    assertEquals(
                            UErrorCode.ER_IS_CLOSED, ((UJciException) e.getCause()).getJciError());
                }
            }
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aFailedHandshakeAfterAbortFailsAsClosed() throws Exception {
        final UClientSideConnection u =
                new UClientSideConnection(
                        "127.0.0.1", broker.getLocalPort(), "demodb", "dba", "", null);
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
                fromDriver.readFully(new byte[UConnection.driverInfo.length]); // the handshake

                u.abort();
                // The broker then fails the handshake: it closes without answering.
            }

            try {
                reconnect.get(5, TimeUnit.SECONDS);
                fail("an aborted reconnect must fail as closed however the broker fails");
            } catch (ExecutionException e) {
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                assertEquals(UErrorCode.ER_IS_CLOSED, ((UJciException) e.getCause()).getJciError());
            }
        } finally {
            waiter.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void aReconnectAbortedWhileAHostFailsDoesNotTryTheNextHost() throws Exception {
        ServerSocket nextBroker = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        String host = "127.0.0.1:" + broker.getLocalPort();
        String nextHost = "127.0.0.1:" + nextBroker.getLocalPort();
        final UClientSideConnection u =
                new UClientSideConnection(
                        new ArrayList<>(Arrays.asList(host, nextHost)), "demodb", "dba", "", null);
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
                fromDriver.readFully(new byte[UConnection.driverInfo.length]); // the handshake

                u.abort();
                // The host then fails: it closes without answering the handshake.
            }

            try {
                reconnect.get(5, TimeUnit.SECONDS);
                fail("an aborted reconnect must not go on to the next host");
            } catch (ExecutionException e) {
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof UJciException);
                assertEquals(UErrorCode.ER_IS_CLOSED, ((UJciException) e.getCause()).getJciError());
            }
            nextBroker.setSoTimeout(100);
            try {
                nextBroker.accept().close();
                fail("the next host must not be tried");
            } catch (SocketTimeoutException expected) {
            }
        } finally {
            waiter.shutdownNow();
            nextBroker.close();
            UUnreachableHostList.getInstance().remove(host);
            UUnreachableHostList.getInstance().remove(nextHost);
        }
    }

    /** A connection whose broker takes every request and answers none. */
    private static final class SilentSocket extends UConnection {

        private SilentSocket(final Socket socket) throws IOException {
            errorHandler = new UError(this);
            casInfo = new byte[CAS_INFO_SIZE];
            client = socket;
            output = new DataOutputStream(socket.getOutputStream());
            input =
                    new UTimedDataInputStream(
                            socket.getInputStream(), "127.0.0.1", socket.getPort());
            outBuffer = new UOutputBuffer(this);
        }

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
