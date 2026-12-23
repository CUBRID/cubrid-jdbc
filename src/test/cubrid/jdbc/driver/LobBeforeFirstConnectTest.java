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
import static org.junit.Assert.assertThrows;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import org.junit.Test;

/** A connection that has never connected makes the LOBs of its broker from the first call on. */
public final class LobBeforeFirstConnectTest {

    @Test
    public void theFirstBlobAndClobAreInternal() throws Exception {
        CUBRIDConnection forBlob = neverConnected(UConnection.PROTOCOL_V13);
        CUBRIDConnection forClob = neverConnected(UConnection.PROTOCOL_V13);

        assertEquals(CUBRIDBlob.class, forBlob.createBlob().getClass());
        assertEquals(CUBRIDClob.class, forClob.createClob().getClass());
    }

    @Test
    public void theFirstBfileAndCfileAreExternal() throws Exception {
        CUBRIDConnection forBfile = neverConnected(UConnection.PROTOCOL_V13);
        CUBRIDConnection forCfile = neverConnected(UConnection.PROTOCOL_V13);

        assertEquals(CUBRIDBfile.class, forBfile.createBfile().getClass());
        assertEquals(CUBRIDCfile.class, forCfile.createCfile().getClass());
    }

    @Test
    public void theFirstBlobAndClobOfAnOlderBrokerAreExternal() throws Exception {
        CUBRIDConnection forBlob = neverConnected(UConnection.PROTOCOL_V12);
        CUBRIDConnection forClob = neverConnected(UConnection.PROTOCOL_V12);

        assertEquals(CUBRIDBfile.class, forBlob.createBlob().getClass());
        assertEquals(CUBRIDCfile.class, forClob.createClob().getClass());
    }

    @Test
    public void anOlderBrokerHasNoBfileOrCfile() throws Exception {
        CUBRIDConnection conn = neverConnected(UConnection.PROTOCOL_V12);

        SQLException bfile = assertThrows(SQLException.class, () -> conn.createBfile());
        SQLException cfile = assertThrows(SQLException.class, () -> conn.createCfile());

        assertEquals(UErrorCode.CAS_ER_VERSION, bfile.getErrorCode());
        assertEquals(UErrorCode.CAS_ER_VERSION, cfile.getErrorCode());
    }

    /** The broker speaks this protocol version, and answers a request for an external LOB. */
    private static CUBRIDConnection neverConnected(int protocolVersion)
            throws IOException, SQLException {
        StreamSocket socket = StreamSocket.neverConnected(protocolVersion);
        byte[] locator = "file:/lob/t.0001\0".getBytes(StandardCharsets.US_ASCII);
        socket.replyNewLob(
                ByteBuffer.allocate(4 + 8 + 4 + locator.length)
                        .putInt(0)
                        .putLong(0)
                        .putInt(locator.length)
                        .put(locator)
                        .array());
        return new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
    }
}
