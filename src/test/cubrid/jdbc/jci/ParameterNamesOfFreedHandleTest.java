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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * With STATEMENT_POOLING=OFF the CAS frees a CALL's handle when its transaction ends, and may give
 * the number to another statement. Asking the names of the arguments after that must not use the
 * old number (APIS-1179).
 */
public class ParameterNamesOfFreedHandleTest {

    private static final int OLD_HANDLE = 1;
    private static final int NEW_HANDLE = 2;

    private final StreamSocket conn;
    private final UStatement stmt;

    public ParameterNamesOfFreedHandleTest() throws Exception {
        conn = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        conn.replyNext(OLD_HANDLE, preparedCall());
        stmt = conn.prepare("CALL p(?, ?)", UConnection.PREPARE_CALL);
    }

    @Test
    public void aLiveHandleIsAskedDirectly() throws Exception {
        conn.replyNext(2, names("a", "b"));

        assertArrayEquals(new String[] {"a", "b"}, stmt.getParameterNames());
        assertEquals(Arrays.asList("PREPARE", "PARAMETER_INFO 1"), requests());
    }

    @Test
    public void aFreedHandleIsNotAsked() throws Exception {
        endTransaction();
        conn.report(0);
        conn.replyNext(NEW_HANDLE, preparedCall());
        conn.thenReply(2, names("a", "b"));
        conn.thenReply(new byte[0]);
        conn.reportOutOfTransaction(0);

        assertArrayEquals(new String[] {"a", "b"}, stmt.getParameterNames());
        assertEquals(
                "the lookup ends the transaction it began",
                Arrays.asList(
                        "PREPARE",
                        "END_TRANSACTION",
                        "PREPARE",
                        "PARAMETER_INFO 2",
                        "CLOSE_USTATEMENT 2"),
                requests());
        assertFalse("the statement itself stays open", stmt.isClosed());
    }

    @Test
    public void anotherStatementsTransactionIsNotEnded() throws Exception {
        endTransaction();
        conn.report(0);
        conn.replyNext(NEW_HANDLE, preparedCall());
        conn.thenReply(2, names("a", "b"));

        assertArrayEquals(new String[] {"a", "b"}, stmt.getParameterNames());
        assertEquals(
                Arrays.asList("PREPARE", "END_TRANSACTION", "PREPARE", "PARAMETER_INFO 2"),
                requests());
    }

    @Test
    public void aFailedPrepareIsTheErrorOfTheLookup() throws Exception {
        endTransaction();
        conn.refuseNextRequest(-1, "no such procedure");

        assertNull(stmt.getParameterNames());
        assertEquals(-1, stmt.getRecentError().getJdbcErrorCode());
        assertFalse("the statement itself stays open", stmt.isClosed());
    }

    @Test
    public void statementPoolingKeepsTheHandle() throws Exception {
        conn.brokerInfo[UConnection.BROKER_INFO_STATEMENT_POOLING] = 1;
        endTransaction();
        conn.replyNext(2, names("a", "b"));

        assertArrayEquals(new String[] {"a", "b"}, stmt.getParameterNames());
        assertEquals(Arrays.asList("PREPARE", "END_TRANSACTION", "PARAMETER_INFO 1"), requests());
    }

    /** A reply that reports no open transaction, as the FETCH the CAS commits after. */
    private void endTransaction() throws Exception {
        conn.replyNext(new byte[0], false, 0);
        conn.outBuffer.newRequest(UFunctionCode.END_TRANSACTION);
        conn.send_recv_msg();
    }

    /** The requests sent, and the server handle of those that carry one first. */
    private List<String> requests() {
        List<String> requests = new ArrayList<String>();
        ByteBuffer sent = ByteBuffer.wrap(conn.sent());
        while (sent.hasRemaining()) {
            int next = sent.getInt() + 4 + sent.position();
            sent.getInt();
            int code = sent.get();
            String request = null;
            for (UFunctionCode function : UFunctionCode.values()) {
                if (function.getCode() == code) {
                    request = function.name();
                }
            }
            if (request.equals("PARAMETER_INFO") || request.equals("CLOSE_USTATEMENT")) {
                sent.getInt();
                request += " " + sent.getInt();
            }
            requests.add(request);
            sent.position(next);
        }
        return requests;
    }

    /** PREPARE reply after the handle: cache lifetime, type, markers, updatable, columns. */
    private static byte[] preparedCall() {
        ByteBuffer body = ByteBuffer.allocate(14);
        body.putInt(-1).put((byte) 0x7e).putInt(2).put((byte) 0).putInt(0);
        return body.array();
    }

    private static byte[] names(String... names) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        for (String name : names) {
            out.write(new byte[9]); // mode, type, scale, precision
            out.writeInt(name.length() + 1);
            out.write(name.getBytes(StandardCharsets.US_ASCII));
            out.writeByte(0);
        }
        return body.toByteArray();
    }
}
