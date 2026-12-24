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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDException;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.junit.Test;

/**
 * An exception the driver does not expect from a LOB request, a LOB value or a commit is reported
 * as an unknown error, so its cause is the only thing that says what happened.
 */
public final class UnexpectedExceptionCauseTest {

    @Test
    public void anExceptionWhileCreatingALobIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        IllegalStateException unexpected = new IllegalStateException();
        socket.failNextReply(unexpected);

        try {
            conn.createBfile();
            fail("reading the reply failed");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getErrorCode());
            assertSame(unexpected, expected.getCause());
        }
    }

    @Test
    public void anExceptionWhileWritingALobIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        IllegalStateException unexpected = new IllegalStateException();
        socket.failNextReply(unexpected);

        try {
            conn.lobWrite(new byte[0], 0, new byte[1], 0, 1);
            fail("reading the reply failed");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getErrorCode());
            assertSame(unexpected, expected.getCause());
        }
    }

    @Test
    public void anExceptionWhileReadingALobIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        IllegalStateException unexpected = new IllegalStateException();
        socket.failNextReply(unexpected);

        try {
            conn.lobRead(new byte[0], 0, new byte[1], 0, 1);
            fail("reading the reply failed");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getErrorCode());
            assertSame(unexpected, expected.getCause());
        }
    }

    @Test
    public void anExceptionWhileStreamingALobParameterIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedInsertWithOneParameter());
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        IllegalStateException unexpected = new IllegalStateException();
        socket.failNextReply(unexpected);

        try {
            /* over VALUE_MAX: a smaller value is bound by its content, with no stream to fail */
            insert.setBlob(1, new ByteArrayInputStream(new byte[UInternalLobValue.VALUE_MAX + 1]));
            fail("reading the reply failed");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getErrorCode());
            assertSame(unexpected, expected.getCause());
        }
    }

    @Test
    public void anExceptionWhileCommittingIsTheCause() throws Exception {
        UClientSideConnection client =
                new UClientSideConnection("127.0.0.1", 1, "demodb", "dba", "", null);
        CUBRIDConnection conn = new CUBRIDConnection(client, "jdbc:cubrid:commit", "dba");
        conn.setAutoCommit(false);
        IllegalStateException unexpected = new IllegalStateException();
        connectInATransaction(
                client,
                new InputStream() {
                    @Override
                    public int read() {
                        throw unexpected;
                    }
                });

        try {
            conn.commit();
            fail("reading the reply failed");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getErrorCode());
            assertSame(unexpected, expected.getCause());
        }
    }

    /** The value says it has 16 bytes, and the reply ends before them. */
    @Test
    public void anExceptionWhileReadingAnExternalBlobValueIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(new byte[0]);
        UInputBuffer reply = new UInputBuffer(socket.input, socket);

        try {
            reply.readBfile(16, conn);
            fail("the value is cut off");
        } catch (UJciException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getJciError());
            assertTrue(expected.getCause() instanceof UJciException);
            UJciException cutOff = (UJciException) expected.getCause();
            assertEquals(UErrorCode.ER_ILLEGAL_DATA_SIZE, cutOff.getJciError());
        }
    }

    @Test
    public void anExceptionWhileReadingAnExternalClobValueIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(new byte[0]);
        UInputBuffer reply = new UInputBuffer(socket.input, socket);

        try {
            reply.readCfile(16, conn);
            fail("the value is cut off");
        } catch (UJciException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getJciError());
            assertTrue(expected.getCause() instanceof UJciException);
            UJciException cutOff = (UJciException) expected.getCause();
            assertEquals(UErrorCode.ER_ILLEGAL_DATA_SIZE, cutOff.getJciError());
        }
    }

    @Test
    public void anExceptionWhileReadingAnInternalBlobValueIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        byte[] value = internalLobReferenceOfLength(-1);
        socket.replyNext(value);
        UInputBuffer reply = new UInputBuffer(socket.input, socket);

        try {
            reply.readInternalBlob(value.length, conn, 0);
            fail("a value cannot have a negative length");
        } catch (UJciException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getJciError());
            assertTrue(expected.getCause() instanceof CUBRIDException);
            CUBRIDException refused = (CUBRIDException) expected.getCause();
            assertEquals(CUBRIDJDBCErrorCode.invalid_value, refused.getErrorCode());
        }
    }

    @Test
    public void anExceptionWhileReadingAnInternalClobValueIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        byte[] value = internalLobReferenceOfLength(-1);
        socket.replyNext(value);
        UInputBuffer reply = new UInputBuffer(socket.input, socket);

        try {
            reply.readInternalClob(value.length, conn, 0);
            fail("a value cannot have a negative length");
        } catch (UJciException expected) {
            assertEquals(UErrorCode.ER_UNKNOWN, expected.getJciError());
            assertTrue(expected.getCause() instanceof CUBRIDException);
            CUBRIDException refused = (CUBRIDException) expected.getCause();
            assertEquals(CUBRIDJDBCErrorCode.invalid_value, refused.getErrorCode());
        }
    }

    /** Connected without a broker: the replies come from this stream. */
    private static void connectInATransaction(UClientSideConnection client, InputStream replies)
            throws IOException {
        client.client = new Socket();
        client.needReconnection = false;
        client.casInfo = new byte[] {UConnection.CAS_INFO_STATUS_ACTIVE, 0, 0, 0};
        client.output = new DataOutputStream(new ByteArrayOutputStream());
        client.outBuffer = new UOutputBuffer(client);
        client.input = new UTimedDataInputStream(replies, "cas", 0);
    }

    private static byte[] internalLobReferenceOfLength(long length) {
        return ByteBuffer.allocate(1 + 8)
                .put(UConnection.INTERNAL_LOB_WIRE_REF)
                .putLong(length)
                .array();
    }

    /** The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
    private static byte[] preparedInsertWithOneParameter() {
        return ByteBuffer.allocate(14)
                .putInt(-1)
                .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                .putInt(1)
                .put((byte) 0)
                .putInt(0)
                .array();
    }
}
