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

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/*
 * The byte-stream requests of PROTOCOL_V13 (UFunctionCode.STREAM_*). An upload, opened by a
 * statement (COPY ... FROM STDIN) or by init (), takes sendData () until end () or abort (). A
 * download is opened by readOpen (), read until eof and then released. A download handle lasts
 * only as long as the transaction that opened it: a commit ends it, and in auto-commit so does any
 * other statement on the connection, after which a read fails with -1218. Each request holds the
 * connection's lock and leaves its error in the connection's error handler, as the requests of
 * UConnection do; a request that fails returns -1.
 */
public final class UStream {

    /* The core bounds one download read by this, whatever was asked. */
    public static final int READ_MAX_CHUNK = 1024 * 1024;

    /* The CAS takes at most this many tokens in one STREAM_UPLOAD_RELEASE. */
    private static final int UPLOAD_RELEASE_MAX = 1024;

    /* The flags byte of INIT and the download requests, and the flags download replies carry. */
    public static final byte FLAG_RELEASE_AT_EOF = 0x01;
    public static final byte FLAG_AUTO_COMMIT = 0x02;
    public static final int FLAG_EOF = 0x01;
    public static final int FLAG_RELEASED = 0x02;

    /* What a request sends after its function code. */
    private interface Arguments {
        void write(UOutputBuffer out) throws IOException;
    }

    /* What a request returns, read from a reply whose result code is not negative. */
    private interface Result {
        long read(UInputBuffer in) throws UJciException;
    }

    private static final Arguments NO_ARGUMENTS = out -> {};

    private final UConnection conn;
    private boolean readsNoValues = false; // the CAS answered that it has no INTERNAL_LOB_READ

    /* the handles of the downloads neither read to the end nor released; guarded by conn */
    private final Set<Long> openReads = new HashSet<Long>();

    UStream(UConnection conn) {
        this.conn = conn;
    }

    // UFunctionCode.STREAM_INIT: opens an upload of a kind the driver opens itself
    public int init(final int streamKind, final byte[] config) {
        boolean valid = config != null;
        return (int)
                request(
                        UFunctionCode.STREAM_INIT,
                        valid,
                        out -> {
                            out.addInt(streamKind);
                            out.addBytes(config);
                            /* no FINAL flag and no first chunk: this only opens */
                            out.addByte(conn.getAutoCommit() ? FLAG_AUTO_COMMIT : (byte) 0);
                            out.addBytes(new byte[0]);
                        },
                        UInputBuffer::getResCode);
    }

    // UFunctionCode.STREAM_SEND_DATA
    public int sendData(final byte[] data, final int start, final int len) {
        boolean valid =
                data != null
                        && start >= 0
                        && len >= 0
                        && start <= data.length
                        && len <= data.length - start;
        return (int)
                request(
                        UFunctionCode.STREAM_SEND_DATA,
                        valid,
                        out -> out.addBytes(data, start, len),
                        UInputBuffer::getResCode);
    }

    /* Returns the 64-bit value the kind defines: the rows loaded for COPY, the upload token for
     * internal-LOB (kind 1). */
    // UFunctionCode.STREAM_END
    public long end() {
        return request(UFunctionCode.STREAM_END, NO_ARGUMENTS, UInputBuffer::readLong);
    }

    // UFunctionCode.STREAM_ABORT
    public int abort() {
        return (int) request(UFunctionCode.STREAM_ABORT, NO_ARGUMENTS, UInputBuffer::getResCode);
    }

    /* The open may bring the first piece of at most firstMax bytes into buf. reply[0] gets its
     * length, reply[1] the reply flags. Returns the handle, or 0 once the server released it. */
    // UFunctionCode.STREAM_READ_OPEN
    public long readOpen(
            final int streamKind,
            final byte[] config,
            final int firstMax,
            final byte flags,
            final byte[] buf,
            final int[] reply) {
        boolean valid =
                config != null
                        && firstMax >= 0
                        && (firstMax == 0 || (buf != null && firstMax <= buf.length))
                        && reply != null
                        && reply.length >= 2;
        synchronized (conn) {
            if (!conn.isActive()) {
                /* the handles went with their transaction */
                openReads.clear();
            }
            long opened =
                    request(
                            UFunctionCode.STREAM_READ_OPEN,
                            valid,
                            out -> {
                                out.addInt(streamKind);
                                out.addBytes(config);
                                out.addInt(firstMax);
                                out.addByte(readFlags(flags));
                            },
                            in -> {
                                long handle = in.readLong();
                                readPiece(in, buf, 0, firstMax, reply);
                                return handle;
                            });
            if (opened > 0 && (reply[1] & FLAG_RELEASED) == 0) {
                openReads.add(opened);
            }
            return opened;
        }
    }

    /* Reads at most max bytes into buf at offset, and the core sends at most READ_MAX_CHUNK of them;
     * replyFlags[0] gets the reply flags. Returns the bytes read. */
    // UFunctionCode.STREAM_READ
    public int read(
            final long handle,
            final byte[] buf,
            final int offset,
            final int max,
            final byte flags,
            final int[] replyFlags) {
        boolean valid =
                handle > 0
                        && buf != null
                        && max > 0
                        && offset >= 0
                        && offset <= buf.length
                        && max <= buf.length - offset
                        && replyFlags != null
                        && replyFlags.length >= 1;
        return (int)
                request(
                        UFunctionCode.STREAM_READ,
                        valid,
                        out -> {
                            out.addLong(handle);
                            out.addInt(max);
                            out.addByte(readFlags(flags));
                        },
                        in -> {
                            int[] reply = new int[2];
                            readPiece(in, buf, offset, max, reply);
                            replyFlags[0] = reply[1];
                            if ((reply[1] & FLAG_RELEASED) != 0) {
                                openReads.remove(handle);
                            }
                            return reply[0];
                        });
    }

    /* A handle the server no longer has -- released at eof, on a failed read, with its
     * transaction or with its CAS -- is not an error. A connection that has to reconnect lost
     * them all, so the release is not sent. */
    // UFunctionCode.STREAM_RELEASE
    public int release(final long handle) {
        synchronized (conn) {
            openReads.remove(handle);
            if (conn.needReconnection && !conn.isClosed) {
                conn.errorHandler = new UError(conn);
                return 0;
            }
        }
        return (int)
                request(
                        UFunctionCode.STREAM_RELEASE,
                        out -> {
                            out.addLong(handle);
                            /* in auto-commit, the release that unties the transaction commits it */
                            out.addByte(conn.getAutoCommit() ? (byte) 1 : (byte) 0);
                        },
                        UInputBuffer::getResCode);
    }

    /* Releases the downloads left open, whose table locks would last into the work of whoever gets
     * this connection next. */
    public void releaseOpenReads() {
        synchronized (conn) {
            if (conn.isActive()) {
                for (long handle : new ArrayList<Long>(openReads)) {
                    release(handle);
                }
            }
            openReads.clear();
        }
    }

    /* Drops internal-LOB uploads a statement discarded before any execute sent them; the CAS keeps
     * one an open statement binds. The tokens go UPLOAD_RELEASE_MAX to a request. */
    // UFunctionCode.STREAM_UPLOAD_RELEASE
    public int uploadRelease(final List<Long> tokens) {
        synchronized (conn) {
            int result = 0;
            for (int from = 0; from < tokens.size() && result >= 0; from += UPLOAD_RELEASE_MAX) {
                final List<Long> batch =
                        tokens.subList(from, Math.min(tokens.size(), from + UPLOAD_RELEASE_MAX));
                result =
                        (int)
                                request(
                                        UFunctionCode.STREAM_UPLOAD_RELEASE,
                                        out -> {
                                            for (long token : batch) {
                                                out.addLong(token);
                                            }
                                        },
                                        UInputBuffer::getResCode);
            }
            return result;
        }
    }

    /* Reads small internal-LOB values whole, with no stream. contents[i] stays null for a value the
     * server did not give (gone, or not readable by the user), which a stream read then reports, and
     * for every value when the server has no such request. */
    // UFunctionCode.INTERNAL_LOB_READ
    int readValues(final List<UInternalLobValue> values, final byte[][] contents) {
        synchronized (conn) {
            if (readsNoValues) {
                return 0;
            }
            int result =
                    (int)
                            request(
                                    UFunctionCode.INTERNAL_LOB_READ,
                                    out -> {
                                        out.addByte(readFlags((byte) 0));
                                        for (UInternalLobValue v : values) {
                                            out.addBytes(v.locator);
                                        }
                                    },
                                    in -> {
                                        for (int i = 0; i < contents.length; i++) {
                                            int size = in.readInt();
                                            if (size >= 0 && size != values.get(i).length) {
                                                throw conn.createJciException(
                                                        UErrorCode.ER_COMMUNICATION);
                                            }
                                            contents[i] = (size < 0) ? null : in.readBytes(size);
                                        }
                                        return 0;
                                    });
            if (result < 0
                    && conn.errorHandler.getJdbcErrorCode() == UErrorCode.CAS_ER_NOT_IMPLEMENTED) {
                readsNoValues = true;
                return 0;
            }
            return result;
        }
    }

    /* The caller asks only for FLAG_RELEASE_AT_EOF. FLAG_AUTO_COMMIT follows the connection, so in
     * auto-commit the release that unties the transaction commits it. */
    private byte readFlags(byte flags) {
        flags &= FLAG_RELEASE_AT_EOF;
        return conn.getAutoCommit() ? (byte) (flags | FLAG_AUTO_COMMIT) : flags;
    }

    /* A piece of a download reply: its length, the reply flags, then the bytes. */
    private void readPiece(UInputBuffer in, byte[] buf, int offset, int max, int[] reply)
            throws UJciException {
        int nread = in.readInt();
        int flags = in.readInt();
        if (nread < 0 || nread > max) {
            throw conn.createJciException(UErrorCode.ER_COMMUNICATION);
        }
        if (nread > 0) {
            in.readBytes(buf, offset, nread);
        }
        reply[0] = nread;
        reply[1] = flags;
    }

    /*
     * No usable reply: the CAS and its stream may be gone. In auto-commit the transaction went with
     * them, so the socket is closed and the next statement reconnects at once. Otherwise the
     * application's commit has to fail on the lost connection, so the socket is left for it.
     */
    private void startOverAfterLostReply() {
        if (conn.getAutoCommit()) {
            conn.clientSocketClose();
        }
    }

    private long request(UFunctionCode code, Arguments args, Result result) {
        return request(code, true, args, result);
    }

    private long request(UFunctionCode code, boolean valid, Arguments args, Result result) {
        synchronized (conn) {
            conn.errorHandler = new UError(conn);
            if (conn.isClosed) {
                conn.errorHandler.setErrorCode(UErrorCode.ER_IS_CLOSED);
                return -1;
            }
            if (!valid) {
                conn.errorHandler.setErrorCode(UErrorCode.ER_INVALID_ARGUMENT);
                return -1;
            }
            try {
                conn.setBeginTime();
                conn.checkReconnect();
                if (conn.errorHandler.getErrorCode() != UErrorCode.ER_NO_ERROR) return -1;
                /* an older CAS closes the connection on a function code it does not know */
                if (conn.brokerProtocolVersion() < UConnection.PROTOCOL_V13
                        || conn.casPredatesStreams()) {
                    conn.errorHandler.setDBError(
                            UErrorCode.CAS_ER_NOT_IMPLEMENTED,
                            UErrorCode.codeToCASMessage(UErrorCode.CAS_ER_NOT_IMPLEMENTED));
                    return -1;
                }

                conn.outBuffer.newRequest(conn.output, code);
                args.write(conn.outBuffer);
                /* a reply with a negative result code throws in UInputBuffer */
                return result.read(conn.send_recv_msg());
            } catch (UJciException e) {
                conn.logException(e);
                e.toUError(conn.errorHandler);
                if (e.getJciError() != UErrorCode.ER_DBMS) {
                    startOverAfterLostReply();
                }
            } catch (IOException e) {
                conn.logException(e);
                conn.errorHandler.setErrorCode(UErrorCode.ER_COMMUNICATION, e);
                startOverAfterLostReply();
            } catch (Exception e) {
                conn.logException(e);
                conn.errorHandler.setErrorCode(UErrorCode.ER_UNKNOWN, e);
            }
            return -1;
        }
    }
}
