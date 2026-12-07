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

package cubrid.jdbc.lb.connection;

import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.lb.SessionLeg;
import cubrid.jdbc.lb.config.Endpoint;
import cubrid.jdbc.lb.config.EndpointTopology;
import cubrid.jdbc.lb.failover.PhysicalRecoveryContext;
import cubrid.jdbc.lb.failover.PhysicalRecoveryResult;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.function.Predicate;

/**
 * Session physical JDBC bindings: RW/RO (and failover), prepareStatement, transaction propagation,
 * and standalone physical commands.
 *
 * <p>Implementations: {@link SessionPhysicalConnManager}. {@link #bindSessionWithReadTarget} may
 * try alternate brokers from {@link cubrid.jdbc.lb.config.EndpointTopology} on connect failure.
 */
public interface EndpointConnManager {

    /** Applies the owning session's state (autoCommit/isolation/SETs/...) to a physical conn. */
    interface SessionStateApplier {
        void applyTo(Connection physical) throws SQLException;
    }

    /**
     * Registers the hook that re-applies the logical session state to every freshly opened physical
     * connection; set by the owning {@link cubrid.jdbc.lb.LoadBalanceConnection}. Managers without
     * a re-application concern may ignore it.
     *
     * @param applier the session-state applier to invoke on each new physical connection
     */
    void setSessionStateApplier(SessionStateApplier applier);

    /**
     * Registers the identifier this manager's log records are attributed to ({@code conn#7}), set
     * by the owning {@link cubrid.jdbc.lb.LoadBalanceConnection}. A manager built directly in a
     * unit test never gets one and its records render with the no-context marker.
     *
     * @param context the connection context for log records; may be {@code null}
     */
    void setLogContext(String context);

    /**
     * Role-model session binding. Writes always run on {@code masterRw}; this logical connection's
     * reads run on {@code readEndpoint} (the single read target chosen once by readWeight).
     *
     * <p>When the chosen read target is the master ({@code readReusesRw}), no separate read
     * connection is opened: the RW physical connection serves both read and write, so the logical
     * connection holds <b>one</b> physical connection. Otherwise a separate RO/SO physical
     * connection is opened for {@code readEndpoint}, giving two physical connections.
     *
     * @param masterRw the master RW broker endpoint that serves writes
     * @param readEndpoint the read target chosen by readWeight
     * @param readReusesRw true when reads run on the RW physical connection
     * @param topology the endpoint topology used for failover
     * @throws SQLException if a physical connection cannot be opened
     */
    void bindSessionWithReadTarget(
            Endpoint masterRw,
            Endpoint readEndpoint,
            boolean readReusesRw,
            EndpointTopology topology)
            throws SQLException;

    /**
     * Where this session's legs are now. Takes no lock, so a reader on another thread or connection
     * does not wait while this session dials a broker.
     *
     * @return the current binding, {@link LegBinding#UNBOUND} before binding and after release
     */
    LegBinding binding();

    Endpoint getSessionEndpoint(SessionLeg leg);

    /**
     * The leg's current physical connection, or null. Unlike {@link #getPhyConn}, never opens one.
     *
     * @param leg the session leg
     * @return the bound physical connection, or null when none is open
     */
    Connection boundConnection(SessionLeg leg);

    /**
     * Whether every read broker failed, so reads run on the RW physical connection (roOnRw). A
     * session whose read target is the master reads there by design and is not counted. Takes no
     * lock; exported as the {@code lb_ro_on_rw_sessions} gauge.
     *
     * @return whether reads have fallen back onto the RW physical connection
     */
    boolean isReadOnRwConnection();

    /** Closes the session's physical prepared statements, as {@code Connection.close()} does. */
    void releasePreparedStatements();

    /** Closes the session's physical connections; no leg is opened after this. */
    void releasePhysicalConnections();

    /**
     * Prepare owned by a specific logical PreparedStatement (ownerId), so its physical PS is not
     * shared with other logical PS of the same SQL.
     *
     * @param endpoint the endpoint to prepare on
     * @param sql the SQL to prepare
     * @param ownerId the owning logical PreparedStatement's id
     * @return the physical prepared statement
     * @throws SQLException if the prepare fails
     */
    PreparedStatement prepareStatement(Endpoint endpoint, String sql, String ownerId)
            throws SQLException;

    /**
     * Owner-scoped prepare that also carries the JDBC generated-keys flag to the physical prepare
     * so RETURN_GENERATED_KEYS is honored instead of silently dropped.
     *
     * @param endpoint the endpoint to prepare on
     * @param sql the SQL to prepare
     * @param ownerId the owning logical PreparedStatement's id
     * @param autoGeneratedKeys one of the {@code Statement.RETURN_GENERATED_KEYS} constants
     * @return the physical prepared statement
     * @throws SQLException if the prepare fails
     */
    PreparedStatement prepareStatement(
            Endpoint endpoint, String sql, String ownerId, int autoGeneratedKeys)
            throws SQLException;

    /**
     * Owner-scoped prepare that carries the logical PreparedStatement's result-set type,
     * concurrency and holdability to the physical prepare, so a scrollable logical PS is backed by
     * a scrollable physical PS.
     *
     * @param endpoint the endpoint to prepare on
     * @param sql the SQL to prepare
     * @param ownerId the owning logical PreparedStatement's id
     * @param resultSetType a {@code ResultSet.TYPE_*} constant
     * @param resultSetConcurrency a {@code ResultSet.CONCUR_*} constant
     * @param resultSetHoldability a {@code ResultSet.*_CURSORS_*} constant
     * @return the physical prepared statement
     * @throws SQLException if the prepare fails
     */
    PreparedStatement prepareStatement(
            Endpoint endpoint,
            String sql,
            String ownerId,
            int resultSetType,
            int resultSetConcurrency,
            int resultSetHoldability)
            throws SQLException;

    /**
     * Close only the physical prepared statements owned by one logical PreparedStatement.
     *
     * @param ownerId the owning logical PreparedStatement's id
     * @throws SQLException if a physical close fails
     */
    void closePrepForOwner(String ownerId) throws SQLException;

    Connection getPhyConn(Endpoint endpoint) throws SQLException;

    void applyPhyAutoCommit(boolean autoCommit) throws SQLException;

    /**
     * Runs {@code op} on the session's read leg if it is open on its own physical connection. A
     * failure {@code dropsLeg} accepts drops the leg, which reopens on the next read with the
     * session state re-applied. Any other is thrown and the leg is kept.
     *
     * @param opDesc how the operation reads in the drop warning
     * @param dropsLeg which failures drop the leg
     * @param op the operation to run on the read leg
     * @throws SQLException a failure {@code dropsLeg} does not accept
     */
    void applyToOpenReadLeg(String opDesc, Predicate<SQLException> dropsLeg, SessionStateApplier op)
            throws SQLException;

    void commitPhyTx() throws SQLException;

    void rollbackPhyTx() throws SQLException;

    String getRoFallbackReason();

    /**
     * Runtime failover of the bound RW physical connection. Managers that do not support physical
     * recovery throw {@code internalState}.
     *
     * @param ctx the recovery context describing the failed endpoint and candidates
     * @return the recovery outcome
     * @throws SQLException if recovery is unsupported or every candidate fails
     */
    PhysicalRecoveryResult recoverRw(PhysicalRecoveryContext ctx) throws SQLException;

    /**
     * Runtime failover of the bound RO physical connection (may fall back to roOnRw). Managers that
     * do not support physical recovery throw {@code internalState}.
     *
     * @param ctx the recovery context describing the failed endpoint and candidates
     * @return the recovery outcome
     * @throws SQLException if recovery is unsupported or every candidate fails
     */
    PhysicalRecoveryResult recoverRo(PhysicalRecoveryContext ctx) throws SQLException;

    /**
     * Pool health probe: whether this session's mandatory RW physical connection is still an open
     * socket. <b>Structural, not a liveness check</b>: it makes no network round trip, so a down
     * broker still reports {@code true} and the failover machinery is what heals that. Managers
     * with no physical connection of their own return {@code true}.
     *
     * @return whether the bound RW physical connection is still open
     */
    boolean isBoundRwSocketOpen();

    /**
     * Whether the write leg was closed under this session rather than by it: core closes a
     * connection whose network timeout expired, and then reports it closed. Once seen, it stays so.
     *
     * @return whether the write leg of this session was closed under it
     */
    boolean isLegClosedUnderneath();

    /**
     * The write leg's socket as last published, read without a lock: core asks the session for it
     * from inside a leg's own lock, where taking this manager's would invert the lock order.
     *
     * @return the socket, or {@code null} while no write leg is bound
     */
    UConnection publishedWriteSocket();

    /**
     * The write connection's metadata, taken when that connection was published with its socket.
     * Core's metadata answers its client-side calls after a network timeout closed the socket, and
     * core refuses to hand one out then.
     *
     * @return the metadata, or {@code null} while no open write connection is published
     */
    DatabaseMetaData publishedWriteMetaData();

    /**
     * Whether the server's last reply on the bound write connection said a transaction is open
     * there. CUBRID reports it in every reply, so it also covers work LB never saw - an updatable
     * result set's write, an OID write. Answers {@code true} when it cannot be read: guessing
     * "closed" would let failover drop uncommitted work.
     *
     * @return whether uncommitted work may exist on the write connection
     */
    boolean isRwTxOpenOnServer();

    /**
     * The same report as {@link #isRwTxOpenOnServer()}, answering {@code false} when it cannot be
     * read: it only moves reads onto the write connection, so an unreadable reply routes as usual.
     *
     * @return whether the write connection's last reply said a transaction is open
     */
    boolean isRwTxReportedOpen();

    /**
     * Whether reads are served away from the session's home read endpoint: on a sibling, another
     * role, or the RW connection. Only then has {@link #restoreRoIfRecovered} anything to do.
     *
     * @return whether the read leg is displaced
     */
    boolean isReadDisplaced();

    /**
     * Whether the RW leg is bound away from the master RW endpoint. Only then has {@link
     * #restoreRwIfRecovered} anything to do.
     *
     * @return whether the RW leg is displaced
     */
    boolean isRwDisplaced();

    /**
     * Lazy RO failback: reconnect to the recovered home read endpoint when reads have been
     * displaced (e.g. roOnRw). Returns the restored endpoint, or {@code null} when nothing changed.
     * Managers without failback return {@code null}.
     *
     * @return the restored read endpoint, or {@code null} when nothing changed
     * @throws SQLException if the reconnect fails
     */
    Endpoint restoreRoIfRecovered() throws SQLException;

    /**
     * Lazy RW failback: rebind the RW leg to the master RW endpoint when it has been displaced onto
     * a sibling RW broker and the master has recovered. Returns the restored endpoint, or {@code
     * null} when nothing changed. Managers without failback return {@code null}.
     *
     * @return the restored RW endpoint, or {@code null} when nothing changed
     * @throws SQLException if the reconnect fails
     */
    Endpoint restoreRwIfRecovered() throws SQLException;
}
