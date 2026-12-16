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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UFunctionCode;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.Test;

/**
 * A reply that does not come in time fails its request with -21024 and closes the connection, and
 * the request is not sent again.
 */
public final class ReplyTimeoutTest {

    /** The driver keeps its own read deadline and reports it with a SocketTimeoutException. */
    @Test
    public void aReplyThatStallsPastTheDeadlineTimesOutAndClosesTheConnection() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement opened = conn.createStatement();
        socket.stallNextReplyBody();

        SQLException e = assertThrows(SQLException.class, () -> conn.prepareStatement("SELECT 1"));
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(e.getMessage().startsWith("Request timed out"));
        assertNull(e.getSQLState());
        assertTrue(e.getCause() instanceof SocketTimeoutException);
        assertEquals("Request timed out", e.getCause().getMessage());
        assertTrue(conn.isClosed());
        assertTrue(opened.isClosed());
        e = assertThrows(SQLException.class, () -> conn.createStatement());
        assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
    }

    /**
     * The first statement of a transaction is prepared again on a new connection when the old one
     * breaks, but not when its reply timed out: the CAS may have run the request already.
     */
    @Test
    public void aTimedOutRequestIsNotSentAgain() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.reportOutOfTransaction(0);
        socket.stallNextReplyBodyThenReply(preparedUpdate());

        SQLException e =
                assertThrows(SQLException.class, () -> conn.prepareStatement("UPDATE t SET a = 1"));
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        byte[] sent = socket.sent();
        assertEquals(UFunctionCode.PREPARE.getCode(), sent[8]);
        assertEquals("one request", sent.length, 8 + ByteBuffer.wrap(sent).getInt(0));
    }

    @Test
    public void aBrokerThatDoesNotAnswerAboutTheCasTimesOutAndClosesTheConnection()
            throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.loseBroker();

        SQLException e = assertThrows(SQLException.class, () -> conn.prepareStatement("SELECT 1"));
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(e.getMessage().startsWith("Request timed out"));
        assertNull(e.getCause());
        assertTrue(conn.isClosed());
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
