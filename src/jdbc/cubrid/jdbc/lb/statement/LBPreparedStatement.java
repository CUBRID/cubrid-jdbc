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

package cubrid.jdbc.lb.statement;

import cubrid.jdbc.driver.CUBRIDPreparedStatement;
import cubrid.jdbc.jci.UBatchResult;
import cubrid.jdbc.jci.UStatementCacheData;
import cubrid.jdbc.lb.LbExceptions;
import cubrid.jdbc.lb.LoadBalanceConnection;
import cubrid.jdbc.lb.failover.ExecuteFailoverHandler;
import cubrid.jdbc.lb.failover.ExecuteFailoverHandler.LegFailure;
import cubrid.jdbc.lb.failover.ExecuteFailoverHandler.SqlExecution;
import cubrid.jdbc.lb.route.RoutedSql;
import cubrid.jdbc.lb.route.Router.RouteDecision;
import cubrid.jdbc.lb.route.Router.RouteTarget;
import cubrid.jdbc.lb.sql.SessionSetStatement;
import cubrid.jdbc.lb.sql.SqlClassifier;
import cubrid.jdbc.lb.sql.SqlFacts;
import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDTimestamptz;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.BatchUpdateException;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.NClob;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * Logical PreparedStatement. Holds the SQL text and delegates to a physical PreparedStatement
 * chosen by the Router at execute time, preparing lazily on the bound endpoint.
 *
 * <p>The route target, the hint and the SQL classification are computed once at construction
 * ({@code SqlCaches}) so the execute path only combines them with the session state.
 */
public class LBPreparedStatement extends CUBRIDPreparedStatement {
    /**
     * The {@code Statement}-level half of this prepared statement.
     *
     * <p>{@code (CUBRIDPreparedStatement) ps} must work unmodified, so this class extends {@code
     * CUBRIDPreparedStatement}, and Java then forbids also extending {@link LBStatement}. The
     * shared load-balancing logic therefore arrives by composition. Being in the same package, this
     * class still reaches {@code LBStatement}'s protected hooks unchanged.
     */
    private final LBStatement statementDelegate;

    private final String sql;
    private final LoadBalanceConnection ownerConn;
    // What core's prepare reports in hasResultSet(); core keeps it after close, so this does too.
    private boolean firstResultType;
    private final ParameterBinder parameterBinder;
    // A login or a lock timeout given its values with ?: the other legs run it with them.
    private final boolean valuesGoToOtherLegs;
    private final List<ParameterBinder> batchedBinders = new ArrayList<ParameterBinder>();
    private PhysicalPsProvider phyPsProvider = new UnsupportedPsProvider();
    private final SqlCaches sqlCaches;

    public LBPreparedStatement(LoadBalanceConnection lbConnection, String sql) throws SQLException {
        this(lbConnection, sql, new LBStatement(lbConnection));
    }

    public LBPreparedStatement(
            LoadBalanceConnection lbConnection,
            String sql,
            int resultSetType,
            int resultSetConcurrency)
            throws SQLException {
        this(lbConnection, sql, new LBStatement(lbConnection, resultSetType, resultSetConcurrency));
    }

    public LBPreparedStatement(
            LoadBalanceConnection lbConnection,
            String sql,
            int resultSetType,
            int resultSetConcurrency,
            int resultSetHoldability)
            throws SQLException {
        this(
                lbConnection,
                sql,
                new LBStatement(
                        lbConnection, resultSetType, resultSetConcurrency, resultSetHoldability));
    }

    /**
     * The one place the final fields are set; the public constructors differ only in how they build
     * the {@code Statement}-level delegate. The delegate is constructed as a {@code this(...)}
     * argument, so it is built before {@code super(lbConnection)} runs - safe because neither base
     * constructor touches the connection, they only read it.
     */
    private LBPreparedStatement(
            LoadBalanceConnection lbConnection, String sql, LBStatement statementDelegate) {
        super(lbConnection);
        this.statementDelegate = statementDelegate;
        statementDelegate.lockWith(this);
        this.sql = sql;
        this.ownerConn = lbConnection;
        this.parameterBinder =
                new ParameterBinder(
                        new ParameterBinder.BindCheck() {
                            public PreparedStatement statement() throws SQLException {
                                return bindCheckStatement();
                            }
                        },
                        this);
        this.sqlCaches = SqlCaches.compute(sql, lbConnection.sqlClassifier());
        this.valuesGoToOtherLegs = SqlFacts.of(sql).sessionSet().getBoundKey() != null;
        if (SessionSetStatement.changesCompilation(
                lbConnection.getSessionState().getReadPinReasons())) {
            statementDelegate.markPreparedUnderReadPin();
        }
    }

    String getSql() {
        return sql;
    }

    public void setPsProvider(PhysicalPsProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("PhysicalPsProvider must not be null");
        }
        this.phyPsProvider = provider;
    }

    public void prepareEagerly() throws SQLException {
        RouteTarget target = resolveRouteTarget();
        if (RouteTarget.TO_READ_ONLY == target) {
            prepareTolerantOfUnreachable(true);

            return;
        }

        // RW/UNKNOWN path: prepare on RW only to avoid replica schema lag failures.
        prepareTolerantOfUnreachable(false);
    }

    /**
     * The physical statement a setter or {@code addBatch()} is checked on. One closed under this
     * statement, as replacing its leg does, is prepared again here, once, on a leg already open
     * ({@link PhysicalPsProvider#prepareForBindCheck}): a setter changes no leg and dials no node,
     * but that prepare waits for a statement running on the leg or a dial of the connection's (spec
     * §15.5.14, r9 m12). A failure of that prepare is the execution's to report: the check waits
     * for it, as after a deferred prepare.
     */
    private PreparedStatement bindCheckStatement() throws SQLException {
        if (phyPsProvider.takeClosedBindCheck()) {
            try {
                phyPsProvider.prepareForBindCheck(
                        RouteTarget.TO_READ_ONLY == resolveRouteTarget(), sql);
                rememberPrepared(phyPsProvider.preparedForBindCheck());
            } catch (SQLException deferred) {
                // prepared again by the execution, through the failover path
            }
        }
        return phyPsProvider.preparedForBindCheck();
    }

    /**
     * Eager prepare runs outside {@link ExecuteFailoverHandler}, so if the bound endpoint is down
     * (e.g. the RO broker was stopped) it would throw here — before {@code executeQuery()} can fail
     * over. Swallow "host down" errors and let the first execute re-prepare through the failover
     * path; any other error still propagates as before.
     *
     * <p>Not while the write leg has an open transaction: core reconnects by itself only outside
     * one, and reports the failure inside one, in autocommit too (after an OID write, a CALL, a LOB
     * it created). The work in that transaction is lost, and the execution would otherwise run on
     * another node and say nothing.
     */
    private void prepareTolerantOfUnreachable(final boolean onReadLeg) throws SQLException {
        ownerConn.settleReadLegRollback(false);
        final boolean writeTxOpen = !onReadLeg && ownerConn.isRwTxReportedOpen();
        try {
            if (onReadLeg) {
                phyPsProvider.prepareOnBoundReadEndpoint(sql);
            } else {
                phyPsProvider.prepareOnWriteEndpoint(sql);
            }
            rememberPrepared(phyPsProvider.preparedForBindCheck());
        } catch (SQLException ex) {
            final LegFailure failure =
                    ExecuteFailoverHandler.classify(
                            ex,
                            onReadLeg ? ownerConn.boundReadLegTarget() : RouteTarget.TO_READ_WRITE,
                            ownerConn);
            // The read node stopped answering and its leg is closed: move it as a failed read
            // would and prepare there, so the execution does not dial the stopped node again.
            if (failure == LegFailure.READ_LEG_LOST) {
                ownerConn.settleReadLegRollback(false);
                try {
                    ownerConn.recoverReadLeg(ex);
                    phyPsProvider.prepareOnBoundReadEndpoint(sql);
                    rememberPrepared(phyPsProvider.preparedForBindCheck());
                } catch (SQLException deferred) {
                    // prepared again by the execution, through the failover path
                }
                return;
            }
            // A statement failure is core's to report, as its prepareStatement does; a broker
            // failure waits for the execution's failover.
            final boolean reported = writeTxOpen || failure == LegFailure.STATEMENT;
            ownerConn.settleReadLegRollback(reported);
            if (reported) {
                throw ex;
            }
            // Deferred: the bound endpoint is unreachable; execute-time failover will re-prepare.
        }
    }

    /* ===== execute =====*/
    public ResultSet executeQuery() throws SQLException {
        checkIsOpen();

        final RouteDecision route = resolveRoute();
        final RouteTarget target = route.getTarget();
        // Stamped with this prepared statement, not with statementDelegate: the delegate is an
        // implementation detail the application never received.
        return LBStatement.stampProducer(
                statementDelegate.executeWithFailover(
                        sql,
                        route,
                        LBStatement.FIRST_STATEMENT,
                        new SqlExecution<ResultSet>() {
                            public ResultSet run() throws SQLException {
                                PreparedStatement physicalStatement = physicalPsWithParams(target);
                                ResultSet result = physicalStatement.executeQuery();
                                statementDelegate.recordExec(physicalStatement, result, false);
                                return result;
                            }
                        }),
                this);
    }

    public int executeUpdate() throws SQLException {
        checkIsOpen();

        final RouteDecision route = resolveRoute();
        final RouteTarget target = route.getTarget();
        return statementDelegate
                .executeWithFailover(
                        sql,
                        route,
                        LBStatement.FIRST_STATEMENT,
                        new SqlExecution<Integer>() {
                            public Integer run() throws SQLException {
                                PreparedStatement physicalStatement = physicalPsWithParams(target);
                                int n = physicalStatement.executeUpdate();
                                statementDelegate.recordExec(physicalStatement, null, true);
                                return Integer.valueOf(n);
                            }
                        })
                .intValue();
    }

    public boolean execute() throws SQLException {
        checkIsOpen();

        final RouteDecision route = resolveRoute();
        final RouteTarget target = route.getTarget();
        return statementDelegate
                .executeWithFailover(
                        sql,
                        route,
                        LBStatement.ALL_STATEMENTS,
                        new SqlExecution<Boolean>() {
                            public Boolean run() throws SQLException {
                                PreparedStatement physicalStatement = physicalPsWithParams(target);
                                boolean hasResult = physicalStatement.execute();
                                ResultSet rs = hasResult ? physicalStatement.getResultSet() : null;
                                statementDelegate.recordExec(physicalStatement, rs, true);
                                return Boolean.valueOf(hasResult);
                            }
                        })
                .booleanValue();
    }

    /** Waits for a run of this statement, as core's: the row goes in the next batch (r9 m13). */
    public synchronized void addBatch() throws SQLException {
        checkIsOpen();
        checkAllBound();
        batchedBinders.add(parameterBinder.snapshot());
        // Core starts every batch row with no parameter bound.
        parameterBinder.clear();
    }

    /**
     * Core's {@code addBatch()} refuses a row with an unbound parameter. The row goes through the
     * prepared physical statement's own {@code addBatch()} for that answer and is dropped from it
     * again; {@code executeBatch()} rebuilds the physical batch anyway.
     */
    private void checkAllBound() throws SQLException {
        final PreparedStatement target = bindCheckStatement();
        if (target == null) {
            return;
        }
        target.clearParameters();
        parameterBinder.replay(target);
        target.addBatch();
        target.clearBatch();
    }

    /**
     * Core empties the batch once the server has answered it, failed rows included, and keeps it
     * when the request does not complete (a deadlock victim, a lost connection), so a second {@code
     * executeBatch()} sends it again. The rows are kept here on the same terms.
     */
    public int[] executeBatch() throws SQLException {
        synchronized (ownerConn) {
            synchronized (this) {
                return executeBatchLocked();
            }
        }
    }

    private int[] executeBatchLocked() throws SQLException {
        checkIsOpen();
        if (batchedBinders.isEmpty()) {
            return new int[0];
        }

        final int[] result;
        try {
            result =
                    statementDelegate.executeBatchWithFailover(
                            sql,
                            batchedBinders.size(),
                            new SqlExecution<int[]>() {
                                public int[] run() throws SQLException {
                                    return runBatchOn(
                                            physicalPsForTarget(RouteTarget.TO_READ_WRITE));
                                }
                            });
        } catch (BatchUpdateException answered) {
            batchedBinders.clear();
            throw answered;
        }
        batchedBinders.clear();

        return result;
    }

    private int[] runBatchOn(final PreparedStatement physicalStatement) throws SQLException {
        // The cached physical statement may still hold rows of an earlier attempt that failed.
        physicalStatement.clearBatch();

        for (int i = 0; i < batchedBinders.size(); i++) {
            physicalStatement.clearParameters();
            batchedBinders.get(i).replay(physicalStatement);
            physicalStatement.addBatch();
        }

        return physicalStatement.executeBatch();
    }

    /** Whether the first result is a result set, as the prepare on a leg found it. */
    @Override
    public boolean hasResultSet() {
        return firstResultType;
    }

    public synchronized void clearBatch() throws SQLException {
        checkIsOpen();
        batchedBinders.clear();
    }

    /* ===== metadata =====*/
    /**
     * Core answers from the columns its prepare returned and waits for no other statement; so does
     * this while the statement it prepared is open (r9 m12).
     *
     * <p>Otherwise metadata runs through the failover handler like an execute, because reaching it
     * means a physical prepare: an eager prepare that hit a dead broker was deferred (see {@link
     * #prepareTolerantOfUnreachable}), or its leg's replacement closed the statement. Unprotected,
     * it threw at the application while a sibling endpoint was alive. Retry is unconditionally safe
     * here - describing a statement has no side effect and consumes no parameter stream - so {@code
     * retrySafe} is {@code true}; a WRITE-target statement runs again only when connecting failed,
     * as the handler replays {@code TO_READ_WRITE} only then.
     */
    public ResultSetMetaData getMetaData() throws SQLException {
        checkIsOpen();

        final PreparedStatement prepared = phyPsProvider.preparedForBindCheck();
        if (prepared != null) {
            try {
                return prepared.getMetaData();
            } catch (SQLException e) {
                if (!prepared.isClosed()) {
                    throw e;
                }
            }
        }
        final RouteTarget target = resolveRouteTarget();

        return statementDelegate.commandWithFailover(
                "getMetaData",
                target,
                new SqlExecution<ResultSetMetaData>() {
                    public ResultSetMetaData run() throws SQLException {
                        // Both steps inside the callback: after a rebind the physical statement of
                        // the failed endpoint must not be the one described.
                        return physicalPsForMetadata(target).getMetaData();
                    }
                });
    }

    public ParameterMetaData getParameterMetaData() throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    /* ===== parameter setters (stored for delegation at execute time) =====*/
    public void setNull(int parameterIndex, int sqlType) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetNull(parameterIndex, sqlType);
    }

    public void setNull(int parameterIndex, int sqlType, String typeName) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetNull(parameterIndex, sqlType, typeName);
    }

    public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetBoolean(parameterIndex, x);
    }

    public void setByte(int parameterIndex, byte x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetByte(parameterIndex, x);
    }

    public void setShort(int parameterIndex, short x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetShort(parameterIndex, x);
    }

    public void setInt(int parameterIndex, int x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetInt(parameterIndex, x);
    }

    public void setLong(int parameterIndex, long x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetLong(parameterIndex, x);
    }

    public void setFloat(int parameterIndex, float x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetFloat(parameterIndex, x);
    }

    public void setDouble(int parameterIndex, double x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetDouble(parameterIndex, x);
    }

    public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetBigDecimal(parameterIndex, x);
    }

    public void setString(int parameterIndex, String x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetString(parameterIndex, x);
    }

    public void setBytes(int parameterIndex, byte[] x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetBytes(parameterIndex, x);
    }

    public void setDate(int parameterIndex, Date x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetDate(parameterIndex, x);
    }

    public void setDate(int parameterIndex, Date x, Calendar cal) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetDate(parameterIndex, x, cal);
    }

    public void setTime(int parameterIndex, Time x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetTime(parameterIndex, x);
    }

    public void setTime(int parameterIndex, Time x, Calendar cal) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetTime(parameterIndex, x, cal);
    }

    public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetTimestamp(parameterIndex, x);
    }

    public void setTimestamp(int parameterIndex, Timestamp x, Calendar cal) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetTimestamp(parameterIndex, x, cal);
    }

    public void setAsciiStream(int parameterIndex, InputStream x, int length) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetAsciiStream(parameterIndex, x, length);
    }

    public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setUnicodeStream(int parameterIndex, InputStream x, int length)
            throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetBinaryStream(parameterIndex, x, length);
    }

    public void setBinaryStream(int parameterIndex, InputStream x, long length)
            throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetObject(parameterIndex, x, targetSqlType);
    }

    public void setObject(int parameterIndex, Object x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetObject(parameterIndex, x);
    }

    public void setObject(int parameterIndex, Object x, int targetSqlType, int scaleOrLength)
            throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetObject(parameterIndex, x, targetSqlType, scaleOrLength);
    }

    public void setCharacterStream(int parameterIndex, Reader reader, int length)
            throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetCharacterStream(parameterIndex, reader, length);
    }

    public void setCharacterStream(int parameterIndex, Reader reader, long length)
            throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setCharacterStream(int parameterIndex, Reader reader) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setRef(int parameterIndex, Ref x) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setBlob(int parameterIndex, Blob x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetBlob(parameterIndex, x);
    }

    // Core writes the stream to a LOB that this connection's createBlob() makes, in the setter,
    // and binds that LOB through setBlob(int, Blob).
    public void setBlob(int parameterIndex, InputStream inputStream, long length)
            throws SQLException {
        super.setBlob(parameterIndex, inputStream, length);
    }

    public void setBlob(int parameterIndex, InputStream inputStream) throws SQLException {
        super.setBlob(parameterIndex, inputStream);
    }

    public void setClob(int parameterIndex, Clob x) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetClob(parameterIndex, x);
    }

    public void setClob(int parameterIndex, Reader reader, long length) throws SQLException {
        super.setClob(parameterIndex, reader, length);
    }

    public void setClob(int parameterIndex, Reader reader) throws SQLException {
        super.setClob(parameterIndex, reader);
    }

    public void setArray(int parameterIndex, Array x) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setURL(int parameterIndex, URL x) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setRowId(int parameterIndex, RowId x) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setNString(int parameterIndex, String value) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setNCharacterStream(int parameterIndex, Reader value, long length)
            throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setNCharacterStream(int parameterIndex, Reader value) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setNClob(int parameterIndex, NClob value) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setNClob(int parameterIndex, Reader reader, long length) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setNClob(int parameterIndex, Reader reader) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    public void setOID(final int parameterIndex, final CUBRIDOID value) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetOID(parameterIndex, value);
    }

    public void setCollection(final int parameterIndex, final Object[] value) throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetCollection(parameterIndex, value);
    }

    public void setTimestamptz(final int parameterIndex, final CUBRIDTimestamptz value)
            throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetTimestamptz(parameterIndex, value);
    }

    public void setTimestamptz(
            final int parameterIndex, final CUBRIDTimestamptz value, final Calendar cal)
            throws SQLException {
        checkIsOpen();
        parameterBinder.recordSetTimestamptz(parameterIndex, value, cal);
    }

    public void clearParameters() throws SQLException {
        checkIsOpen();
        parameterBinder.clear();
    }

    public CUBRIDOID executeInsert() throws SQLException {
        checkIsOpen();

        final RouteDecision route = resolveRoute();
        final RouteTarget target = route.getTarget();
        return statementDelegate.executeWithFailover(
                sql,
                route,
                LBStatement.FIRST_STATEMENT,
                new SqlExecution<CUBRIDOID>() {
                    public CUBRIDOID run() throws SQLException {
                        return invokeExecInsert(physicalPsWithParams(target));
                    }
                });
    }

    /**
     * Prepares this statement on RW if it has no physical statement there yet; see {@link
     * LoadBalanceConnection#beforeSessionSet}. One that cannot prepares at its first run on RW.
     */
    public void prepareOnWriteLeg() {
        try {
            if (!statementDelegate.isClosed()) {
                phyPsProvider.prepareOnWriteEndpoint(sql);
            }
        } catch (SQLException notNow) {
            // as before this existed
        }
    }

    /**
     * Prepares this statement on the read leg if it can run there and has no physical statement
     * there yet; see {@link LoadBalanceConnection#beforeSessionSet}. Not while a session change
     * that alters compilation pins reads: the read leg lacks it then, and every statement that can
     * run there was prepared there before the pin.
     */
    public void prepareOnReadLeg() {
        try {
            if (!statementDelegate.isClosed()
                    && !SessionSetStatement.changesCompilation(
                            ownerConn.getSessionState().getReadPinReasons())
                    && statementDelegate.mayRunOnReadLeg(sqlCaches.routed)) {
                phyPsProvider.prepareOnBoundReadEndpoint(sql);
            }
        } catch (SQLException notNow) {
            // as before this existed
        }
    }

    @Override
    public void close() throws SQLException {
        synchronized (ownerConn) {
            synchronized (this) {
                closeLocked();
            }
        }
    }

    private void closeLocked() throws SQLException {
        // Its own flag: isClosed() is also true once the connection is, before this ran.
        if (is_closed || ownerConn.isStatementCached(sql)) {
            return;
        }
        try {
            phyPsProvider.closePrepStmts();
        } finally {
            // Always close the Statement-level half so the closed flag is set even if closing the
            // physical prepared statements throws.
            try {
                statementDelegate.close();
            } finally {
                // The delegate untracks itself, and the connection tracked this prepared statement,
                // not the delegate - so untrack here too, or a closed PS stays in the connection's
                // open-statement set until the connection closes.
                ownerConn.untrackStatement(this);
                // Core's PreparedStatement checks read this flag. Core's close() itself would call
                // the refused setShardId.
                is_closed = true;
                // Core lets go of the values and the batch with its u_stmt.
                parameterBinder.clear();
                batchedBinders.clear();
            }
        }
    }

    /* ===== Statement-level surface: forwarded to the delegate =====*/

    /**
     * Everything below is the {@code Statement} half of this prepared statement. Extending {@code
     * CUBRIDPreparedStatement} costs the {@link LBStatement} inheritance that used to supply these,
     * so each one forwards to {@link #statementDelegate}. The bodies are one line on purpose: the
     * behaviour lives in {@code LBStatement} and must not fork. A missing forwarder would fall
     * through to {@code CUBRIDStatement}, which dereferences a null {@code u_stmt}; {@code
     * LBStatementCastTest} fails the build if one is left out.
     */
    // Core runs the Statement forms that take SQL on a PreparedStatement, replacing what it
    // prepared. Here that SQL runs as a statement of its own and the prepared one stays.
    @Override
    public ResultSet executeQuery(final String sql) throws SQLException {
        return LBStatement.stampProducer(statementDelegate.executeQuery(sql), this);
    }

    @Override
    public int executeUpdate(final String sql) throws SQLException {
        return statementDelegate.executeUpdate(sql);
    }

    @Override
    public int executeUpdate(final String sql, final int autoGeneratedKeys) throws SQLException {
        return statementDelegate.executeUpdate(sql, autoGeneratedKeys);
    }

    @Override
    public int executeUpdate(final String sql, final int[] columnIndexes) throws SQLException {
        return statementDelegate.executeUpdate(sql, columnIndexes);
    }

    @Override
    public int executeUpdate(final String sql, final String[] columnNames) throws SQLException {
        return statementDelegate.executeUpdate(sql, columnNames);
    }

    @Override
    public boolean execute(final String sql) throws SQLException {
        return statementDelegate.execute(sql);
    }

    @Override
    public boolean execute(final String sql, final int autoGeneratedKeys) throws SQLException {
        return statementDelegate.execute(sql, autoGeneratedKeys);
    }

    @Override
    public boolean execute(final String sql, final int[] columnIndexes) throws SQLException {
        return statementDelegate.execute(sql, columnIndexes);
    }

    @Override
    public boolean execute(final String sql, final String[] columnNames) throws SQLException {
        return statementDelegate.execute(sql, columnNames);
    }

    @Override
    public void addBatch(final String sql) throws SQLException {
        statementDelegate.addBatch(sql);
    }

    @Override
    public void cancel() throws SQLException {
        statementDelegate.cancel();
    }

    @Override
    public void clearWarnings() throws SQLException {
        statementDelegate.clearWarnings();
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        return statementDelegate.getWarnings();
    }

    @Override
    public void closeOnCompletion() throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    @Override
    public boolean isCloseOnCompletion() throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    @Override
    public Connection getConnection() throws SQLException {
        return statementDelegate.getConnection();
    }

    @Override
    public int getFetchDirection() throws SQLException {
        return statementDelegate.getFetchDirection();
    }

    @Override
    public void setFetchDirection(final int direction) throws SQLException {
        statementDelegate.setFetchDirection(direction);
    }

    @Override
    public int getFetchSize() throws SQLException {
        return statementDelegate.getFetchSize();
    }

    @Override
    public void setFetchSize(final int rows) throws SQLException {
        statementDelegate.setFetchSize(rows);
    }

    @Override
    public ResultSet getGeneratedKeys() throws SQLException {
        return statementDelegate.getGeneratedKeys();
    }

    @Override
    public int getMaxFieldSize() throws SQLException {
        return statementDelegate.getMaxFieldSize();
    }

    @Override
    public void setMaxFieldSize(final int max) throws SQLException {
        statementDelegate.setMaxFieldSize(max);
    }

    @Override
    public int getMaxRows() throws SQLException {
        return statementDelegate.getMaxRows();
    }

    @Override
    public void setMaxRows(final int max) throws SQLException {
        statementDelegate.setMaxRows(max);
    }

    @Override
    public boolean getMoreResults() throws SQLException {
        return statementDelegate.getMoreResults();
    }

    @Override
    public boolean getMoreResults(final int current) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    @Override
    public int getQueryTimeout() throws SQLException {
        return statementDelegate.getQueryTimeout();
    }

    @Override
    public void setQueryTimeout(final int seconds) throws SQLException {
        statementDelegate.setQueryTimeout(seconds);
    }

    /**
     * Re-stamped: the delegate names itself as the producer, and the application never received the
     * delegate. See {@link LBStatement#stampProducer(ResultSet, java.sql.Statement)}.
     */
    @Override
    public ResultSet getResultSet() throws SQLException {
        return LBStatement.stampProducer(statementDelegate.getResultSet(), this);
    }

    @Override
    public int getResultSetConcurrency() throws SQLException {
        return statementDelegate.getResultSetConcurrency();
    }

    @Override
    public int getResultSetHoldability() throws SQLException {
        return statementDelegate.getResultSetHoldability();
    }

    @Override
    public int getResultSetType() throws SQLException {
        return statementDelegate.getResultSetType();
    }

    @Override
    public int getUpdateCount() throws SQLException {
        return statementDelegate.getUpdateCount();
    }

    @Override
    public boolean isClosed() throws SQLException {
        return statementDelegate.isClosed();
    }

    @Override
    public boolean isPoolable() throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    @Override
    public void setPoolable(final boolean poolable) throws SQLException {
        throw LbExceptions.featureNotSupported();
    }

    @Override
    public void setCursorName(final String name) throws SQLException {
        statementDelegate.setCursorName(name);
    }

    @Override
    public void setEscapeProcessing(final boolean enable) throws SQLException {
        statementDelegate.setEscapeProcessing(enable);
    }

    // As the Statement forms that take SQL above.
    @Override
    public CUBRIDOID executeInsert(final String sql) throws SQLException {
        return statementDelegate.executeInsert(sql);
    }

    @Override
    public String getQueryplan() throws SQLException {
        return statementDelegate.getQueryplanOfPrepared();
    }

    @Override
    public String getQueryplan(final String sql) throws SQLException {
        return statementDelegate.getQueryplan(sql);
    }

    /* ===== vendor flags: inherited signatures declare no throws clause =====*/

    /** Before any execution, the type core's prepare found, as core answers from its prepare. */
    @Override
    public byte getStatementType() {
        if (statementDelegate.getLastExecStmt() == null) {
            try {
                final PreparedStatement prepared = phyPsProvider.preparedForBindCheck();
                if (prepared instanceof CUBRIDPreparedStatement) {
                    return ((CUBRIDPreparedStatement) prepared).getStatementType();
                }
            } catch (SQLException unreadable) {
                // no prepared statement to ask; core reports UNKNOWN without one
            }
        }

        return statementDelegate.getStatementType();
    }

    /**
     * {@code CUBRIDStatement} declares these without {@code throws SQLException} and an override
     * may not widen the inherited clause, so the delegate's checked variants are called and any
     * failure is reported unchecked. Same constraint and same shape as {@link
     * LBStatement#setQueryInfo}.
     */
    @Override
    public void setQueryInfo(final boolean value) {
        try {
            statementDelegate.setQueryInfoChecked(value);
        } catch (SQLException failure) {
            throw unchecked(failure);
        }
    }

    @Override
    public void setOnlyQueryPlan(final boolean value) {
        try {
            statementDelegate.setOnlyQueryPlanChecked(value);
        } catch (SQLException failure) {
            throw unchecked(failure);
        }
    }

    @Override
    public void setCurrentTransaction(final boolean isFromCurrentTransaction) {
        try {
            statementDelegate.setCurrentTransactionChecked(isFromCurrentTransaction);
        } catch (SQLException failure) {
            throw unchecked(failure);
        }
    }

    @Override
    public boolean isFromCurrentTransaction() {
        try {
            return statementDelegate.isFromCurrentTransactionChecked();
        } catch (SQLException failure) {
            throw unchecked(failure);
        }
    }

    /**
     * SHARD is not supported on a load-balanced session. Mirrors {@link LBStatement#getShardId()}.
     */
    @Override
    public int getShardId() {
        throw unchecked(LbExceptions.notSupportedApi("getShardId()"));
    }

    @Override
    protected void setShardId(final int shardId) {
        throw unchecked(LbExceptions.notSupportedApi("setShardId(int)"));
    }

    /* ===== Wrapper: answered here, not forwarded =====*/

    /**
     * Answered against this object rather than forwarded: the delegate would report {@code
     * LBStatement}, so {@code unwrap(CUBRIDPreparedStatement.class)} would fail on the very class
     * it is supposed to succeed for.
     */
    @Override
    public <T> T unwrap(final Class<T> iface) throws SQLException {
        statementDelegate.checkClosed();
        if (iface.isAssignableFrom(getClass())) {
            return iface.cast(this);
        }

        throw LbExceptions.cannotUnwrap(iface);
    }

    @Override
    public boolean isWrapperFor(final Class<?> iface) throws SQLException {
        return super.isWrapperFor(iface);
    }

    /* ===== inherited socket-level surface that must not run =====*/

    /**
     * These dereference {@code u_stmt}/{@code error}, null on a logical prepared statement (see
     * {@link
     * cubrid.jdbc.driver.CUBRIDPreparedStatement#CUBRIDPreparedStatement(cubrid.jdbc.driver.CUBRIDConnection)}).
     * Reaching one means a public entry point was left inherited: refuse loudly rather than throw a
     * NullPointerException from a stack trace that never mentions LB.
     */
    @Override
    protected void executeCore(final boolean all) throws SQLException {
        throw LbExceptions.notSupportedApi("executeCore(boolean)");
    }

    @Override
    protected void executeCoreInternal(final boolean all, final UStatementCacheData cacheData)
            throws SQLException {
        throw LbExceptions.notSupportedApi("executeCoreInternal(boolean, UStatementCacheData)");
    }

    @Override
    protected CUBRIDOID executeInsertCore() throws SQLException {
        throw LbExceptions.notSupportedApi("executeInsertCore()");
    }

    @Override
    protected void jdbc_cache_make(final boolean all) throws SQLException {
        throw LbExceptions.notSupportedApi("jdbc_cache_make(boolean)");
    }

    @Override
    protected int[] checkBatchResult(final UBatchResult batchResults) throws SQLException {
        throw LbExceptions.notSupportedApi("checkBatchResult(UBatchResult)");
    }

    /**
     * No-op: bind errors are raised by the physical prepared statement at bind time. The inherited
     * version reads the {@code error} field of a socket statement this object does not own, and
     * reports through the package-private {@code CUBRIDConnection.createCUBRIDException}, which
     * dereferences a null {@code u_con} on a load-balanced connection.
     */
    @Override
    protected void checkBindError() throws SQLException {}

    /* ===== SQLType parameter setters =====*/

    /**
     * Resolved to the {@code int} overloads, which record into the parameter binder. Overridden
     * rather than inherited only so the coverage guard can stay a strict "nothing inherited" rule;
     * the body matches the inherited one.
     */
    @Override
    public void setObject(final int parameterIndex, final Object x, final SQLType targetSqlType)
            throws SQLException {
        setObject(parameterIndex, x, checkSqlType(targetSqlType));
    }

    @Override
    public void setObject(
            final int parameterIndex,
            final Object x,
            final SQLType targetSqlType,
            final int scaleOrLength)
            throws SQLException {
        setObject(parameterIndex, x, checkSqlType(targetSqlType), scaleOrLength);
    }

    private RouteDecision resolveRoute() {
        return statementDelegate.routeFor(sqlCaches.routed);
    }

    private RouteTarget resolveRouteTarget() {
        return resolveRoute().getTarget();
    }

    /**
     * The physical statement with this statement's values. An index outside its placeholders is
     * refused by core's setter there, as by the setter itself when it had a statement to check on
     * (r7 m12).
     */
    private PreparedStatement physicalPsWithParams(final RouteTarget target) throws SQLException {
        PreparedStatement physicalStatement = physicalPsForTarget(target);
        // Physical statements are cached and keep old parameter values from previous executions.
        // Replay only re-applies parameters currently in the binder, so cleared parameters (via
        // clearParameters()) would retain stale values and execute silently, where core answers
        // ER_NOT_BIND. Clearing the physical statement first ensures its parameters match the
        // binder before replay (same as executeBatch).
        physicalStatement.clearParameters();
        parameterBinder.replay(physicalStatement);
        if (valuesGoToOtherLegs) {
            statementDelegate.runsWith(parameterBinder.runOf(sql, false));
        }

        return physicalStatement;
    }

    private PreparedStatement physicalPsForTarget(final RouteTarget target) throws SQLException {
        statementDelegate.closePreviousResult();
        // Use the target the caller resolved before executeWithFailover rather than re-resolving:
        // the session routing state may have changed in between, and a second resolveRouteTarget()
        // could pick a different target than the failover recovery context was built from, marking
        // the wrong endpoint role on failure. A refused read running again on RW is the exception.
        PreparedStatement ps =
                phyPsProvider.getPreparedStatement(statementDelegate.effectiveTarget(target), sql);
        rememberPrepared(ps);
        // The physical PS is this logical PS's own (its owner id is in the cache key), but the
        // setters (queryTimeout, maxRows, fetchSize, maxFieldSize, escapeProcessing) reach only the
        // delegate, and one prepared again after a leg change has none of them. So they are
        // re-applied on every execution; applyStmtProps also invokes applyVendorFlags.
        statementDelegate.applyStmtProps(ps);
        statementDelegate.beginExecution(ps, phyPsProvider.lastOnWriteConnection());

        return ps;
    }

    private void rememberPrepared(final PreparedStatement physical) {
        if (physical instanceof CUBRIDPreparedStatement) {
            firstResultType = ((CUBRIDPreparedStatement) physical).hasResultSet();
        }
    }

    private PreparedStatement physicalPsForMetadata(final RouteTarget target) throws SQLException {
        PreparedStatement ps = phyPsProvider.getPreparedStatement(target, sql);
        statementDelegate.applyStmtProps(ps);

        return ps;
    }

    private static final class SqlCaches {
        final RoutedSql routed;

        private SqlCaches(final RoutedSql routed) {
            this.routed = routed;
        }

        static SqlCaches compute(final String sql, final SqlClassifier classifier) {
            return new SqlCaches(RoutedSql.of(sql, classifier));
        }
    }

    private CUBRIDOID invokeExecInsert(final PreparedStatement statement) throws SQLException {
        if (!(statement instanceof CUBRIDPreparedStatement)) {
            throw LbExceptions.physicalDelegateFailed("executeInsert", null);
        }

        return ((CUBRIDPreparedStatement) statement).executeInsert();
    }

    /**
     * Wraps a checked failure for an inherited signature that declares no {@code throws} clause.
     */
    private static RuntimeException unchecked(final SQLException cause) {
        return new IllegalStateException(cause.getMessage(), cause);
    }

    /**
     * Meaningless here, so refused. The redirect exists for a physical statement whose result sets
     * reach the application; a logical statement already reports the logical connection from {@code
     * getConnection()}. Accepting it would let a caller make this statement claim an owner it does
     * not have. {@code CUBRIDStatement} declares it without a {@code throws} clause, so the refusal
     * is unchecked.
     */
    @Override
    public void setReportedConnection(final Connection reported) {
        throw unchecked(LbExceptions.notSupportedApi("setReportedConnection(Connection)"));
    }

    /**
     * See {@link LBStatement#openCursorConnection()}.
     *
     * @return the connection holding an open cursor, or null
     */
    public Connection openCursorConnection() {
        return statementDelegate.openCursorConnection();
    }

    public interface PhysicalPsProvider {

        PreparedStatement getPreparedStatement(RouteTarget target, String rawSql)
                throws SQLException;

        /**
         * Whether the statement {@link #getPreparedStatement} returned last is on the write leg's
         * connection, which core's one connection is: a read the read leg serves is not.
         *
         * @return whether it is on the write leg's connection
         */
        default boolean lastOnWriteConnection() {
            return true;
        }

        /**
         * Eager prepare on the session's bound READ endpoint - one endpoint, not several. A {@code
         * roOnRw} or RW-only session reaches the RW broker here only because its read endpoint
         * <em>is</em> the RW endpoint.
         *
         * @param rawSql the statement text to prepare
         * @throws SQLException if the prepare fails
         */
        void prepareOnBoundReadEndpoint(String rawSql) throws SQLException;

        /**
         * Eager prepare on the session's write endpoint, for a WRITE/UNKNOWN statement.
         *
         * @param rawSql the statement text to prepare
         * @throws SQLException if the prepare fails
         */
        void prepareOnWriteEndpoint(String rawSql) throws SQLException;

        /**
         * An open physical statement already prepared for this logical one, which setters and
         * {@code addBatch()} run through first so they fail where core's do. Never prepares.
         *
         * @return that statement, or {@code null} if there is none
         * @throws SQLException if its state cannot be read
         */
        default PreparedStatement preparedForBindCheck() throws SQLException {
            return null;
        }

        /**
         * Whether the statement last prepared was closed under this one, which replacing its leg's
         * connection does. True once for each such statement.
         *
         * @return whether a prepare now replaces a closed statement
         * @throws SQLException if its state cannot be read
         */
        default boolean takeClosedBindCheck() throws SQLException {
            return false;
        }

        /**
         * The prepare a setter or {@code addBatch()} checks on once its statement was closed under
         * it. Core's setter reaches no server, so this prepares on a leg already open, failing no
         * leg back and reopening none; with none open the check waits for the execution.
         *
         * @param onReadLeg whether the statement runs on the read leg
         * @param rawSql the statement text to prepare
         * @throws SQLException if the prepare fails
         */
        default void prepareForBindCheck(final boolean onReadLeg, final String rawSql)
                throws SQLException {
            if (onReadLeg) {
                prepareOnBoundReadEndpoint(rawSql);
            } else {
                prepareOnWriteEndpoint(rawSql);
            }
        }

        void closePrepStmts() throws SQLException;
    }

    private static final class UnsupportedPsProvider implements PhysicalPsProvider {
        public PreparedStatement getPreparedStatement(final RouteTarget target, final String rawSql)
                throws SQLException {
            throw LbExceptions.delegationNotConfigured();
        }

        public void prepareOnBoundReadEndpoint(final String rawSql) throws SQLException {}

        public void prepareOnWriteEndpoint(final String rawSql) throws SQLException {}

        public void closePrepStmts() throws SQLException {}
    }
}
