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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

/**
 * A deferred handle close is a server handle number of the CAS that issued it, and the next PREPARE
 * carries it. Once the socket is given up, the next CAS hands out the same small numbers, so such a
 * close must not reach it (APIS-1147).
 */
public class DeferredCloseHandleResetTest {

    private static final byte PREPARE_FLAG = 0;

    /** The PREPARE this connection sends next, as it goes on the wire. */
    private static byte[] nextPrepare(StreamSocket conn) {
        int before = conn.sent().length;
        conn.loseCas(); // no reply: only the request matters
        conn.prepare("SELECT 1", PREPARE_FLAG);
        byte[] all = conn.sent();
        return Arrays.copyOfRange(all, before, all.length);
    }

    @Test
    public void resetConnectionForgetsTheDeferredCloses() throws Exception {
        StreamSocket conn = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        conn.deferred_close_handle.add(1);
        conn.deferred_close_handle.add(2);

        conn.resetConnection();

        assertTrue("the next request reconnects", conn.reconnects());
        assertTrue(conn.deferred_close_handle.isEmpty());
    }

    @Test
    public void clientSocketCloseForgetsTheDeferredCloses() throws Exception {
        StreamSocket conn = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        conn.deferred_close_handle.add(1);

        conn.clientSocketClose();

        assertTrue(conn.deferred_close_handle.isEmpty());
    }

    @Test
    public void thePrepareAfterAResetCarriesNoCloseOfTheOldCas() throws Exception {
        StreamSocket fresh = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        byte[] expected = nextPrepare(fresh);

        StreamSocket reset = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        reset.deferred_close_handle.add(1);
        reset.resetConnection();

        assertArrayEquals(expected, nextPrepare(reset));
    }

    @Test
    public void withoutAResetThePrepareCarriesTheClose() throws Exception {
        StreamSocket fresh = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        byte[] withoutClose = nextPrepare(fresh);

        StreamSocket kept = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        kept.deferred_close_handle.add(1);

        assertFalse(
                "the same CAS frees the handle with the PREPARE",
                Arrays.equals(withoutClose, nextPrepare(kept)));
        assertTrue(kept.deferred_close_handle.isEmpty());
    }

    @Test
    public void aConnectionCanBeResetBeforeItsFirstRequest() throws Exception {
        UClientSideConnection conn =
                new UClientSideConnection("127.0.0.1", 1, "demodb", "dba", "", null);

        conn.resetConnection();

        assertTrue("the first request connects", conn.needReconnection);
    }
}
