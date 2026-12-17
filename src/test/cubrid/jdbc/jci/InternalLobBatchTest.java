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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.nio.ByteBuffer;
import java.sql.SQLException;
import org.junit.Test;

/** Small BLOB/CLOB values of one fetch are read together, and one the CAS does not give is not. */
public final class InternalLobBatchTest {

    private static final byte[] LOCATOR_A = {'a'};
    private static final byte[] LOCATOR_B = {'b'};

    /** Reading a value brings the ones fetched after it; one fetched before it waits. */
    @Test
    public void oneRequestBringsTheValuesAfterTheOneRead() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        UInternalLobBatch batch = new UInternalLobBatch();
        UInternalLobBatch.Value before = batch.add(new byte[] {'0'}, 1);
        UInternalLobBatch.Value a = batch.add(LOCATOR_A, 2);
        UInternalLobBatch.Value b = batch.add(LOCATOR_B, 0);

        socket.replyNext(
                ByteBuffer.allocate(4 + 2 + 4).putInt(2).put(new byte[] {5, 6}).putInt(0).array());
        assertArrayEquals(new byte[] {5, 6}, a.read(socket));
        int sent = socket.sent().length;
        assertArrayEquals(new byte[0], b.read(socket));
        assertArrayEquals(new byte[] {5, 6}, a.read(socket));
        assertEquals("both came with the first request", sent, socket.sent().length);

        socket.replyNext(ByteBuffer.allocate(4 + 1).putInt(1).put((byte) 9).array());
        assertArrayEquals(new byte[] {9}, before.read(socket));
    }

    /** A value that is gone or not readable comes with size -1: a stream read then reports why. */
    @Test
    public void aValueNotGivenIsLeftToAStream() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        UInternalLobBatch batch = new UInternalLobBatch();
        UInternalLobBatch.Value a = batch.add(LOCATOR_A, 3);
        UInternalLobBatch.Value b = batch.add(LOCATOR_B, 1);

        socket.replyNext(ByteBuffer.allocate(4 + 4 + 1).putInt(-1).putInt(1).put((byte) 7).array());
        assertNull(a.read(socket));
        assertArrayEquals(new byte[] {7}, b.read(socket));
    }

    /** A CAS that has no such request is asked once; every value is then read with a stream. */
    @Test
    public void aCasWithoutTheRequestIsAskedOnce() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);

        socket.refuseNextRequest(UErrorCode.CAS_ER_NOT_IMPLEMENTED, "not implemented");
        assertNull(new UInternalLobBatch().add(LOCATOR_A, 1).read(socket));
        int sent = socket.sent().length;
        assertNull(new UInternalLobBatch().add(LOCATOR_B, 1).read(socket));
        assertEquals("nothing was sent", sent, socket.sent().length);
    }

    /** When the request itself fails the value can be asked for again. */
    @Test
    public void aFailedRequestLeavesTheValueToBeAskedAgain() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        UInternalLobBatch.Value a = new UInternalLobBatch().add(LOCATOR_A, 1);

        socket.refuseNextRequest(-72, "unilaterally aborted");
        try {
            a.read(socket);
            fail("the request failed");
        } catch (SQLException expected) {
            assertEquals(-72, expected.getErrorCode());
        }
        socket.replyNext(ByteBuffer.allocate(4 + 1).putInt(1).put((byte) 8).array());
        assertArrayEquals(new byte[] {8}, a.read(socket));
    }

    /** A value over VALUE_MAX is streamed and joins no batch. */
    @Test
    public void aBigValueJoinsNoBatch() {
        UInternalLobBatch batch = new UInternalLobBatch();

        assertEquals(UInternalLobBatch.VALUE_MAX, batch.add(LOCATOR_A, 64 * 1024).length);
        assertNull(batch.add(LOCATOR_B, 64 * 1024 + 1));
    }
}
