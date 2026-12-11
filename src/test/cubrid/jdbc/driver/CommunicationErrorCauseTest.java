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

package cubrid.jdbc.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.junit.Test;

/**
 * The exception the driver caught while talking to the CAS is the cause of the communication error
 * the application gets. An error with no exception behind it leaves the cause to the application.
 */
public final class CommunicationErrorCauseTest {

    private static final int ER_SYNTAX = -493;

    @Test
    public void aResetConnectionIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        SocketException reset = new SocketException("Connection reset");
        socket.failNextReply(reset);

        try {
            conn.prepareStatement("SELECT 1");
            fail("the CAS reset the connection");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_COMMUNICATION, expected.getErrorCode());
            assertTrue(expected.getMessage().startsWith("Cannot communicate with the broker"));
            assertNull(expected.getSQLState());
            assertSame(reset, expected.getCause());
        }
    }

    /** The driver keeps its own read deadline and reports it with a SocketTimeoutException. */
    @Test
    public void aReplyThatStallsPastTheDeadlineHasATimeoutAsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.stallNextReplyBody();

        try {
            conn.prepareStatement("SELECT 1");
            fail("the reply stalled past the deadline");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_COMMUNICATION, expected.getErrorCode());
            assertTrue(expected.getMessage().startsWith("Cannot communicate with the broker"));
            assertNull(expected.getSQLState());
            assertTrue(expected.getCause() instanceof SocketTimeoutException);
            assertEquals("Request timed out", expected.getCause().getMessage());
        }
    }

    /**
     * The first statement of a transaction runs again on a new connection when the old one breaks.
     * When reconnecting fails too, that failure is the cause.
     */
    @Test
    public void aReconnectThatFailsBeforeRunningAgainIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        conn.setAutoCommit(false);
        socket.reportOutOfTransaction(0);
        socket.replyNext(preparedUpdate());
        PreparedStatement update = conn.prepareStatement("UPDATE t SET a = 1");
        SocketException reconnectFailure = new SocketException("Connection reset");
        socket.failNextReply(new SocketException("Connection reset"));
        socket.failReconnect(reconnectFailure);

        try {
            update.executeUpdate();
            fail("the connection broke and so did the reconnect");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_COMMUNICATION, expected.getErrorCode());
            assertSame(reconnectFailure, expected.getCause());
        }
    }

    @Test
    public void aServerErrorLeavesTheCauseToTheApplication() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.refuseNextRequest(ER_SYNTAX, "Syntax error: unexpected 'SELEC'");

        try {
            conn.prepareStatement("SELEC 1");
            fail("the CAS refused the statement");
        } catch (SQLException expected) {
            assertEquals(ER_SYNTAX, expected.getErrorCode());
            assertNull(expected.getCause());
            IOException appCause = new IOException("set by the application");
            expected.initCause(appCause);
            assertSame(appCause, expected.getCause());
        }
    }

    /** The PREPARE reply for an UPDATE with no parameters: no result cache, no columns. */
    private static byte[] preparedUpdate() {
        return ByteBuffer.allocate(14)
                .putInt(-1)
                .put(CUBRIDCommandType.CUBRID_STMT_UPDATE)
                .putInt(0)
                .put((byte) 0)
                .putInt(0)
                .array();
    }
}
