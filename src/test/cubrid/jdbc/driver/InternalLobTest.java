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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UFunctionCode;
import cubrid.jdbc.jci.UStream;
import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDOIDImpl;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.CharArrayReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.SQLException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialClob;
import org.junit.Test;

public final class InternalLobTest {

    private static final byte[] LOCATOR = "lob:1".getBytes(StandardCharsets.US_ASCII);
    private static final long HANDLE = 77;
    private static final int STILL_OPEN = 0;
    private static final int LARGE_VALUE_LENGTH = 100 * 1024;
    /** What a Clob's reader takes from the server at once. */
    private static final int READER_BUFFER_LENGTH = 128 * 1024;

    /** More than the readers a connection keeps, so none of those it had stays open. */
    private static final int OTHER_LOBS = 100;

    private static final byte[] RELEASE_REQUEST =
            ByteBuffer.allocate(Byte.BYTES + Integer.BYTES + Long.BYTES)
                    .put(UFunctionCode.STREAM_RELEASE.getCode())
                    .putInt(Long.BYTES)
                    .putLong(HANDLE)
                    .array();
    private static final byte[] RELEASE_REPLY = {};
    private static final byte[] UPLOAD_RELEASE_REQUEST =
            ByteBuffer.allocate(Byte.BYTES + Integer.BYTES + Long.BYTES)
                    .put(UFunctionCode.STREAM_UPLOAD_RELEASE.getCode())
                    .putInt(Long.BYTES)
                    .putLong(HANDLE)
                    .array();

    private static final byte U_TYPE_BLOB = 23;

    private static final byte[] UPLOAD_INIT_REPLY = {};
    private static final byte[] UPLOAD_DATA_REPLY = {};
    private static final byte[] UPLOAD_END_REPLY = new byte[Long.BYTES];

    private static final int SOME_SERVER_ERROR = -1234;
    private static final int ER_STREAM_NOT_OPEN = -1218;
    private static final int ER_TM_SERVER_DOWN_UNILATERALLY_ABORTED = -111;

    /** The server's answer to a deadlock's victim, whose transaction it has rolled back. */
    private static final int ER_LK_UNILATERALLY_ABORTED = -72;

    @Test
    public void aServerErrorInAReadKeepsItsCode() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);

        socket.refuseNextRequest(SOME_SERVER_ERROR, "no such locator");
        SQLException blobError =
                assertThrows(SQLException.class, () -> storedBlob(conn).getBytes(1, 10));
        assertEquals(SOME_SERVER_ERROR, blobError.getErrorCode());

        socket.refuseNextRequest(SOME_SERVER_ERROR, "no such locator");
        SQLException clobError =
                assertThrows(SQLException.class, () -> storedClob(conn, 10).getSubString(1, 5));
        assertEquals(SOME_SERVER_ERROR, clobError.getErrorCode());
    }

    @Test
    public void aServerErrorInReadingAValueToBindKeepsItsCode() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);

        socket.refuseNextRequest(SOME_SERVER_ERROR, "no such locator");
        SQLException blobError =
                assertThrows(
                        SQLException.class,
                        () -> CUBRIDInternalLobUpload.of(conn, storedBlob(conn)));
        assertEquals(SOME_SERVER_ERROR, blobError.getErrorCode());

        socket.refuseNextRequest(SOME_SERVER_ERROR, "no such locator");
        SQLException clobError =
                assertThrows(
                        SQLException.class,
                        () -> CUBRIDInternalLobUpload.of(conn, storedClob(conn, 10)));
        assertEquals(SOME_SERVER_ERROR, clobError.getErrorCode());
    }

    @Test
    public void anotherDriversErrorInAValueToBindStaysTheCause() throws Exception {
        CUBRIDConnection conn = connection(new StreamSocket(UConnection.PROTOCOL_V13, 0));
        IOException failure = new IOException(new SQLException("no such LOB", "99999", 22922));
        InputStream in =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw failure;
                    }
                };

        SQLException blobError =
                assertThrows(
                        SQLException.class,
                        () -> CUBRIDInternalLobUpload.fromStream(conn, true, in, -1));
        assertEquals(CUBRIDJDBCErrorCode.ioexception_in_stream, blobError.getErrorCode());
        assertSame(failure, blobError.getCause());

        SQLException clobError =
                assertThrows(
                        SQLException.class,
                        () ->
                                CUBRIDInternalLobUpload.fromReader(
                                        conn, new InputStreamReader(in), -1));
        assertEquals(CUBRIDJDBCErrorCode.ioexception_in_stream, clobError.getErrorCode());
        assertSame(failure, clobError.getCause());
    }

    @Test
    public void aBlobCopyCutShortReleasesItsDownload() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        socket.replyNext(readOpenReply(ascii("abc"), STILL_OPEN));
        socket.thenRefuse(SOME_SERVER_ERROR, "no upload");
        socket.thenReply(RELEASE_REPLY);

        SQLException e =
                assertThrows(
                        SQLException.class,
                        () -> CUBRIDInternalLobUpload.of(conn, storedBlob(conn)));
        assertEquals(SOME_SERVER_ERROR, e.getErrorCode());
        assertTrue(hasSent(socket, RELEASE_REQUEST));
    }

    @Test
    public void aClobCopyCutShortReleasesItsDownload() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        socket.replyNext(readOpenReply(ascii("abc"), STILL_OPEN));
        socket.thenRefuse(SOME_SERVER_ERROR, "no upload");
        socket.thenReply(RELEASE_REPLY);

        SQLException e =
                assertThrows(
                        SQLException.class,
                        () -> CUBRIDInternalLobUpload.of(conn, storedClob(conn, 10)));
        assertEquals(SOME_SERVER_ERROR, e.getErrorCode());
        assertTrue(hasSent(socket, RELEASE_REQUEST));
    }

    @Test
    public void aCopyOfAnotherDriversClobClosesItsReader() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        AtomicBoolean closed = new AtomicBoolean();
        char[] text = new char[LARGE_VALUE_LENGTH];
        Clob other =
                new SerialClob(text) {
                    @Override
                    public Reader getCharacterStream() {
                        return new CharArrayReader(text) {
                            @Override
                            public void close() {
                                closed.set(true);
                            }
                        };
                    }
                };
        socket.refuseNextRequest(SOME_SERVER_ERROR, "no upload");

        SQLException e =
                assertThrows(
                        SQLException.class,
                        () -> CUBRIDInternalLobUpload.of(connection(socket), other));
        assertEquals(SOME_SERVER_ERROR, e.getErrorCode());
        assertTrue(closed.get());
    }

    @Test
    public void aCopyOfAnotherDriversBlobOutlivesItsFailureToClose() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        byte[] content = new byte[LARGE_VALUE_LENGTH];
        Blob other =
                new SerialBlob(content) {
                    @Override
                    public InputStream getBinaryStream() {
                        return new ByteArrayInputStream(content) {
                            @Override
                            public void close() throws IOException {
                                throw new IOException("cannot close");
                            }
                        };
                    }
                };
        socket.replyNext(UPLOAD_INIT_REPLY);
        socket.thenReply(UPLOAD_DATA_REPLY);
        socket.thenReply(UPLOAD_END_REPLY);

        assertTrue(CUBRIDInternalLobUpload.of(connection(socket), other).isFinished());
    }

    @Test
    public void aCopyOfAnotherDriversBlobOutlivesARuntimeExceptionInItsClose() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        byte[] content = new byte[LARGE_VALUE_LENGTH];
        Blob other =
                new SerialBlob(content) {
                    @Override
                    public InputStream getBinaryStream() {
                        return new ByteArrayInputStream(content) {
                            @Override
                            public void close() {
                                throw new IllegalStateException("cannot close");
                            }
                        };
                    }
                };
        socket.replyNext(UPLOAD_INIT_REPLY);
        socket.thenReply(UPLOAD_DATA_REPLY);
        socket.thenReply(UPLOAD_END_REPLY);

        assertTrue(CUBRIDInternalLobUpload.of(connection(socket), other).isFinished());
    }

    @Test
    public void aReadCutOffWithItsTransactionOpensAgainWhereItStopped() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        InputStream in = storedBlob(connection(socket)).getBinaryStream();
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2, 3, 4}, STILL_OPEN));
        socket.thenRefuse(ER_STREAM_NOT_OPEN, "the stream is not open");
        socket.thenReply(readOpenReply(new byte[] {5, 6, 7, 8, 9}));

        assertArrayEquals(new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, readAll(in));
        assertTrue("opened again from byte 5", hasSent(socket, startOffsetAndLocator(5)));
    }

    @Test
    public void aReadCutOffPastTheFirstByteOpensAgainWhereItStopped() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        InputStream in = storedBlob(connection(socket)).getBinaryStream(4, 7);
        socket.replyNext(readOpenReply(new byte[] {3, 4, 5}, STILL_OPEN));
        socket.thenRefuse(ER_STREAM_NOT_OPEN, "the stream is not open");
        socket.thenReply(readOpenReply(new byte[] {6, 7, 8, 9}));

        assertArrayEquals(new byte[] {3, 4, 5, 6, 7, 8, 9}, readAll(in));
        assertTrue("opened at byte 3", hasSent(socket, startOffsetAndLocator(3)));
        assertTrue("opened again from byte 6", hasSent(socket, startOffsetAndLocator(6)));
    }

    @Test
    public void aBlobWindowInOrderReadsOnInTheOpenDownload() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Blob blob = storedBlob(connection(socket));
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2}));
        blob.getBytes(1, 3);
        socket.replyNext(readOpenReply(new byte[] {3, 4, 5, 6, 7, 8, 9}, STILL_OPEN));
        blob.getBytes(4, 3);
        int sent = socket.sent().length;

        assertArrayEquals(new byte[] {6, 7, 8}, blob.getBytes(7, 3));
        assertEquals("no new request", sent, socket.sent().length);
    }

    @Test
    public void aClobWindowInOrderReadsOnInTheOpenDownload() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Clob clob = clobReadToItsSixthCharacter(connection(socket), socket);
        int sent = socket.sent().length;

        assertEquals("ghi", clob.getSubString(7, 3));
        assertEquals("no new request", sent, socket.sent().length);
    }

    @Test
    public void aWindowInOrderReadsThroughTheConnectionsNewUConnection() throws Exception {
        StreamSocket branch = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        StreamSocket next = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnectionWrapperXA conn =
                new CUBRIDConnectionWrapperXA(branch, null, null, null, true);
        Blob blob = blobReadToItsSixthByte(conn, branch);
        Clob clob = clobReadToItsSixthCharacter(conn, branch);

        conn.xa_end(next);
        branch.close();
        conn.setAutoCommit(false);

        next.replyNext(readOpenReply(new byte[] {6, 7, 8, 9}));
        assertArrayEquals(new byte[] {6, 7, 8}, blob.getBytes(7, 3));
        next.replyNext(readOpenReply(ascii("abcdefghijklmnopqrst")));
        assertEquals("ghijklmn", clob.getSubString(7, 8));
    }

    @Test
    public void aWindowInOrderOutlivesItsReaderClosedByAnotherThread() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn =
                new CUBRIDConnection(socket, "jdbc:cubrid:test", "dba") {
                    // Threads that read other LOBs can close this reader as soon as it is kept.
                    @Override
                    void keepSeqReader(Closeable in) {
                        super.keepSeqReader(in);
                        for (int i = 0; i < OTHER_LOBS; i++) {
                            super.keepSeqReader(new ByteArrayInputStream(new byte[0]));
                        }
                    }
                };
        conn.setAutoCommit(false);

        Blob blob = storedBlob(conn);
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2}));
        assertArrayEquals(new byte[] {0, 1, 2}, blob.getBytes(1, 3));
        socket.replyNext(readOpenReply(new byte[] {3, 4, 5}, STILL_OPEN));
        socket.thenReply(RELEASE_REPLY);
        assertArrayEquals(new byte[] {3, 4, 5}, blob.getBytes(4, 3));
        socket.replyNext(readOpenReply(new byte[] {6, 7, 8, 9}));
        assertArrayEquals(new byte[] {6, 7, 8}, blob.getBytes(7, 3));

        Clob clob = storedClob(conn, 20);
        socket.replyNext(readOpenReply(ascii("abcdefghij"), STILL_OPEN));
        socket.thenReply(RELEASE_REPLY);
        assertEquals("abc", clob.getSubString(1, 3));
        socket.replyNext(readOpenReply(ascii("abcdefghij"), STILL_OPEN));
        socket.thenReply(RELEASE_REPLY);
        assertEquals("def", clob.getSubString(4, 3));
        socket.replyNext(readOpenReply(ascii("abcdefghijklmnopqrst")));
        assertEquals("ghijklmn", clob.getSubString(7, 8));
    }

    @Test
    public void aFreedBlobEndsItsOpenStream() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Blob blob = storedBlob(connection(socket));
        InputStream in = blob.getBinaryStream();
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2}, STILL_OPEN));
        in.read();
        socket.replyNext(RELEASE_REPLY);

        blob.free();

        assertTrue(hasSent(socket, RELEASE_REQUEST));
        assertThrows(IOException.class, in::read);
    }

    @Test
    public void aFreedClobEndsItsOpenReader() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Clob clob = storedClob(connection(socket), 2 * READER_BUFFER_LENGTH);
        Reader in = clob.getCharacterStream();
        socket.replyNext(readOpenReply(new byte[READER_BUFFER_LENGTH], STILL_OPEN));
        in.read();
        socket.replyNext(RELEASE_REPLY);

        clob.free();

        assertTrue(hasSent(socket, RELEASE_REQUEST));
        assertThrows(IOException.class, () -> readAll(in));
    }

    @Test
    public void aFreedClobEndsItsOpenAsciiStream() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Clob clob = storedClob(connection(socket), LARGE_VALUE_LENGTH);
        InputStream in = clob.getAsciiStream();
        socket.replyNext(readOpenReply(ascii("abc"), STILL_OPEN));
        in.read();
        socket.replyNext(RELEASE_REPLY);

        clob.free();

        assertTrue(hasSent(socket, RELEASE_REQUEST));
        assertThrows(IOException.class, in::read);
    }

    @Test
    public void aStreamOfAFreedBlobOpensNoDownload() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Blob blob = storedBlob(connection(socket));
        InputStream in = blob.getBinaryStream();

        blob.free();

        assertThrows(IOException.class, in::read);
        assertEquals("no request", 0, socket.sent().length);
    }

    @Test
    public void aFreedBlobEndsAStreamReadToItsLengthLimit() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Blob blob = storedBlob(connection(socket));
        InputStream in = blob.getBinaryStream(1, 3);
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2}, STILL_OPEN));
        assertEquals(3, in.read(new byte[3]));
        blob.getBinaryStream();
        socket.replyNext(RELEASE_REPLY);

        blob.free();

        assertTrue(hasSent(socket, RELEASE_REQUEST));
    }

    @Test
    public void aPooledCloseReleasesAHalfReadValue() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        blobReadToItsSixthByte(conn, socket);
        socket.replyNext(RELEASE_REPLY);

        conn.closeConnection();

        assertTrue(hasSent(socket, RELEASE_REQUEST));
    }

    @Test
    public void aPooledCloseEndsNoTransactionAnEarlierBorrowerLeft() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection first = connection(socket);
        UConnection uconn = first.getUConnection();
        first.setAutoCommit(false);
        blobReadToItsSixthByte(first, socket);
        socket.replyNext(RELEASE_REPLY);
        first.closeConnection();
        CUBRIDConnection second = new CUBRIDConnection(uconn, null, null);
        int commits = socket.commits();
        int sent = socket.sent().length;

        second.closeConnection();

        assertEquals("no request", sent, socket.sent().length);
        assertEquals(commits, socket.commits());
        assertEquals(0, socket.rollbacks());
    }

    @Test
    public void setValuesOnAConnectionClosedMeanwhileIsASqlException() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        CUBRIDOID oid = oid(conn);
        Blob closing =
                new SerialBlob(ascii("a")) {
                    @Override
                    public InputStream getBinaryStream() {
                        return new ByteArrayInputStream(ascii("a")) {
                            @Override
                            public void close() throws IOException {
                                try {
                                    conn.close();
                                } catch (SQLException e) {
                                    throw new IOException(e);
                                }
                            }
                        };
                    }
                };

        assertThrows(
                SQLException.class,
                () ->
                        oid.setValues(
                                new String[] {"b", "b2"},
                                new Object[] {closing, new SerialBlob(ascii("b"))}));
    }

    @Test
    public void setValuesSendsASmallBlobWithItsContent() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        socket.replyNext(new byte[0]);

        oid(connection(socket))
                .setValues(new String[] {"b"}, new Object[] {new SerialBlob(ascii("content"))});

        assertTrue(hasSent(socket, new byte[] {U_TYPE_BLOB, 0, 0, 0, 8, 'c', 'o', 'n', 't'}));
    }

    @Test
    public void setValuesUploadsALargeClobAndLeavesItsReleaseToTheCas() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        replyUpload(socket);
        socket.thenReply(new byte[0]);

        oid(connection(socket)).setValues(new String[] {"c"}, new Object[] {largeClob()});

        assertTrue(hasSent(socket, ascii("@internal_lob_upload:C:" + HANDLE + ":")));
        assertFalse(hasSent(socket, UPLOAD_RELEASE_REQUEST));
    }

    @Test
    public void aRefusedSetValuesReleasesItsUploads() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        replyUpload(socket);
        socket.thenRefuse(SOME_SERVER_ERROR, "no such attribute");
        socket.thenReply(RELEASE_REPLY);
        CUBRIDOID oid = oid(connection(socket));

        SQLException e =
                assertThrows(
                        SQLException.class,
                        () -> oid.setValues(new String[] {"c"}, new Object[] {largeClob()}));

        assertEquals(SOME_SERVER_ERROR, e.getErrorCode());
        assertTrue(hasSent(socket, UPLOAD_RELEASE_REQUEST));
    }

    @Test(timeout = 10000)
    public void aBlobReaderInUseIsNotClosedForOtherLobs() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        conn.setAutoCommit(false);
        Blob blob = blobReadToItsSixthByte(conn, socket);
        FutureTask<byte[]> window = new FutureTask<>(() -> blob.getBytes(7, 3));
        Thread reader = new Thread(window, "blob-reader");
        reader.setDaemon(true);

        synchronized (socket) {
            reader.start();
            while (reader.getState() != Thread.State.BLOCKED) {
                Thread.sleep(10);
            }
            socket.replyNext(readReply(new byte[] {6, 7, 8, 9}));
            for (int i = 0; i < OTHER_LOBS; i++) {
                conn.keepSeqReader(new ByteArrayInputStream(new byte[0]));
            }
        }
        assertArrayEquals(new byte[] {6, 7, 8}, window.get());
    }

    @Test(timeout = 10000)
    public void aClobReaderInUseIsNotClosedForOtherLobs() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        conn.setAutoCommit(false);
        Clob clob = clobReadToItsSixthCharacter(conn, socket);
        FutureTask<String> window = new FutureTask<>(() -> clob.getSubString(7, 8));
        Thread reader = new Thread(window, "clob-reader");
        reader.setDaemon(true);

        synchronized (socket) {
            reader.start();
            while (reader.getState() != Thread.State.BLOCKED) {
                Thread.sleep(10);
            }
            socket.replyNext(readReply(ascii("klmnopqrst")));
            for (int i = 0; i < OTHER_LOBS; i++) {
                conn.keepSeqReader(new ByteArrayInputStream(new byte[0]));
            }
        }
        assertEquals("ghijklmn", window.get());
    }

    @Test
    public void aServerLostWhileReadingOnInAutoCommitIsNoError() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);

        Blob blob = blobReadToItsSixthByte(conn, socket);
        socket.refuseNextRequest(ER_TM_SERVER_DOWN_UNILATERALLY_ABORTED, "server down");
        socket.thenReply(RELEASE_REPLY);
        socket.thenReply(readOpenReply(new byte[] {6, 7, 8, 9}));
        assertArrayEquals(new byte[] {6, 7, 8}, blob.getBytes(7, 3));

        Clob clob = clobReadToItsSixthCharacter(conn, socket);
        socket.refuseNextRequest(ER_TM_SERVER_DOWN_UNILATERALLY_ABORTED, "server down");
        socket.thenReply(RELEASE_REPLY);
        socket.thenReply(readOpenReply(ascii("abcdefghijklmnopqrst")));
        assertEquals("ghijklmn", clob.getSubString(7, 8));
    }

    @Test
    public void aServerLostRightAfterAClobWindowInAutoCommitIsNoError() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Clob clob = clobReadToItsSixthCharacter(connection(socket), socket);

        socket.refuseNextRequest(ER_TM_SERVER_DOWN_UNILATERALLY_ABORTED, "server down");
        assertEquals("ghij", clob.getSubString(7, 4));
        socket.refuseNextRequest(ER_STREAM_NOT_OPEN, "the stream is not open");
        socket.thenReply(readOpenReply(ascii("klmnopqrst")));
        assertEquals("klmn", clob.getSubString(11, 4));
    }

    @Test
    public void aRollbackWhileReadingOnInABlobReachesTheCaller() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        conn.setAutoCommit(false);
        Blob blob = blobReadToItsSixthByte(conn, socket);

        socket.refuseNextRequest(ER_LK_UNILATERALLY_ABORTED, "rolled back");
        socket.thenReply(RELEASE_REPLY);
        socket.thenReply(readOpenReply(new byte[] {6, 7, 8, 9}));
        SQLException e = assertThrows(SQLException.class, () -> blob.getBytes(7, 3));
        assertEquals(ER_LK_UNILATERALLY_ABORTED, e.getErrorCode());
    }

    @Test
    public void aRollbackWhileReadingOnInAClobReachesTheCaller() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        conn.setAutoCommit(false);
        Clob clob = clobReadToItsSixthCharacter(conn, socket);

        socket.refuseNextRequest(ER_LK_UNILATERALLY_ABORTED, "rolled back");
        socket.thenReply(RELEASE_REPLY);
        socket.thenReply(readOpenReply(ascii("abcdefghijklmnopqrst")));
        SQLException e = assertThrows(SQLException.class, () -> clob.getSubString(7, 8));
        assertEquals(ER_LK_UNILATERALLY_ABORTED, e.getErrorCode());
    }

    /** The window is complete, but the read after it, to see if the value ends there, fails. */
    @Test
    public void aRollbackRightAfterAClobWindowReachesTheCaller() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        conn.setAutoCommit(false);
        Clob clob = clobReadToItsSixthCharacter(conn, socket);

        socket.refuseNextRequest(ER_LK_UNILATERALLY_ABORTED, "rolled back");
        socket.thenReply(RELEASE_REPLY);
        SQLException e = assertThrows(SQLException.class, () -> clob.getSubString(7, 4));
        assertEquals(ER_LK_UNILATERALLY_ABORTED, e.getErrorCode());
    }

    @Test
    public void aServerLostWhileReadingOnReachesTheCallerOutsideAutoCommit() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        conn.setAutoCommit(false);
        Blob blob = blobReadToItsSixthByte(conn, socket);

        socket.refuseNextRequest(ER_TM_SERVER_DOWN_UNILATERALLY_ABORTED, "server down");
        socket.thenReply(RELEASE_REPLY);
        socket.thenReply(readOpenReply(new byte[] {6, 7, 8, 9}));
        SQLException e = assertThrows(SQLException.class, () -> blob.getBytes(7, 3));
        assertEquals(ER_TM_SERVER_DOWN_UNILATERALLY_ABORTED, e.getErrorCode());
    }

    @Test
    public void aTimeoutWhileReadingOnInABlobReachesTheCaller() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Blob blob = blobReadToItsSixthByte(connection(socket), socket);

        socket.stallNextReplyBody();
        SQLException e = assertThrows(SQLException.class, () -> blob.getBytes(7, 3));
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
    }

    @Test
    public void aTimeoutWhileReadingOnInAClobReachesTheCaller() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Clob clob = clobReadToItsSixthCharacter(connection(socket), socket);

        socket.stallNextReplyBody();
        SQLException e = assertThrows(SQLException.class, () -> clob.getSubString(7, 8));
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
    }

    @Test
    public void aTimeoutRightAfterAClobWindowReachesTheCaller() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Clob clob = clobReadToItsSixthCharacter(connection(socket), socket);

        socket.stallNextReplyBody();
        SQLException e = assertThrows(SQLException.class, () -> clob.getSubString(7, 4));
        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
    }

    @Test
    public void aClobWindowAlreadyReceivedOutlivesItsConnection() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        Clob clob = clobReadToItsSixthCharacter(conn, socket);

        conn.close();
        assertEquals("ghij", clob.getSubString(7, 4));
    }

    /** Reads two windows in a row: the driver keeps a download open only from the second one on. */
    private static Blob blobReadToItsSixthByte(CUBRIDConnection conn, StreamSocket socket)
            throws SQLException {
        Blob blob = storedBlob(conn);
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2}));
        blob.getBytes(1, 3);
        socket.replyNext(readOpenReply(new byte[] {3, 4, 5}, STILL_OPEN));
        blob.getBytes(4, 3);
        return blob;
    }

    /** As for the Blob, but the reader the driver keeps has "ghij" read ahead. */
    private static Clob clobReadToItsSixthCharacter(CUBRIDConnection conn, StreamSocket socket)
            throws SQLException {
        Clob clob = storedClob(conn, 20);
        socket.replyNext(readOpenReply(ascii("abcdefghij"), STILL_OPEN));
        socket.thenReply(RELEASE_REPLY);
        clob.getSubString(1, 3);
        socket.replyNext(readOpenReply(ascii("abcdefghij"), STILL_OPEN));
        clob.getSubString(4, 3);
        return clob;
    }

    private static CUBRIDOID oid(CUBRIDConnection conn) {
        return new CUBRIDOIDImpl(conn, new byte[8]);
    }

    private static Clob largeClob() throws SQLException {
        return new SerialClob(new char[LARGE_VALUE_LENGTH]);
    }

    private static void replyUpload(StreamSocket socket) {
        socket.replyNext(UPLOAD_INIT_REPLY);
        socket.thenReply(UPLOAD_DATA_REPLY);
        socket.thenReply(ByteBuffer.allocate(Long.BYTES).putLong(HANDLE).array());
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static CUBRIDConnection connection(StreamSocket socket) {
        return new CUBRIDConnection(socket, "jdbc:cubrid:test", "dba");
    }

    private static Blob storedBlob(CUBRIDConnection conn) throws SQLException {
        return new CUBRIDBlob(conn, 10, LOCATOR, null);
    }

    private static Clob storedClob(CUBRIDConnection conn, int length) throws SQLException {
        return new CUBRIDClob(conn, length, LOCATOR, "UTF-8", null);
    }

    private static byte[] readOpenReply(byte[] piece) {
        return readOpenReply(piece, UStream.FLAG_EOF | UStream.FLAG_RELEASED);
    }

    private static byte[] readOpenReply(byte[] piece, int flags) {
        return ByteBuffer.allocate(Long.BYTES + Integer.BYTES * 2 + piece.length)
                .putLong(HANDLE)
                .putInt(piece.length)
                .putInt(flags)
                .put(piece)
                .array();
    }

    private static byte[] readReply(byte[] piece) {
        return ByteBuffer.allocate(Integer.BYTES * 2 + piece.length)
                .putInt(piece.length)
                .putInt(UStream.FLAG_EOF | UStream.FLAG_RELEASED)
                .put(piece)
                .array();
    }

    private static byte[] startOffsetAndLocator(long startOffset) {
        return ByteBuffer.allocate(Long.BYTES + LOCATOR.length)
                .putLong(startOffset)
                .put(LOCATOR)
                .array();
    }

    private static boolean hasSent(StreamSocket socket, byte[] bytes) {
        String sent = new String(socket.sent(), StandardCharsets.ISO_8859_1);
        return sent.contains(new String(bytes, StandardCharsets.ISO_8859_1));
    }

    private static void readAll(Reader in) throws IOException {
        char[] buf = new char[READER_BUFFER_LENGTH];
        while (in.read(buf) > 0) {
            // only the end of the read matters
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        int got = in.read(buf);
        while (got > 0) {
            out.write(buf, 0, got);
            got = in.read(buf);
        }
        return out.toByteArray();
    }
}
