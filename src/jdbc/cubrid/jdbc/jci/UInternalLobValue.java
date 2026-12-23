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

import java.sql.SQLException;

/*
 * A small BLOB/CLOB value whose locator came in a fetch. Its content is read whole, with no stream,
 * in a request of its column's batch (UInternalLobBatch).
 */
public final class UInternalLobValue {
    /* A value of at most this many bytes is read whole, and bound by its content: the server's
     * INTERNAL_LOB_NO_STREAM_MAX. */
    public static final int VALUE_MAX = 64 * 1024;

    final byte[] locator;
    final int length;
    final int index; // in the column's values
    volatile byte[] content = null;
    volatile UInternalLobBatch batch; // null once asked for, set after content

    UInternalLobValue(UInternalLobBatch batch, byte[] locator, int length, int index) {
        this.batch = batch;
        this.locator = locator;
        this.length = length;
        this.index = index;
    }

    /* The content, or null when the server did not give it: it is then read with a stream. */
    public byte[] read(UConnection conn) throws SQLException {
        UInternalLobBatch b = batch;
        if (b != null) {
            b.readFrom(this, conn);
        }
        return content;
    }
}
