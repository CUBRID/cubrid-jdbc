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

import cubrid.jdbc.driver.CUBRIDException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/*
 * The small BLOB/CLOB values of one column whose locators came in one fetch. When the content of one
 * is read, the next ones of the column that were not read yet are asked for in the same request, with
 * no stream: as many as the application has been reading one after another, starting from the value
 * alone.
 */
public final class UInternalLobBatch {
    /* A value of at most this many bytes is read whole, and bound by its content: the server's
     * INTERNAL_LOB_NO_STREAM_MAX. */
    public static final int VALUE_MAX = 64 * 1024;
    /* what one request takes: INTERNAL_LOB_READ_MAX_COUNT, INTERNAL_LOB_READ_MAX_BYTES. The server may
     * give fewer: the others are read with a stream, as a value it does not give. */
    private static final int COUNT_MAX = 1024;
    private static final int BYTES_MAX = 1024 * 1024;

    public static final class Value {
        final byte[] locator;
        final int length;
        private final int index; // in the column's values
        private volatile byte[] content = null;
        private volatile UInternalLobBatch batch; // null once asked for, set after content

        private Value(UInternalLobBatch batch, byte[] locator, int length, int index) {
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

    /* in fetch order, null once asked for */
    private final List<Value> values = new ArrayList<Value>();
    private int next = -1; // the value after those the last request asked for
    private int window = 0; // how many the last request asked for

    /* Returns null for a value too big for a batch. An empty value has nothing to ask for: it is
     * read with no request, and takes no place in one. */
    Value add(byte[] locator, long length) {
        if (length > VALUE_MAX) {
            return null;
        }
        if (length == 0) {
            Value empty = new Value(null, locator, 0, -1);
            empty.content = new byte[0];
            return empty;
        }
        Value v = new Value(this, locator, (int) length, values.size());
        values.add(v);
        return v;
    }

    /* Reading on from where the last request ended asks for twice as many: reading all of them takes
     * few requests, reading a few of them brings few values not read. */
    private synchronized void readFrom(Value first, UConnection conn) throws SQLException {
        if (first.batch == null) {
            /* another thread's request brought it */
            return;
        }
        window = (first.index == next) ? Math.min(window * 2, COUNT_MAX) : 1;
        int to = first.index;
        int bytes = 0;
        while (to < values.size() && to - first.index < window && values.get(to) != null) {
            bytes += values.get(to).length;
            if (to > first.index && bytes > BYTES_MAX) {
                break;
            }
            to++;
        }
        next = to;
        List<Value> asked = new ArrayList<Value>(values.subList(first.index, to));
        byte[][] contents = new byte[asked.size()][];
        if (conn.getStream().readValues(asked, contents) < 0) {
            /* not the values' own errors: the request or its transaction failed */
            throw new CUBRIDException(conn.getRecentError());
        }
        for (int i = 0; i < contents.length; i++) {
            Value v = asked.get(i);
            v.content = contents[i];
            v.batch = null;
            values.set(v.index, null);
        }
    }
}
