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

/**
 * A socket-less {@link UConnection} for LB tests. Only the protocol answers are faked, by a {@link
 * Node}; the core CUBRIDConnection above it and LB's use of it run unchanged, so a test sees core's
 * own closed checks, statement completion at commit, holdability and ownership.
 */
public class KitUConnection extends UConnection {

    /** The server side of one broker endpoint. */
    public interface Node {
        String host();

        int port();

        /**
         * One request on {@code c}. Returns 0, or the core error code it fails with; a failure that
         * loses the socket also calls {@link #lose()} on {@code c}.
         */
        int request(KitUConnection c, String what);
    }

    private static final java.util.concurrent.atomic.AtomicLong SESSIONS =
            new java.util.concurrent.atomic.AtomicLong();

    private final Node node;
    private byte[] sessionId;
    private boolean needReconnection;
    private boolean socketLost;
    private boolean autoCommit = true;
    private boolean active;
    private int isolation = CUBRIDIsolationLevel.TRAN_READ_COMMITTED;
    private int casChangeMode = 1; // a CAS starts at CAS_CHANGE_MODE_AUTO
    private int networkTimeout;

    public KitUConnection(final Node node) {
        this.node = node;
        this.sessionId = newSessionId();
        errorHandler = new UError(this);
    }

    private static byte[] newSessionId() {
        return java.nio.ByteBuffer.allocate(8).putLong(SESSIONS.incrementAndGet()).array();
    }

    /** A core error with {@code code}, as core reports one. */
    public static UError error(final int code) {
        final UError e = new UError((UConnection) null);
        e.setErrorCode(code);
        return e;
    }

    public Node node() {
        return node;
    }

    /**
     * The socket is lost under a request, as an IOException leaves core's: a request on it fails
     * with -21003 until core closes it ({@link #dropSocket}). The CAS info, and the transaction it
     * reported, stay as the last reply left them (UConnection.exchange).
     */
    public void loseSocket() {
        socketLost = true;
    }

    /**
     * Core's clientSocketClose(): the connection stays open and the next request reconnects, in a
     * new server session, which has no transaction.
     */
    public void dropSocket() {
        needReconnection = true;
        socketLost = false;
    }

    /** A network timeout: core closes the connection for good. */
    public void lose() {
        isClosed = true;
        active = false;
    }

    /** Whether the server holds an open transaction for this connection. */
    public void setActive(final boolean open) {
        active = open;
    }

    /** One request; the error, if any, becomes this connection's recent error. */
    public int send(final String what) {
        errorHandler = new UError(this);
        if (needReconnection) {
            final int refused = node.request(this, "RECONNECT");
            if (refused != 0) {
                errorHandler.setErrorCode(refused);
                return refused;
            }
            needReconnection = false;
            sessionId = newSessionId();
            active = false;
        } else if (socketLost) {
            errorHandler.setErrorCode(UErrorCode.ER_COMMUNICATION);
            return UErrorCode.ER_COMMUNICATION; // it never reaches the broker
        }
        final int code = node.request(this, what);
        if (code != 0) {
            errorHandler.setErrorCode(code);
        }
        return code;
    }

    /**
     * A request core sends again in the same call when the socket was lost outside a transaction,
     * as UStatement.execute and UConnection.prepare do: core closes the socket and reconnects, so a
     * broker that is gone fails it with -21013. Inside a transaction the loss is the answer.
     *
     * @param what the request
     * @return 0, or the core error code
     */
    public int sendAsCoreRetries(final String what) {
        final boolean firstInTransaction = !active;
        final int code = send(what);
        if (code == 0
                || !ReconnectPolicy.isErrorToReconnect(code)
                || active && !firstInTransaction) {
            return code;
        }
        dropSocket(); // a CUBRID broker does not reconnect when the server is down
        return send(what);
    }

    /**
     * Core's: nothing while a reconnect is pending; a request on a lost socket fails a commit, and
     * closes the socket. A rollback reports no failure, as core clears it.
     */
    @Override
    public void endTransaction(final boolean commit) {
        errorHandler = new UError(this);
        if (needReconnection || !active) {
            return; // core sends nothing for a CAS with no transaction open
        }
        if (send(commit ? "COMMIT" : "ROLLBACK") != 0) {
            dropSocket();
            if (!commit) {
                errorHandler = new UError(this);
            }
        }
        active = false;
    }

    @Override
    protected void closeInternal() {
        isClosed = true;
    }

    @Override
    public synchronized void close() {
        if (!isClosed) {
            node.request(this, "CLOSE");
            isClosed = true;
        }
    }

    @Override
    public void setAutoCommit(final boolean on) {
        autoCommit = on;
    }

    @Override
    public boolean getAutoCommit() {
        return autoCommit;
    }

    @Override
    public UError getRecentError() {
        return errorHandler;
    }

    @Override
    public boolean isClosed() {
        return isClosed;
    }

    @Override
    public boolean isValid(final int timeout) {
        return !isClosed && send("CHECK_CAS") == 0;
    }

    @Override
    public synchronized void setIsolationLevel(final int level) {
        if (send("SET_ISOLATION " + level) == 0) {
            isolation = level;
        }
    }

    @Override
    public synchronized int getIsolationLevel() {
        return isolation;
    }

    @Override
    public synchronized void setLockTimeout(final int timeout) {
        send("SET_LOCK_TIMEOUT " + timeout);
    }

    /** The mode a CAS answers with: the one it had (cas_execute.c ux_set_cas_change_mode). */
    @Override
    public synchronized int setCASChangeMode(final int mode) {
        if (send("SET_CAS_CHANGE_MODE " + mode) != 0) {
            return 0;
        }
        final int previous = casChangeMode;
        casChangeMode = mode;
        return previous;
    }

    @Override
    public void setCharset(final String name) {}

    @Override
    public void setNetworkTimeout(final int milliseconds) {
        networkTimeout = milliseconds;
    }

    @Override
    public int getNetworkTimeout() {
        return networkTimeout;
    }

    @Override
    public String getCasIp() {
        return node.host();
    }

    @Override
    public int getCasPort() {
        return node.port();
    }

    @Override
    public int getCasProcessId() {
        return 1;
    }

    @Override
    public int getCasId() {
        return 1;
    }

    @Override
    public byte[] getSessionId() {
        return sessionId.clone();
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public byte getCASInfoStatus() {
        return active ? CAS_INFO_STATUS_ACTIVE : CAS_INFO_STATUS_INACTIVE;
    }

    @Override
    public boolean supportHoldableResult() {
        return true;
    }

    @Override
    public boolean brokerInfoStatementPooling() {
        return true;
    }

    @Override
    public int getPrepStmtCacheSize() {
        return 1;
    }

    @Override
    public boolean isPrepStmtCache(final String sql) {
        return false;
    }

    @Override
    public boolean isConnectedToProxy() {
        return false;
    }

    @Override
    public boolean isConnectedToGateway() {
        return false;
    }

    @Override
    public boolean isConnectedToCubrid() {
        return true;
    }

    @Override
    public int getQueryTimeout() {
        return 0;
    }

    @Override
    public int getShardId() {
        return 0;
    }

    @Override
    public boolean getLogSlowQuery() {
        return false;
    }

    @Override
    public void setBeginTime() {}

    @Override
    public synchronized void turnOnAutoCommitBySelf() {}

    @Override
    public synchronized boolean supportSchema() {
        return false;
    }

    @Override
    public int brokerProtocolVersion() {
        return PROTOCOL_V13;
    }

    @Override
    public void logException(final Throwable t) {}

    @Override
    public synchronized void savepoint(final byte mode, final String name) {
        send("SAVEPOINT " + mode + " " + name);
    }

    /** A LOB request is one kit request; the CAS keeps its transaction open, in autocommit too. */
    @Override
    public synchronized byte[] lobNew(final int lobType) {
        if (closedForLob() || send("LOB_NEW") != 0) {
            return null;
        }
        active = true;
        final byte[] locator = "kitlob\0".getBytes();
        return java.nio.ByteBuffer.allocate(16 + locator.length)
                .putInt(lobType)
                .putLong(0L)
                .putInt(locator.length)
                .put(locator)
                .array();
    }

    @Override
    public synchronized int lobWrite(
            final byte[] handle,
            final long offset,
            final byte[] buf,
            final int start,
            final int len) {
        return closedForLob() || send("LOB_WRITE") != 0 ? -1 : len;
    }

    @Override
    public synchronized int lobRead(
            final byte[] handle,
            final long offset,
            final byte[] buf,
            final int start,
            final int len) {
        if (closedForLob() || send("LOB_READ") != 0) {
            return -1;
        }
        final long size = java.nio.ByteBuffer.wrap(handle, 4, 8).getLong(); // core keeps it there
        return (int) Math.max(0L, Math.min(len, size - offset));
    }

    private boolean closedForLob() {
        if (!isClosed) {
            return false;
        }
        errorHandler = new UError(this);
        errorHandler.setErrorCode(UErrorCode.ER_IS_CLOSED);
        return true;
    }
}
