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
import static org.junit.Assert.fail;

import org.junit.Test;

/** What may go to the CAS as a BLOB/CLOB parameter. */
public final class InternalLobBindTest {

    /** The content and the NUL counted with it, so that an empty value is not a NULL. */
    @Test
    public void aSmallValueGoesWithItsContent() throws Exception {
        UOutputBuffer out = new StreamSocket(UConnection.PROTOCOL_V13, 0).outBuffer;

        assertEquals(
                4 + 3 + 1,
                out.writeParameter(
                        UUType.U_TYPE_CLOB,
                        new UStatement.InternalLobContent(new byte[] {'a', 'b', 'c'}),
                        false));
        assertEquals(
                4 + 1,
                out.writeParameter(
                        UUType.U_TYPE_BLOB, new UStatement.InternalLobContent(new byte[0]), false));
    }

    /** The content bound and batched counts toward one request, until it is replaced or cleared. */
    @Test
    public void contentIsCountedOverTheParametersAndTheBatch() throws Exception {
        UBindParameter first = new UBindParameter(2, UConnection.DBMS_CUBRID);

        first.setParameter(0, UUType.U_TYPE_BLOB, new UStatement.InternalLobContent(new byte[9]));
        first.setParameter(1, UUType.U_TYPE_BLOB, new UStatement.InternalLobContent(new byte[5]));
        assertEquals(14, first.lobContentBytes);
        assertEquals("what binding index 0 again replaces", 5, first.lobContentBytesBut(0));
        first.setParameter(0, UUType.U_TYPE_BLOB, new UStatement.InternalLobContent(new byte[2]));
        assertEquals("replaced", 7, first.lobContentBytes);
        first.setParameter(1, UUType.U_TYPE_STRING, "text");
        assertEquals("another type", 2, first.lobContentBytes);
        first.clear();
        assertEquals(0, first.lobContentBytes);
    }

    /**
     * An updatable result set hands a BLOB/CLOB column a byte[]; updateCharacterStream's has lost
     * every character Latin-1 does not have, so it must not be stored.
     */
    @Test
    public void bytesOfAnUpdatableResultSetAreRefused() throws Exception {
        UOutputBuffer out = new StreamSocket(UConnection.PROTOCOL_V13, 0).outBuffer;

        for (byte type : new byte[] {UUType.U_TYPE_BLOB, UUType.U_TYPE_CLOB}) {
            try {
                out.writeParameter(type, new byte[] {1}, false);
                fail("type " + type);
            } catch (UJciException expected) {
                assertEquals(UErrorCode.ER_TYPE_CONVERSION, expected.getJciError());
            }
        }
    }
}
