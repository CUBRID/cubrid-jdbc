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

/**
 * Title: CUBRID Java Client Interface
 *
 * <p>Description: CUBRID Java Client Interface
 *
 * <p>
 *
 * @version 2.0
 */
package cubrid.jdbc.jci;

import cubrid.jdbc.driver.CUBRIDDriver;
import cubrid.jdbc.driver.CUBRIDException;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.driver.CUBRIDJdbcInfoTable;
import cubrid.jdbc.net.BrokerHandler;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.security.KeyStore;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.StringTokenizer;

public class UClientSideConnection extends UConnection {

    /* the server's error for a request that a stream open on this connection does not admit */
    private static final int ER_STREAM_INVALID_USE = -1220;

    private ArrayList<String> altHosts = null;
    private int connectedHostId = 0;

    private long lastFailureTime = 0;

    public UClientSideConnection(
            String ip, int port, String dbname, String user, String passwd, String url)
            throws CUBRIDException {
        if (ip != null) {
            casIp = ip;
        }
        casPort = port;
        if (dbname != null) {
            this.dbname = dbname;
        }
        if (user != null) {
            this.user = user;
        }
        if (passwd != null) {
            this.passwd = passwd;
        }
        this.url = url;
        update_executed = false;

        needReconnection = true;
        errorHandler = new UError(this);
    }

    public UClientSideConnection(
            ArrayList<String> altHostList, String dbname, String user, String passwd, String url)
            throws CUBRIDException {
        setAltHosts(altHostList);
        if (dbname != null) {
            this.dbname = dbname;
        }
        if (user != null) {
            this.user = user;
        }
        if (passwd != null) {
            this.passwd = passwd;
        }
        this.url = url;
        update_executed = false;

        needReconnection = true;
        errorHandler = new UError(this);
    }

    public void tryConnect() throws CUBRIDException {
        /* Resolve the trust anchors here: an unreadable sslca/trustStore is a configuration error
         * and reaches the application as invalid_url only from this method. The connect paths below
         * can report jci codes only, and ConnectionProperties keeps the result, so this reads the
         * file once per connection. */
        connectionProperties.getTrustStore();
        try {
            if (connectionProperties.getUseLazyConnection()) {
                needReconnection = true;
                return;
            }
            setBeginTime();
            /* Not checkReconnect(): getConnection keeps request_timeout for a login timeout. */
            reconnectIfNeeded();
            endTransaction(true);
            if (isClosed) {
                throw new CUBRIDException(errorHandler);
            }
        } catch (UJciException e) {
            clientSocketClose();
            e.toUError(errorHandler);
            throw new CUBRIDException(errorHandler, e);
        } catch (IOException e) {
            clientSocketClose();
            if (e instanceof SocketTimeoutException) {
                throw new CUBRIDException(CUBRIDJDBCErrorCode.request_timeout, e);
            }
            throw new CUBRIDException(CUBRIDJDBCErrorCode.ioexception_in_stream, e);
        }
    }

    public void setAltHosts(ArrayList<String> altHostList) throws CUBRIDException {
        if (altHostList.size() < 1) {
            throw new CUBRIDException(UErrorCode.ER_INVALID_ARGUMENT);
        }

        this.altHosts = altHostList;

        String hostPort = altHosts.get(0);
        int pos = hostPort.indexOf(':');
        if (pos < 0) {
            casIp = hostPort.substring(0);
        } else {
            casIp = hostPort.substring(0, pos);
        }
        if (pos > 0) {
            casPort = Integer.valueOf(hostPort.substring(pos + 1)).intValue();
        } else {
            casPort = CUBRIDDriver.default_port;
        }
    }

    @Override
    public synchronized void setAutoCommit(boolean autoCommit) {
        if (lastAutoCommit != autoCommit) {
            lastAutoCommit = autoCommit;
        }

        /*
         * errorHandler = new UError(); if (isClosed == true){
         * errorHandler.setErrorCode(UErrorCode.ER_IS_CLOSED); return; } try{
         * checkReconnect(); if (errorHandler.getErrorCode() !=
         * UErrorCode.ER_NO_ERROR) return; outBuffer.newRequest(out,
         * UFunctionCode.SET_DB_PARAMETER);
         * outBuffer.addInt(DB_PARAM_AUTO_COMMIT); outBuffer.addInt(autoCommit ?
         * 1 : 0 ); UInputBuffer inBuffer; inBuffer = send_recv_msg();
         * lastAutoCommit = autoCommit; }catch(UJciException e){
         * e.toUError(errorHandler); }catch(IOException e){
         * errorHandler.setErrorCode(UErrorCode.ER_COMMUNICATION); }
         */
    }

    @Override
    public boolean getAutoCommit() {
        return lastAutoCommit;
    }

    @Override
    protected void checkReconnect() throws IOException, UJciException {
        /* A timed-out reconnect closes only its new socket; the next request connects again. */
        try {
            reconnectIfNeeded();
        } catch (SocketTimeoutException e) {
            clientSocketClose();
            throw createTimeoutException(e);
        } catch (UJciException e) {
            if (e.getJciError() == UErrorCode.ER_TIMEOUT) {
                clientSocketClose();
            }
            throw e;
        }
    }

    private void reconnectIfNeeded() throws IOException, UJciException {
        super.checkReconnect();

        if (getCASInfoStatus() == CAS_INFO_STATUS_INACTIVE && check_cas() == false) {
            /* A network timeout or abort() closed the connection; do not reconnect. */
            if (isClosed) {
                throw createJciException(
                        aborted ? UErrorCode.ER_IS_CLOSED : UErrorCode.ER_NETWORK_TIMEOUT);
            }
            clientSocketClose();
        }

        if (needReconnection == true) {
            try {
                reconnect();
            } catch (IOException | UJciException e) {
                if (aborted) {
                    throw createJciException(UErrorCode.ER_IS_CLOSED);
                }
                throw e;
            }
            if (UJCIUtil.isSendAppInfo()) {
                sendAppInfo();
            }
        }
    }

    private void sendAppInfo() {
        String msg;
        msg = CUBRIDJdbcInfoTable.getValue();
        if (msg == null) return;
        check_cas(msg);
    }

    private void reconnect() throws IOException, UJciException {
        if (altHosts == null) {
            reconnectWorker(getLoginEndTimestamp(getBeginTime()));
        } else {
            int retry = 0;
            Throwable lastFailure = null;
            UUnreachableHostList unreachableHosts = UUnreachableHostList.getInstance();
            unreachableHosts.setSslConfig(connectionProperties.getSslMode(), sslTrustStore());

            do {
                for (int hostId = 0; hostId < altHosts.size(); hostId++) {
                    if (aborted) {
                        throw createJciException(UErrorCode.ER_IS_CLOSED);
                    }
                    /*
                     * if all hosts turn out to be unreachable, ignore host
                     * reachability and try one more time
                     */
                    if (!unreachableHosts.contains(altHosts.get(hostId)) || retry == 1) {
                        try {
                            setActiveHost(hostId);
                            reconnectWorker(getLoginEndTimestamp(System.currentTimeMillis()));
                            connectedHostId = hostId;

                            unreachableHosts.remove(altHosts.get(hostId));

                            return; // success to connect
                        } catch (IOException e) {
                            logException(e);
                            throw e;
                        } catch (UJciException e) {
                            logException(e);
                            int errno = e.getJciError();
                            if (errno == UErrorCode.ER_COMMUNICATION
                                    || errno == UErrorCode.ER_CONNECTION
                                    || errno == UErrorCode.ER_TIMEOUT
                                    || errno == UErrorCode.CAS_ER_FREE_SERVER) {
                                unreachableHosts.add(altHosts.get(hostId));
                                if (e.getCause() != null) {
                                    lastFailure = e.getCause();
                                }
                            } else {
                                throw e;
                            }
                        }
                    }
                    lastFailureTime = System.currentTimeMillis() / 1000;
                }
                retry++;
            } while (retry < 2);
            // failed to connect to neither hosts
            throw createJciException(UErrorCode.ER_CONNECTION, lastFailure);
        }
    }

    private long getLoginEndTimestamp(long timestamp) {
        int timeout = connectionProperties.getConnectTimeout();
        if (timeout <= 0) {
            return 0;
        }

        return timestamp + (timeout * 1000);
    }

    /**
     * The anchors resolved by {@link #tryConnect()}. Re-asking is cheap - the result is kept on the
     * properties - and a configuration error that somehow reaches here must still stop the connect
     * rather than fall back to the JVM default store.
     */
    private KeyStore sslTrustStore() throws UJciException {
        try {
            return connectionProperties.getTrustStore();
        } catch (SQLException e) {
            throw new UJciException(UErrorCode.ER_CONNECTION, e);
        }
    }

    private void reconnectWorker(long endTimestamp) throws IOException, UJciException {
        if (UJCIUtil.isConsoleDebug()) {
            CUBRIDDriver.printDebug(String.format("Try Connect (%s,%d)", casIp, casPort));
        }

        int timeout = connectionProperties.getConnectTimeout() * 1000;
        client =
                BrokerHandler.connectBroker(
                        casIp,
                        casPort,
                        connectionProperties.getSslMode(),
                        sslTrustStore(),
                        getTimeout(endTimestamp, timeout));
        if (aborted) {
            clientSocketClose();
            throw createJciException(UErrorCode.ER_IS_CLOSED);
        }
        output = new DataOutputStream(client.getOutputStream());
        connectDB(getTimeout(endTimestamp, timeout));

        input =
                new UTimedDataInputStream(
                        client.getInputStream(), casIp, casPort, casProcessId, sessionId, timeout);

        client.setTcpNoDelay(true);
        client.setSoTimeout(socketTimeout(getNetworkTimeout()));
        needReconnection = false;
        isClosed = false;
        /* After isClosed = false, not before: then either this sees aborted, or abort() sees the
         * new client and closes it. */
        if (aborted) {
            clientSocketClose();
            isClosed = true;
            throw createJciException(UErrorCode.ER_IS_CLOSED);
        }

        int isolationLevel = currentIsolationLevel();
        if (isolationLevel != CUBRIDIsolationLevel.TRAN_UNKNOWN_ISOLATION)
            setIsolationLevel(isolationLevel);

        int lockTimeout = getLockTimeout();
        if (lockTimeout != LOCK_TIMEOUT_NOT_USED) setLockTimeout(lockTimeout);
        /*
         * if(!lastAutoCommit) setAutoCommit(lastAutoCommit);
         */
    }

    private int getTimeout(long endTimestamp, int timeout) throws UJciException {
        if (endTimestamp == 0) {
            return timeout;
        }

        long diff = endTimestamp - System.currentTimeMillis();
        if (diff <= 0) {
            throw new UJciException(UErrorCode.ER_TIMEOUT);
        }
        if (diff < timeout) {
            return (int) diff;
        }

        return timeout;
    }

    @Override
    public synchronized void endTransaction(boolean type) {
        errorHandler = new UError(this);

        if (isClosed == true) {
            errorHandler.setErrorCode(UErrorCode.ER_IS_CLOSED);
            return;
        }

        if (needReconnection == true) return;

        try {
            if (client != null && getCASInfoStatus() != CAS_INFO_STATUS_INACTIVE) {
                setBeginTime();
                checkReconnect();
                if (errorHandler.getErrorCode() != UErrorCode.ER_NO_ERROR) return;

                if (getCASInfoStatus() == CAS_INFO_STATUS_ACTIVE) {
                    if (UJCIUtil.isConsoleDebug()) {
                        if (!getAutoCommit() || getAutoCommitBySelf() || type == false) {
                            // this is ok;
                        } else {
                            // we need check
                            throw new Exception("Check It Out!");
                        }
                    }
                    outBuffer.newRequest(output, UFunctionCode.END_TRANSACTION);
                    outBuffer.addByte((type == true) ? END_TRAN_COMMIT : END_TRAN_ROLLBACK);

                    send_recv_msg();
                    if (getAutoCommit()) {
                        turnOffAutoCommitBySelf();
                    }
                }
            }
        } catch (UJciException e) {
            logException(e);
            e.toUError(errorHandler);
        } catch (IOException e) {
            logException(e);
            errorHandler.setErrorCode(UErrorCode.ER_COMMUNICATION, e);
        } catch (Exception e) {
            logException(e);
            errorHandler.setErrorMessage(UErrorCode.ER_UNKNOWN, e.getMessage(), e);
        }

        /*
         * if (transactionList == null || transactionList.size() == 0)
         * errorHandler.clear();
         */

        boolean keepConnection = true;
        long currentTime = System.currentTimeMillis() / 1000;
        int reconnectTime = connectionProperties.getReconnectTime();
        UUnreachableHostList unreachableHosts = UUnreachableHostList.getInstance();

        if (connectedHostId > 0
                && lastFailureTime != 0
                && reconnectTime > 0
                && currentTime - lastFailureTime > reconnectTime) {
            if (!unreachableHosts.contains(altHosts.get(0))) {
                keepConnection = false;
                lastFailureTime = 0;
            }
        }

        /* A COMMIT inside an open stream: the CAS rolled back and answered, and is still there. */
        boolean refusedByStream =
                errorHandler.getErrorCode() == UErrorCode.ER_DBMS
                        && errorHandler.getJdbcErrorCode() == ER_STREAM_INVALID_USE;

        if ((errorHandler.getErrorCode() != UErrorCode.ER_NO_ERROR && !refusedByStream)
                || keepConnection == false) // jci 3.0
        {
            if (type == false) {
                errorHandler.clear();
            }

            clientSocketClose();
            needReconnection = true;
        }

        casInfo[CAS_INFO_STATUS] = CAS_INFO_STATUS_INACTIVE;
        update_executed = false;
    }

    private void connectDB(int timeout) throws IOException, UJciException {
        UTimedDataInputStream is =
                new UTimedDataInputStream(client.getInputStream(), casIp, casPort, timeout);
        DataOutputStream os = new DataOutputStream(client.getOutputStream());

        // send database information
        os.write(dbInfo);

        // receive header
        int dataLength = is.readInt();
        casInfo = new byte[CAS_INFO_SIZE];
        is.readFully(casInfo);
        if (dataLength < 0) {
            throw new UJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        // receive data
        int response = is.readInt();
        if (response < 0) {
            int code = is.readInt();
            // the error greater than -10000 with CAS_ERROR_INDICATOR is sent by old broker
            // -1018 (CAS_ER_NOT_AUTHORIZED_CLIENT) is especial case
            if ((response == UErrorCode.CAS_ERROR_INDICATOR && code > -10000) || code == -1018) {
                code -= 9000;
            }
            byte msg[] = new byte[dataLength - 8];
            is.readFully(msg);
            throw new UJciException(
                    UErrorCode.ER_DBMS,
                    response,
                    code,
                    new String(msg, 0, Math.max(msg.length - 1, 0)));
        }

        casProcessId = response;
        if (brokerInfo == null) {
            brokerInfo = new byte[BROKER_INFO_SIZE];
        }
        is.readFully(brokerInfo);

        /* synchronize with broker_info */
        byte version = brokerInfo[BROKER_INFO_PROTO_VERSION];
        protocolVersion = (int) version & CAS_PROTO_VER_MASK;

        /* The driver only supports servers using PROTOCOL_V8 or later. */
        if (protocolVersion < PROTOCOL_V8) {
            throw new UJciException(UErrorCode.ER_NOT_SUPPORTED_PROTOCOL);
        }

        casId = is.readInt();

        is.readFully(sessionId);

        setIsolationLevelMin(CUBRIDIsolationLevel.TRAN_READ_COMMITTED);
        setIsolationLevelMax(CUBRIDIsolationLevel.TRAN_SERIALIZABLE);
    }

    private boolean setActiveHost(int hostId) throws UJciException {
        if (hostId >= altHosts.size()) return false;

        String info = altHosts.get(hostId);
        setConnectInfo(info);
        return true;
    }

    private void setConnectInfo(String info) throws UJciException {
        StringTokenizer st = splitHostPort(info);
        casIp = st.nextToken();
        casPort = Integer.valueOf(st.nextToken()).intValue();
    }

    /** An altHosts entry split into its host and port tokens. */
    private StringTokenizer splitHostPort(String hostPort) throws UJciException {
        StringTokenizer st = new StringTokenizer(hostPort, ":");
        if (st.countTokens() != 2) {
            throw createJciException(UErrorCode.ER_CONNECTION);
        }
        return st;
    }

    /**
     * Before the first connect there is no CAS to ask about, so this asks whether the broker that
     * the first request would reach answers a PING. Each host is tried once, in the order that
     * {@link #reconnect()} first tries them, and the time left is shared among the hosts not yet
     * tried.
     */
    @Override
    public boolean isValid(int timeout) throws SQLException {
        if (brokerInfo != null) {
            return super.isValid(timeout);
        }

        List<String> hosts = (altHosts == null) ? null : altHostsInFirstTryOrder();
        int hostCount = (hosts == null) ? 1 : hosts.size();
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout : 0;
        int connectTimeout = connectionProperties.getConnectTimeout() * 1000;
        for (int i = 0; i < hostCount; i++) {
            int hostTimeout = connectTimeout;
            if (deadline != 0) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return false;
                }
                long share = Math.max(1, left / (hostCount - i));
                hostTimeout = (int) (connectTimeout > 0 ? Math.min(share, connectTimeout) : share);
            }
            try {
                int reply =
                        (hosts == null)
                                ? BrokerHandler.pingBroker(casIp, casPort, hostTimeout)
                                : pingAltHost(hosts.get(i), hostTimeout);
                return reply == 0;
            } catch (IOException | UJciException | IllegalArgumentException e) {
                logException(e);
            }
        }
        return false;
    }

    /**
     * The altHosts {@link #reconnect()} tries first, then those it tries only when all have failed.
     */
    private List<String> altHostsInFirstTryOrder() {
        UUnreachableHostList unreachableHosts = UUnreachableHostList.getInstance();
        List<String> hosts = new ArrayList<>();
        List<String> unreachable = new ArrayList<>();
        for (String host : altHosts) {
            if (unreachableHosts.contains(host)) {
                unreachable.add(host);
            } else {
                hosts.add(host);
            }
        }
        hosts.addAll(unreachable);
        return hosts;
    }

    private int pingAltHost(String hostPort, int timeout) throws IOException, UJciException {
        StringTokenizer st = splitHostPort(hostPort);
        return BrokerHandler.pingBroker(st.nextToken(), Integer.parseInt(st.nextToken()), timeout);
    }

    @Override
    protected void closeInternal() {
        // jci 3.0
        if (client != null) {
            disconnect();
            clientSocketClose();
        }

        isClosed = true;
        /*
         * jci 2.x if (transactionList != null && transactionList.size() > 0)
         * endTransaction(false);
         */

        // System.gc();
        // UJCIManager.deleteInList(this);
    }
}
