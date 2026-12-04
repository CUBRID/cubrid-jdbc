/*
 * Copyright (C) 2008 Search Solution Corporation.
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

import java.io.ByteArrayInputStream;

/**
 * What core does with a CLOB column of a fetched row, through its own code: {@link
 * UInputBuffer#readClob} decodes the handle and asks the value objects' owner for its socket's
 * charset. A kit result set does not decode rows, so a test calls this inside the leg's monitor,
 * where {@code CUBRIDResultSet.next()} calls it.
 */
public final class KitLob {
    private static final int HANDLE = 16;

    private KitLob() {}

    /**
     * Decodes one CLOB value read on {@code socket}, as a fetch does.
     *
     * @param socket the leg's socket
     */
    public static void decodeClob(final UConnection socket) throws Exception {
        final byte[] reply = new byte[8 + 4 + HANDLE];
        final int capacity = 4 + HANDLE; // the result code, then the packed handle
        reply[0] = (byte) (capacity >>> 24);
        reply[1] = (byte) (capacity >>> 16);
        reply[2] = (byte) (capacity >>> 8);
        reply[3] = (byte) capacity;
        final UInputBuffer in =
                new UInputBuffer(
                        new UTimedDataInputStream(new ByteArrayInputStream(reply), "kit", 1),
                        socket);
        try {
            in.readClob(HANDLE, socket.getCUBRIDConnection());
        } catch (UJciException notARealHandle) {
            // the owner was asked for its socket before the handle was read
        }
    }
}
