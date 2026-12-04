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

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDDriver;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.lb.FallbackReason;
import cubrid.jdbc.lb.LbExceptions;
import cubrid.jdbc.lb.LbProps;
import cubrid.jdbc.lb.SessionLeg;
import cubrid.jdbc.lb.config.Endpoint;
import cubrid.jdbc.lb.config.EndpointTopology;
import cubrid.jdbc.lb.config.JdbcPhyConnSpec;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.failover.PhysicalRecoveryContext;
import cubrid.jdbc.lb.failover.PhysicalRecoveryResult;
import cubrid.jdbc.lb.failover.UnreachableEndpoints;
import cubrid.jdbc.lb.log.LbLog;
import cubrid.jdbc.lb.log.LbLogDedup;
import cubrid.jdbc.lb.metrics.MetricsRegistry;
import cubrid.jdbc.lb.state.RecoveryBackoff;
import cubrid.jdbc.lb.statement.PreparedSql;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Session-mode physical connection manager: opens one {@link Connection} per bound RW/RO {@link
 * Endpoint} using {@link JdbcPhyConnSpec} from {@link LoadBalanceSettings#buildPhysicalJdbcSpec}.
 *
 * <p>Owns everything physical about one logical session: the bound RW/read endpoints and their
 * connections, the owner-scoped physical prepared-statement cache, the tiered read ladder used for
 * failover (home &rarr; same-role sibling &rarr; cross-role &rarr; roOnRw), and lazy failback to
 * the home endpoints once they recover.
 *
 * <p>Its monitor is the session's lock on the legs: binding, recovery, failback and every dial hold
 * it, and closing releases the legs under it, after which nothing is dialed. Readers outside the
 * session, such as metrics and another connection, read {@link #binding()} and take no lock.
 */
public final class SessionPhysicalConnManager implements EndpointConnManager {
    private static final Logger LOGGER =
            Logger.getLogger(SessionPhysicalConnManager.class.getName());

    // prepByKey growth signals an app-side PreparedStatement leak (see the prepByKey comment). Warn
    // once past this bound so the leak is diagnosable; no automatic eviction.
    private static final int PREP_CACHE_WARN_THRESHOLD = 1024;

    /**
     * Entries between prepared-statement cache snapshots. Coarse enough that a healthy session (a
     * fixed set of reused statements) never reaches the first one, fine enough that four snapshots
     * appear before the oversize warning does.
     */
    private static final int PREP_CACHE_SNAPSHOT_EVERY = 256;

    /**
     * Hands out read-ladder tier rotation offsets, so displaced read legs spread across a
     * multi-node tier instead of all taking its first node. One counter <b>per home endpoint</b>,
     * keyed by endpoint id.
     *
     * <p>A single JVM-wide counter does not work here. Every session takes an offset when it binds,
     * and the weighted home assignment is itself a round robin, so sessions sharing a home occur
     * every P-th in bind order (P = the weight pattern's period) and their offsets are congruent
     * mod P. Then {@code offset % tierSize} is constant whenever {@code tierSize} divides P, and
     * the whole displaced share lands on one node again.
     *
     * <p>Keying by home removes the aliasing: the sessions an endpoint's outage displaces are
     * exactly the ones drawing from that endpoint's counter, so they hold consecutive offsets and
     * rotate evenly over the surviving siblings.
     */
    private static final ConcurrentHashMap<String, AtomicInteger> LADDER_ROTATION =
            new ConcurrentHashMap<String, AtomicInteger>();

    static final String RO_PHYSICAL_FAILOVER_REASON = FallbackReason.RO_PHYSICAL;
    // The driver's own instance, as core's DataSource uses one: a leg does not depend on the
    // registration in DriverManager, which another web application may undo (r7 m8).
    private static final CUBRIDDriver DRIVER = new CUBRIDDriver();
    public static final JdbcConnectionFactory DRIVER_MANAGER =
            new JdbcConnectionFactory() {
                public Connection getConnection(final String url, final Properties info)
                        throws SQLException {
                    return DRIVER.connect(url, info);
                }

                public Connection getConnection(
                        final String url, final Properties info, final String userUrl)
                        throws SQLException {
                    // LoadBalanceSettings read the CUBRID_JDBC_PROP file once and put the options a
                    // leg may take in this URL, so the leg does not read the file again.
                    return DRIVER.connect(url, info, userUrl, false);
                }
            };

    private final String logicalJdbcUrl;
    private final Properties clientInfo;
    private final LoadBalanceSettings config;
    private final JdbcConnectionFactory connectionFactory;
    private final Map<String, Connection> connsByEpId = new HashMap<String, Connection>();
    // Physical PreparedStatement cache keyed by endpointId|owner|normalizedSql. Not LRU-bounded on
    // purpose: a logical PS re-fetches its physical statement here on every execute and hands the
    // caller the physical ResultSet directly, so closing a still-referenced entry would destroy a
    // live ResultSet. Ownership bounds it instead - every production entry is owner-scoped to a
    // live
    // logical PS and removed by closePrepForOwner when that PS closes. Unbounded growth therefore
    // means the application is leaking PreparedStatements, which leaks the physical statements
    // anyway; we warn past PREP_CACHE_WARN_THRESHOLD rather than evict.
    private final Map<String, PreparedStatement> prepByKey =
            new HashMap<String, PreparedStatement>();
    private boolean prepCacheWarned;
    // Owner segment for prepares with no owning logical PS (direct/legacy callers): a
    // session-shared cache entry. Logical PreparedStatements pass their own unique owner id.
    private static final String SHARED_PREP_OWNER = "";
    private Endpoint sessRwEp;
    private Endpoint sessRoEp;
    // Immutable weighted read assignment (the ratio anchor). Failover moves sessRoEp/roOnRw but
    // never homeReadEp, except an RW-only home, which follows the RW leg; failback targets it, so
    // the readWeight distribution self-heals without a pool recycle.
    private Endpoint homeReadEp;
    // Intended RW anchor: the master RW asked for at bind time, kept even when the bind or a later
    // failover landed on a sibling RW broker. RW failback targets it; RW failover never moves it.
    // Not final-by-session on purpose: a future master-aware rebind updates this in place.
    private Endpoint homeRwEp;
    /** Tier rotation offset for the read ladder; -1 until this session first needs a ladder. */
    private int ladderOffset = -1;

    private EndpointTopology sessTopo;
    private boolean roOnRw;
    // sessRwEp, sessRoEp and roOnRw as of the last completed change; see publishBinding.
    private volatile LegBinding binding = LegBinding.UNBOUND;
    // Set when the owning connection closes; see checkNotReleased.
    private boolean released;
    // The write leg closed under this session (core's network timeout): never reopened, see
    // ensureConn.
    private volatile boolean legClosedUnderneath;
    // Core's socket of the write connection rwSocketOf, as of the last publishRwSocket; read
    // without a lock by isLegClosedUnderneath. Null for a stub connection without one.
    private volatile UConnection rwSocket;
    // That connection's metadata, published with rwSocket; see publishedWriteMetaData.
    private volatile DatabaseMetaData rwMetaData;
    private Connection rwSocketOf;
    private final UnreachableEndpoints unreachFilter;
    // Pool-shared probe scheduler for backoff-bypass recovery; injected via openFromSettings.
    private final RecoveryBackoff backoff;
    // Re-applies the logical session state to every freshly opened physical connection; set by the
    // owning LoadBalanceConnection. Null in bare-manager unit tests (no re-application needed).
    private SessionStateApplier sessionStateApplier;
    // Identifier this manager's log records are attributed to; injected by the owning
    // LoadBalanceConnection. Null in bare-manager unit tests, which renders as the no-context mark.
    private volatile String logContext;

    private enum FailoverGroup {
        RW,
        RO
    }

    public SessionPhysicalConnManager(
            final String logicalJdbcUrl,
            final Properties clientInfo,
            final LoadBalanceSettings loadBalanceSettings,
            final JdbcConnectionFactory connectionFactory,
            final RecoveryBackoff backoff) {
        if (logicalJdbcUrl == null) {
            throw new IllegalArgumentException("logicalJdbcUrl must not be null");
        }

        if (loadBalanceSettings == null) {
            throw new IllegalArgumentException("LoadBalanceSettings must not be null");
        }

        if (connectionFactory == null) {
            throw new IllegalArgumentException("JdbcConnectionFactory must not be null");
        }

        if (backoff == null) {
            throw new IllegalArgumentException("RecoveryBackoff must not be null");
        }
        this.logicalJdbcUrl = logicalJdbcUrl;
        this.clientInfo = LbProps.copy(clientInfo);
        this.config = loadBalanceSettings;
        this.connectionFactory = connectionFactory;
        this.backoff = backoff;
        this.unreachFilter = new UnreachableEndpoints(loadBalanceSettings.getDatabaseName());
    }

    public void setSessionStateApplier(final SessionStateApplier applier) {
        this.sessionStateApplier = applier;
    }

    public void setLogContext(final String context) {
        this.logContext = context;
    }

    /**
     * Moves the read leg on or off the RW connection, recording the transition.
     *
     * <p>This state is the difference between "reads are distributed by {@code readWeight}" and
     * "every read in this session runs on the write connection". The observable effect is reads
     * appearing on the master, which looks exactly like a routing defect - a broker whose CAS slots
     * were exhausted was once investigated as one. Recording the transition removes that whole
     * class of misdiagnosis.
     *
     * <p>Only real transitions are recorded; teardown uses {@link #clearRoOnRw()}, which has no
     * session to attribute a transition to.
     *
     * @param value whether reads now run on the RW connection
     * @param rwEpId the RW endpoint the read leg is (or was) sharing
     * @param reason short cause, for the record
     */
    private void setRoOnRw(final boolean value, final String rwEpId, final String reason) {
        if (roOnRw == value) {
            return;
        }
        roOnRw = value;

        LbLogDedup.warn(
                LOGGER,
                logContext,
                "ROONRW|" + value + "|" + rwEpId + "|" + reason,
                value
                        ? "LB READ ON RW: reads moved onto the RW connection at "
                                + rwEpId
                                + " ("
                                + reason
                                + ") -- this is the fallback rung, not a routing"
                                + " decision; readWeight distribution is suspended for this session"
                                + " until the read leg fails back"
                        : "LB READ ON RW: reads left the fallback rung at "
                                + rwEpId
                                + " ("
                                + reason
                                + ") -- readWeight distribution resumes");
    }

    /**
     * Drops the flag as part of tearing a session down or rebinding it from scratch. Not a
     * transition: there is no bound session for the record to describe, and the rebind that follows
     * reports its own placement.
     */
    private void clearRoOnRw() {
        roOnRw = false;
    }

    private void bindSessionLocked(
            final Endpoint rwEndpoint, final Endpoint roEndpoint, final EndpointTopology topology)
            throws SQLException {
        if (rwEndpoint == null) {
            throw LbExceptions.internalState("missing RW endpoint");
        }

        if (roEndpoint == null) {
            throw LbExceptions.internalState("missing RO endpoint");
        }

        closePrepLocked();
        closeConnsLocked();
        clearRoOnRw();
        sessTopo = topology;
        homeReadEp = roEndpoint;
        homeRwEp = rwEndpoint;

        Connection rwConn = null;
        boolean bound = false;

        try {
            List<Endpoint> rwOrder = failoverOrder(rwEndpoint, topology, FailoverGroup.RW);

            BindResult rwBind = openRwForBind(rwOrder);
            rwConn = rwBind.connection;

            Endpoint boundRw = rwBind.endpoint;
            warnIfRwOffMaster(rwEndpoint, boundRw);

            // The read leg uses the SAME tiered ladder as failover/failback (home -> same-role
            // siblings -> cross-role, each tier rotated per session). With the flat failoverOrder,
            // which is declaration order over all RO endpoints, a replica-home session displaced at
            // bind time landed on a SLAVE before trying its sibling replica, and every displaced
            // session took the same first node.
            List<Endpoint> roOrder = readCandidateOrder(roEndpoint, topology);

            Connection roConn = null;

            Endpoint boundRo = null;

            SQLException lastRoFailure = null;

            try {
                BindResult roBind =
                        openFirstReachable(roOrder, "RO", Collections.<String>emptySet(), 0);
                roConn = roBind.connection;
                boundRo = roBind.endpoint;
                if (boundRo.getId().equals(boundRw.getId()) && roConn != rwConn) {
                    // The write leg was just bound there: one connection per endpoint (r7 M2).
                    closeQuietly(roConn);
                    roConn = rwConn;
                }
            } catch (SQLException roFailure) {
                lastRoFailure = roFailure;
            }

            if (roConn == null) {
                if (config.isRoPhysicalFailoverToRw()) {
                    roConn = rwConn;
                    setRoOnRw(true, boundRw.getId(), "no RO endpoint reachable at bind time");
                } else {
                    closeQuietly(rwConn);
                    closeConnsLocked();
                    if (lastRoFailure != null) {
                        throw lastRoFailure;
                    }

                    throw LbExceptions.brokerGroupExhausted("RO", "", null);
                }
            }

            connsByEpId.put(boundRw.getId(), rwConn);
            if (roOnRw) {
                connsByEpId.put(roEndpoint.getId(), roConn);
                sessRoEp = roEndpoint;
            } else {
                connsByEpId.put(boundRo.getId(), roConn);
                sessRoEp = boundRo;
            }
            sessRwEp = boundRw;
            bound = true;
            logSessionBinding();
        } finally {
            // finally (not catch SQLException): a RuntimeException from topology access or state
            // application after the RW/RO opens must also release rwConn and any cached connection,
            // otherwise the physical connections leak. On success `bound` is true and nothing
            // closes.
            if (!bound) {
                closeQuietly(rwConn);
                closeConnsLocked();
            }
        }
    }

    private void bindSessionRwOnlyLocked(final Endpoint rwEndpoint, final EndpointTopology topology)
            throws SQLException {
        if (rwEndpoint == null) {
            throw LbExceptions.internalState("missing RW endpoint");
        }

        closePrepLocked();
        closeConnsLocked();
        clearRoOnRw();
        sessTopo = topology;
        homeRwEp = rwEndpoint;

        Connection rwConn = null;
        boolean bound = false;

        try {
            List<Endpoint> rwOrder = failoverOrder(rwEndpoint, topology, FailoverGroup.RW);

            BindResult rwBind = openRwForBind(rwOrder);
            rwConn = rwBind.connection;

            Endpoint boundRw = rwBind.endpoint;
            warnIfRwOffMaster(rwEndpoint, boundRw);

            connsByEpId.put(boundRw.getId(), rwConn);
            sessRwEp = boundRw;
            // RW-only: the RO role permanently maps to the RW endpoint/connection.
            sessRoEp = boundRw;
            // read home is the RW endpoint itself, so the read leg is never "displaced" — read
            // failback is a no-op here; RW failback moves both legs together.
            homeReadEp = boundRw;
            bound = true;
            logSessionBinding();
        } finally {
            if (!bound) {
                closeQuietly(rwConn);
                closeConnsLocked();
            }
        }
    }

    /**
     * Records where a freshly bound session actually landed: both legs, the weighted home the read
     * leg should return to, and whether reads are on the fallback endpoint.
     *
     * <p>Only <em>abnormal</em> placements used to be recorded. A session that bound exactly as
     * configured said nothing, which left no baseline: the distribution a pool ends up with cannot
     * be checked against what was asked for if the individual placements were never written down.
     * FINE, because a core connection logs nothing when it opens, and normal placement is not
     * something to act on; the DIST log and metrics report the distribution.
     */
    private void logSessionBinding() {
        LbLog.fine(
                LOGGER,
                logContext,
                "LB BIND: rw="
                        + (sessRwEp == null ? "?" : sessRwEp.getId())
                        + " read="
                        + (sessRoEp == null ? "?" : sessRoEp.getId())
                        + " readHome="
                        + (homeReadEp == null ? "?" : homeReadEp.getId())
                        + " rwHome="
                        + (homeRwEp == null ? "?" : homeRwEp.getId())
                        + " roOnRw="
                        + roOnRw);
    }

    /**
     * Opens a new session's write leg. A listed endpoint whose probe this call did not win is
     * dialed last instead of skipped, as core's reconnect() tries every host once more when all are
     * listed: the write leg has no fallback, so skipping it would fail getConnection() undialed.
     */
    private BindResult openRwForBind(final List<Endpoint> rwOrder) throws SQLException {
        final Map<String, SQLException> failures = new HashMap<String, SQLException>();
        try {
            return openFirstReachablePerGroup(
                    Collections.singletonList(rwOrder),
                    "RW",
                    Collections.<String>emptySet(),
                    0,
                    true,
                    failures);
        } catch (SQLException exhausted) {
            // Core reports the error of a broker it could not connect to, with altHosts or not.
            // The brokers tried go to the log.
            final Throwable cause = exhausted.getCause();
            if (LbExceptions.isBrokerGroupExhausted(exhausted) && cause instanceof SQLException) {
                LbLog.warn(LOGGER, logContext, "LB BIND [RW]: " + exhausted.getMessage());
                throw asCoreReports(rwOrder, failures, (SQLException) cause);
            }
            throw exhausted;
        }
    }

    /**
     * What core reports when every host of its altHosts failed ({@code
     * UClientSideConnection.reconnect}): the failure of the first host it would stop at, one that
     * is no connect failure, or else -21013 with the last host's connection info. One host is
     * core's single-host connect, which reports its own failure.
     */
    private static SQLException asCoreReports(
            final List<Endpoint> order,
            final Map<String, SQLException> failures,
            final SQLException first) {
        if (failures.size() < 2) {
            return first;
        }
        SQLException last = null;
        for (Endpoint each : order) {
            final SQLException failure = failures.get(each.getId());
            if (failure == null) {
                continue;
            }
            if (!UnreachableEndpoints.isConnectionFailure(failure)) {
                return failure;
            }
            last = failure;
        }
        return last == null ? first : LbExceptions.cannotConnect(last);
    }

    public synchronized void bindSessionWithReadTarget(
            final Endpoint masterRw,
            final Endpoint readEndpoint,
            final boolean readReusesRw,
            final EndpointTopology topology)
            throws SQLException {
        try {
            bindSessionWithReadTargetLocked(masterRw, readEndpoint, readReusesRw, topology);
        } finally {
            publishBinding();
        }
    }

    private void bindSessionWithReadTargetLocked(
            final Endpoint masterRw,
            final Endpoint readEndpoint,
            final boolean readReusesRw,
            final EndpointTopology topology)
            throws SQLException {
        if (masterRw == null) {
            throw LbExceptions.internalState("missing RW endpoint");
        }

        if (!readReusesRw) {
            // slave/replica read: open a separate RO/SO physical connection.
            bindSessionLocked(masterRw, readEndpoint, topology);
            return;
        }

        // master read: reuse the master RW physical connection — one physical connection.
        // Mechanically identical to RW-only: the RO role maps onto the RW endpoint/connection.
        bindSessionRwOnlyLocked(masterRw, topology);
        placeReadRidingRw(masterRw, topology, "BIND");
    }

    /**
     * Places the read leg of a session whose reads ride the RW endpoint (master read, RW-only) once
     * its RW leg is bound or has failed over: on the RW connection, unless the RW leg is off the
     * master and a read broker exists on another host. Through a sibling's RW broker, reads would
     * reach the master DB with an extra hop, so they get their own connection on a real read
     * broker, and the read home stays the master so failback rejoins the two legs.
     */
    private void placeReadRidingRw(
            final Endpoint masterRw, final EndpointTopology topology, final String phase) {
        sessRoEp = sessRwEp;
        if (sessRwEp.equals(masterRw) || !hasReadEndpointOnAnotherHost(topology, masterRw)) {
            homeReadEp = sessRwEp;
            return;
        }

        homeReadEp = masterRw;
        bindDisplacedMasterReadLeg(masterRw, topology, phase);
    }

    /** Whether the topology offers a read endpoint on a host other than the master's. */
    private static boolean hasReadEndpointOnAnotherHost(
            final EndpointTopology topology, final Endpoint masterRw) {
        if (topology == null || masterRw == null) {
            return false;
        }
        return hasOffHost(topology.getRoEndpoints(), masterRw)
                || hasOffHost(topology.getReplEndpoints(), masterRw);
    }

    private static boolean hasOffHost(final List<Endpoint> endpoints, final Endpoint masterRw) {
        if (endpoints == null) {
            return false;
        }
        for (int i = 0; i < endpoints.size(); i++) {
            final Endpoint e = endpoints.get(i);
            if (e != null && !e.getHost().equals(masterRw.getHost())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Opens a temporary read connection for a master-read session whose RW leg was displaced. The
     * ladder is the normal read order anchored on the master ({@link #readCandidateOrder}) minus
     * the master RW itself: the slave ROs, rotated per session, then the replica SOs. The master's
     * own RO broker is not in the topology, so it is never a candidate.
     *
     * <p>Best effort: when no read rung is reachable the session keeps reading on the displaced RW
     * connection, which is the pre-existing behavior. Logged per transition, as RW failover moves
     * every master-read session of a pool at once.
     *
     * @param phase {@code BIND} or {@code FAILOVER}, for the log
     */
    private void bindDisplacedMasterReadLeg(
            final Endpoint masterRw, final EndpointTopology topology, final String phase) {
        final List<Endpoint> rungs = readCandidateOrder(masterRw, topology);
        final List<Endpoint> targets = new ArrayList<Endpoint>();
        for (int i = 0; i < rungs.size(); i++) {
            final Endpoint cand = rungs.get(i);
            if (!cand.getId().equals(masterRw.getId())) {
                targets.add(cand);
            }
        }
        if (targets.isEmpty()) {
            return;
        }

        BindResult roBind;
        try {
            roBind = openFirstReachable(targets, "RO", Collections.<String>emptySet(), 0);
        } catch (SQLException noReadRung) {
            LbLogDedup.warn(
                    LOGGER,
                    logContext,
                    "DISPLACED|" + phase + "|" + masterRw.getId() + "|" + sessRwEp.getId(),
                    "LB "
                            + phase
                            + " [RO]: master read displaced with no reachable read rung -> reads"
                            + " stay on the RW connection at "
                            + sessRwEp.getId());
            return;
        }

        try {
            connsByEpId.put(roBind.endpoint.getId(), roBind.connection);
            sessRoEp = roBind.endpoint;
            setRoOnRw(false, sessRwEp.getId(), "read leg re-bound to " + roBind.endpoint.getId());
            LbLogDedup.warn(
                    LOGGER,
                    logContext,
                    "DISPLACED|" + phase + "|" + masterRw.getId() + "|" + roBind.endpoint.getId(),
                    "LB "
                            + phase
                            + " [RO]: master read displaced -> read leg temporarily on "
                            + roBind.endpoint.getId()
                            + " (write leg on "
                            + sessRwEp.getId()
                            + "; read home stays "
                            + masterRw.getId()
                            + ", both legs rejoin one connection on failback)");
        } catch (RuntimeException e) {
            if (!isWriteEndpoint(roBind.endpoint)) { // the write connection, shared: not ours
                closeQuietly(roBind.connection);
            }
            throw e;
        }
    }

    /**
     * Warns (visible on the terminal) when a session binds its RW leg to a node other than the
     * intended master — i.e. the master was unreachable at bind time and RW fell over to a sibling
     * RW broker. {@link #restoreRwIfRecovered()} moves it back once the master recovers; logging
     * the displacement makes the window observable rather than silent.
     */
    private void warnIfRwOffMaster(final Endpoint preferredMaster, final Endpoint boundRw) {
        if (preferredMaster != null && boundRw != null && !boundRw.equals(preferredMaster)) {
            LbLogDedup.warn(
                    LOGGER,
                    logContext,
                    "BIND|RW|" + preferredMaster.getId() + "|" + boundRw.getId(),
                    "LB BIND [RW]: preferred master="
                            + preferredMaster.getId()
                            + " unreachable -> bound RW to "
                            + boundRw.getId()
                            + "  <== NON-master node (RW failback will return it to the master once"
                            + " the master recovers)");
        }
    }

    private static List<Endpoint> failoverOrder(
            final Endpoint preferred, final EndpointTopology topology, final FailoverGroup group) {
        List<Endpoint> order = new ArrayList<Endpoint>();
        if (preferred != null) {
            order.add(preferred);
        }

        if (topology == null) {
            return order;
        }

        List<Endpoint> candidates;
        switch (group) {
            case RW:
                candidates = topology.getRwEndpoints();
                break;
            case RO:
                candidates = topology.getRoEndpoints();
                break;
            default:
                // unknown group fallback
                candidates = new ArrayList<Endpoint>(0);
                break;
        }

        for (int i = 0; i < candidates.size(); i++) {
            Endpoint e = candidates.get(i);
            if (preferred != null && preferred.equals(e)) {
                continue;
            }
            order.add(e);
        }

        return order;
    }

    static final class BindResult {
        private final Endpoint endpoint;
        private final Connection connection;

        private BindResult(final Endpoint endpoint, final Connection connection) {
            this.endpoint = endpoint;
            this.connection = connection;
        }

        // Used by JdbcBrokerConnectionManagerTest (production code accesses the fields directly).
        Endpoint getEndpoint() {
            return endpoint;
        }

        Connection getConnection() {
            return connection;
        }
    }

    BindResult openFirstReachable(
            final List<Endpoint> order,
            final String groupLabel,
            final Set<String> excludeEndpointIds,
            final int maxAttempts)
            throws SQLException {
        if (order == null || order.isEmpty()) {
            throw LbExceptions.brokerCandidatesFiltered(groupLabel, "no candidates");
        }

        return openFirstReachablePerGroup(
                Collections.singletonList(order),
                groupLabel,
                excludeEndpointIds,
                maxAttempts,
                false);
    }

    /**
     * Best-first connect over candidates already split into role groups, with {@code
     * maxAttemptsPerGroup} bounding the connect attempts WITHIN each group — the semantics {@link
     * LoadBalanceSettings#getRuntimeFailoverMaxAttempts} names. A group whose budget runs out does
     * not end the search; the next group is tried. See {@link #readCandidateTiers} for what this
     * fixes.
     *
     * <p>Note {@code maxAttemptsPerGroup} counts DIALS, not candidates: an excluded endpoint is
     * skipped for free, which is why an endpoint another session already flagged unreachable does
     * not consume the budget.
     *
     * <p>Only a fault ({@link UnreachableEndpoints#shouldMarkUnreachable}) moves the RW group on; a
     * broker that refuses the session (user, SSL mode, TLS) ends it with that error, as core's
     * reconnect() does. A refusing read candidate is passed over with a warning: core never dials
     * it.
     *
     * <p>A listed candidate is dialed only by the caller that claims its probe, and the claim is
     * taken right before that dial: a candidate the loop never reaches keeps its window for another
     * caller. With {@code dialHeldLast} a held one is dialed after the rest instead of skipped.
     */
    BindResult openFirstReachablePerGroup(
            final List<List<Endpoint>> groups,
            final String groupLabel,
            final Set<String> excludeEndpointIds,
            final int maxAttemptsPerGroup,
            final boolean dialHeldLast)
            throws SQLException {
        return openFirstReachablePerGroup(
                groups, groupLabel, excludeEndpointIds, maxAttemptsPerGroup, dialHeldLast, null);
    }

    /** As above, recording each failed dial by endpoint id in {@code failures} when given. */
    private BindResult openFirstReachablePerGroup(
            final List<List<Endpoint>> groups,
            final String groupLabel,
            final Set<String> excludeEndpointIds,
            final int maxAttemptsPerGroup,
            final boolean dialHeldLast,
            final Map<String, SQLException> failures)
            throws SQLException {
        checkNotReleased(); // before claiming any probe, which other sessions wait on
        SQLException firstFailure = null;

        StringBuilder tried = new StringBuilder();
        // One endpoint can legitimately appear in two tiers (a degenerate topology, or a home that
        // is also listed as a sibling); dialing it twice would burn a second group's budget on a
        // host already known to be failing.
        Set<String> dialed = new HashSet<String>();
        final List<Endpoint> held = new ArrayList<Endpoint>();

        // The pass after the last group dials the held candidates, ungated.
        for (int g = 0; g <= groups.size(); g++) {
            final boolean heldPass = g == groups.size();
            final List<Endpoint> group = heldPass ? held : groups.get(g);
            if (group == null || group.isEmpty()) {
                continue;
            }

            int attempts = 0;

            for (int i = 0; i < group.size(); i++) {
                Endpoint ep = group.get(i);

                if (excludeEndpointIds != null && excludeEndpointIds.contains(ep.getId())) {
                    continue;
                }

                // Budget BEFORE the dedup mark: the candidate that exhausts a tier's budget was
                // never dialed, so marking it here would retire it for every later tier too -- a
                // tier holding it with budget of its own would skip it and the session could report
                // brokerGroupExhausted while that endpoint was up.
                if (maxAttemptsPerGroup > 0 && attempts >= maxAttemptsPerGroup) {
                    break;
                }

                if (dialed.contains(ep.getId())) {
                    continue;
                }

                // A read leg reaching the write endpoint shares the write connection: a second one
                // there would take its place and close it, session and all (r7 M2).
                if ("RO".equals(groupLabel) && isWriteEndpoint(ep)) {
                    final Connection write = openWriteConnection();
                    if (write == null || unreachFilter.isUnreachable(ep)) {
                        continue;
                    }
                    dialed.add(ep.getId());
                    attempts++;
                    return new BindResult(ep, write);
                }

                if (!heldPass
                        && unreachFilter.isUnreachable(ep)
                        && !backoff.tryClaimProbe(ep.getId(), System.nanoTime())) {
                    if (dialHeldLast) {
                        held.add(ep);
                    }
                    continue;
                }

                dialed.add(ep.getId());
                attempts++;

                if (tried.length() > 0) {
                    tried.append(", ");
                }
                tried.append(ep.getId());

                try {
                    Connection conn = openConnection(ep);
                    unreachFilter.markReachable(ep);
                    return new BindResult(ep, conn);
                } catch (SQLException ex) {
                    if ("RW".equals(groupLabel)
                            && !UnreachableEndpoints.shouldMarkUnreachable(ex)) {
                        throw ex;
                    }
                    noteDialFailure(ep, ex, groupLabel, "trying next candidate");
                    if (failures != null) {
                        failures.put(ep.getId(), ex);
                    }
                    if (firstFailure == null) {
                        firstFailure = ex;
                    }
                }
            }
        }

        if (tried.length() == 0) {
            throw LbExceptions.brokerCandidatesFiltered(
                    groupLabel, "exclude/maxAttempts filters removed all candidates");
        }

        throw LbExceptions.brokerGroupExhausted(groupLabel, tried.toString(), firstFailure);
    }

    private boolean isWriteEndpoint(final Endpoint ep) {
        return sessRwEp != null && sessRwEp.getId().equals(ep.getId());
    }

    /** The write leg's connection, or {@code null} when it is closed or not there. */
    private Connection openWriteConnection() {
        final Connection rw = sessRwEp == null ? null : connsByEpId.get(sessRwEp.getId());
        try {
            return rw != null && !rw.isClosed() ? rw : null;
        } catch (SQLException unreadable) {
            return null;
        }
    }

    /**
     * Records a failed dial, the ladder's and a read leg's reopen alike. A broker that cannot be
     * reached joins the unreachable list and starts its probe window, so no session dials it again
     * before the probe; one that refused the session is up, and is only logged.
     *
     * @param next what the caller does next, for the record
     */
    private void noteDialFailure(
            final Endpoint ep, final SQLException ex, final String groupLabel, final String next)
            throws SQLException {
        if (!UnreachableEndpoints.shouldMarkUnreachable(ex)) {
            // Per endpoint and code: every new session dials it again.
            LbLogDedup.warn(
                    LOGGER,
                    logContext,
                    "CONNECT_REFUSED|" + ep.getId() + "|" + ex.getErrorCode(),
                    "LB CONNECT REFUSED ["
                            + groupLabel
                            + "] endpoint="
                            + ep.getId()
                            + " is up but refused the session -> "
                            + next
                            + " | cause: "
                            + causeOf(ex));
            return;
        }
        if (unreachFilter.markUnreachable(ep, ex)) {
            unreachFilter.healthCheckConnectsAs(config.buildPhysicalJdbcSpec(clientInfo, ep));
        }
        backoff.startWindow(ep.getId(), System.nanoTime());
        // Surface WHY this candidate was skipped (otherwise swallowed unless all fail), so a
        // fallback onto a non-master RW is traceable to its root connect failure. FINE, not
        // WARNING: skipping a candidate is the ladder working as designed, and the outcome that
        // matters - which endpoint the session ended up on - is already a WARNING from the
        // BIND/FAILOVER record.
        LbLog.fine(
                LOGGER,
                logContext,
                "LB CONNECT FAILED ["
                        + groupLabel
                        + "] endpoint="
                        + ep.getId()
                        + " -> "
                        + next
                        + " | cause: "
                        + causeOf(ex));
    }

    public synchronized Endpoint getSessionEndpoint(final SessionLeg leg) {
        if (leg == null) {
            throw new IllegalArgumentException("SessionLeg must not be null");
        }

        switch (leg) {
            case RW:
                return sessRwEp;
            case RO:
                return sessRoEp;
            default:
                throw new IllegalStateException("Unsupported session leg: " + leg);
        }
    }

    public synchronized Connection boundConnection(final SessionLeg leg) {
        Endpoint ep = getSessionEndpoint(leg);
        return ep == null ? null : connsByEpId.get(ep.getId());
    }

    public LegBinding binding() {
        return binding;
    }

    /**
     * Publishes the legs at the end of every public method that changes them, so a reader without
     * this monitor never sees a change half done.
     */
    private void publishBinding() {
        binding =
                sessRwEp == null ? LegBinding.UNBOUND : new LegBinding(sessRwEp, sessRoEp, roOnRw);
        publishRwSocket();
    }

    /** Asks core for the write connection's socket only when that connection changed. */
    private void publishRwSocket() {
        final Connection rw = sessRwEp == null ? null : connsByEpId.get(sessRwEp.getId());
        if (rw == rwSocketOf) {
            return;
        }
        rwSocketOf = rw;
        rwSocket = socketOf(rw);
        rwMetaData = metaDataOf(rw);
    }

    private static DatabaseMetaData metaDataOf(final Connection physical) {
        if (physical == null) {
            return null;
        }
        try {
            return physical.getMetaData(); // core asks no server for it
        } catch (SQLException closed) {
            return null;
        } catch (RuntimeException stub) {
            return null;
        }
    }

    private static UConnection socketOf(final Connection physical) {
        if (!(physical instanceof CUBRIDConnection)) {
            return null;
        }
        try {
            return ((CUBRIDConnection) physical).getUConnection();
        } catch (SQLException closed) {
            return null;
        } catch (RuntimeException stub) {
            return null; // a stub connection may not carry a UConnection at all
        }
    }

    /** {@inheritDoc} */
    public boolean isReadOnRwConnection() {
        return binding.isReadOnRwFallback();
    }

    public synchronized boolean isRwTxOpenOnServer() {
        final Boolean open = rwTxReport();
        return open == null || open.booleanValue();
    }

    public synchronized boolean isRwTxReportedOpen() {
        return Boolean.TRUE.equals(rwTxReport());
    }

    /** The write connection's last reply on an open transaction, or null when unreadable. */
    private Boolean rwTxReport() {
        if (sessRwEp == null) {
            return null;
        }

        Connection rw = connsByEpId.get(sessRwEp.getId());
        if (!(rw instanceof CUBRIDConnection)) {
            return null;
        }

        try {
            UConnection u = ((CUBRIDConnection) rw).getUConnection();
            return u == null ? null : Boolean.valueOf(u.isActive());
        } catch (SQLException unreadable) {
            return null;
        } catch (RuntimeException unreadable) {
            return null; // a stub connection may not carry a UConnection at all
        }
    }

    /**
     * Pool health probe for {@code Connection.isValid()}. Checks only the bound RW physical
     * connection, which every session has (RW-only sessions and the {@code roOnRw} fallback both
     * read on it). RO/SO are deliberately not probed: a session whose RO is down still serves reads
     * on RW and re-binds RO lazily on the read path ({@link #restoreRoIfRecovered()}), so a down RO
     * must not make the pool discard an otherwise usable connection.
     *
     * <p><b>Structural only: it does not call {@code isValid()} on the physical connection.</b> The
     * vendor's {@code isValid()} answers "does the broker still hold a CAS for my (pid, session
     * id)", which is not "can this connection still do work". Under {@code KEEP_CONNECTION=AUTO}
     * the broker reclaims an idle CAS beyond {@code MIN_NUM_APPL_SERVER} after {@code TIME_TO_KILL}
     * (default 30s), and from then on {@code isValid()} reports false for a healthy connection that
     * simply reconnects on its next statement. Trusting it cost a whole pool: HikariCP validates on
     * borrow, so the first request after a quiet spell rebuilt most of the pool while the
     * application saw no error. This is not LB-specific; LB just meets it more often, because a
     * read-mostly session leaves its RW leg idle.
     *
     * <p>So the probe answers only what it can answer honestly: is this session structurally
     * intact. Real liveness is the failover machinery's job - the RW leg heals through {@link
     * #recoverRw} and {@link #restoreRwIfRecovered()}, and a genuinely dead RW surfaces on the next
     * write. This never opens, replaces, or heals a connection, and it returns {@code true} when no
     * RW is bound yet, so a not-yet-initialized session is not evicted.
     *
     * <p><b>Contention:</b> this method is {@code synchronized} on the session monitor, which
     * {@code bindSessionWithReadTarget}/{@code recoverRw}/{@code recoverRo} hold while connecting
     * in {@code openFirstReachable} (up to the connect timeout). A pool validation thread calling
     * this during a failover blocks until that connect returns - acceptable under one user per
     * session, but a known trade-off.
     *
     * <p>No timeout parameter: {@code Connection.isValid(int)} has one because a driver is expected
     * to validate over the wire, and this does not. Taking one would advertise a network probe that
     * never happens.
     *
     * @return {@code true} when the bound RW connection is still open (or nothing is bound yet)
     */
    public synchronized boolean isBoundRwSocketOpen() {
        if (sessRwEp == null) {
            return true;
        }

        Connection rw = connsByEpId.get(sessRwEp.getId());
        if (rw == null) {
            return true;
        }

        try {
            if (rw.isClosed()) {
                logPoolProbeFailed("physical connection already closed", rw, null);
                return false;
            }
            return true;
        } catch (SQLException e) {
            logPoolProbeFailed("isClosed() threw", rw, e);
            return false;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every connection this session closes leaves {@code connsByEpId} first, so a closed one
     * still there was closed under it. Only the write leg's connection counts, as the one core has;
     * a read leg on its own connection is replaced instead (see ensureConn).
     *
     * <p>An open write socket answers without a lock: {@code cancel()} asks this through {@code
     * Statement.isClosed()} while another thread's statement holds the connection, or a failover
     * holds this session to dial, and core's {@code cancel()} waits for neither.
     */
    public boolean isLegClosedUnderneath() {
        if (legClosedUnderneath) {
            return true;
        }
        final UConnection socket = rwSocket;
        if (socket != null && !socket.isClosed()) {
            return false;
        }
        synchronized (this) {
            Connection rwPhysical = sessRwEp == null ? null : connsByEpId.get(sessRwEp.getId());
            if (rwPhysical != null) {
                noteIfClosedUnderneath(rwPhysical);
            }
        }
        return legClosedUnderneath;
    }

    public UConnection publishedWriteSocket() {
        return rwSocket;
    }

    public DatabaseMetaData publishedWriteMetaData() {
        return rwMetaData;
    }

    private void noteIfClosedUnderneath(final Connection physical) {
        try {
            if (physical.isClosed()) {
                legClosedUnderneath = true;
            }
        } catch (SQLException e) {
            legClosedUnderneath = true;
        }
    }

    /**
     * The physical connection as the vendor describes itself — {@code CUBRIDConnection.toString()}
     * is {@code (casIp:casPort, casId, casProcessId)}, the identity the broker matches on. Falls
     * back to the class name rather than printing a bare "null" for a stub/proxy whose {@code
     * toString} gives nothing: {@code rwConn=null} would read as "the connection was null", which
     * is a different (and already-handled) condition.
     */
    private static String describeConn(final Connection conn) {
        if (conn == null) {
            return "<none>";
        }
        String described;
        try {
            described = conn.toString();
        } catch (RuntimeException ignored) {
            described = null; // a diagnostic must never be the thing that fails
        }
        return described == null || described.length() == 0 ? conn.getClass().getName() : described;
    }

    /**
     * Says which physical leg failed the pool's health probe, and what the pool will do about it.
     *
     * <p>Worth a warning because the consequence is otherwise invisible: the pool discards this
     * logical connection and opens a new one, with no error reaching the application, and a whole
     * pool can recycle this way. Bounded by pool size, not by time - a connection that fails the
     * probe is discarded at once, so this logs at most once per connection per recycle.
     *
     * <p>Since the probe became structural ({@link #isBoundRwSocketOpen}) this fires only for a
     * genuinely closed socket. A burst of them means something is closing RW connections underneath
     * the pool; it no longer fires when a broker reclaims an idle CAS.
     *
     * <p>The probe covers the RW leg only, so a failure here says nothing about the read leg
     * (logged alongside for that reason), and {@code CUBRIDConnection.toString()} carries {@code
     * (casIp:casPort, casId, casProcessId)} so the socket can be matched against the broker's CAS
     * table.
     */
    private void logPoolProbeFailed(
            final String why, final Connection rw, final SQLException cause) {
        LbLogDedup.warn(
                LOGGER,
                logContext,
                "POOL_PROBE|" + (sessRwEp == null ? "?" : sessRwEp.getId()) + "|" + why,
                "LB POOL PROBE [RW] endpoint="
                        + (sessRwEp == null ? "?" : sessRwEp.getId())
                        + " "
                        + why
                        + " -> reporting this session dead; the pool will discard and recreate it"
                        + " | rwConn="
                        + describeConn(rw)
                        + " | readLeg="
                        + (sessRoEp == null ? "?" : sessRoEp.getId())
                        + (roOnRw ? " (on the RW connection)" : "")
                        + (cause == null ? "" : " | cause: " + causeOf(cause)));
    }

    private void releaseBindings() {
        closePrepLocked();
        closeConnsLocked();
        publishBinding();
    }

    public synchronized void releasePreparedStatements() {
        closePrepLocked();
    }

    public synchronized void releasePhysicalConnections() {
        released = true;
        releaseBindings();
    }

    /**
     * A closed session dials nothing: a recovery or failback that reaches the monitor after the
     * close would open a leg that nobody closes.
     */
    private void checkNotReleased() throws SQLException {
        if (released) {
            throw LbExceptions.connectionClosed();
        }
    }

    public synchronized PreparedStatement prepareStatement(
            final Endpoint endpoint, final String sql, final String ownerId) throws SQLException {
        return prepareStatement(endpoint, sql, ownerId, Statement.NO_GENERATED_KEYS);
    }

    public synchronized PreparedStatement prepareStatement(
            final Endpoint endpoint,
            final String sql,
            final String ownerId,
            final int autoGeneratedKeys)
            throws SQLException {
        return prepareOwned(
                endpoint,
                sql,
                ownerId,
                autoGeneratedKeys,
                ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY,
                null);
    }

    public synchronized PreparedStatement prepareStatement(
            final Endpoint endpoint,
            final String sql,
            final String ownerId,
            final int resultSetType,
            final int resultSetConcurrency,
            final int resultSetHoldability)
            throws SQLException {
        return prepareOwned(
                endpoint,
                sql,
                ownerId,
                Statement.NO_GENERATED_KEYS,
                resultSetType,
                resultSetConcurrency,
                Integer.valueOf(resultSetHoldability));
    }

    /** A null {@code resultSetHoldability} takes the connection's, as core's 1-arg prepare does. */
    private PreparedStatement prepareOwned(
            final Endpoint endpoint,
            final String sql,
            final String ownerId,
            final int autoGeneratedKeys,
            final int resultSetType,
            final int resultSetConcurrency,
            final Integer resultSetHoldability)
            throws SQLException {
        if (endpoint == null) {
            throw LbExceptions.internalState("missing endpoint for prepare");
        }
        // Key by owning logical PS, so two logical PreparedStatements with the same SQL do not
        // share one physical PS (which would cross-clobber parameters, ResultSets and batches).
        // Re-executing the same logical PS still hits the cache (same owner + SQL). The owner is
        // unique per logical PS, so it also tells a RETURN_GENERATED_KEYS prepare from a plain one,
        // and a scrollable prepare from a forward-only one. A null SQL is not cached: core refuses
        // it below, as on a core connection.
        final String key =
                sql == null
                        ? null
                        : endpoint.getId()
                                + "|"
                                + owner(ownerId)
                                + "|"
                                + PreparedSql.normalizeForCacheKey(sql);

        PreparedStatement cached = key == null ? null : prepByKey.get(key);
        if (cached != null) {
            if (isCachedPrepUsable(cached)) {
                return cached;
            }
            prepByKey.remove(key);
        }

        Connection physical = ensureConn(endpoint);

        // A logical statement's holdability was fixed when it was created, so the physical
        // prepare carries it rather than the leg's current one.
        PreparedStatement ps;
        if (autoGeneratedKeys == Statement.RETURN_GENERATED_KEYS) {
            ps = physical.prepareStatement(sql, autoGeneratedKeys);
        } else if (resultSetHoldability == null) {
            ps = physical.prepareStatement(sql);
        } else {
            ps =
                    prepareWithRsProps(
                            physical,
                            sql,
                            resultSetType,
                            resultSetConcurrency,
                            resultSetHoldability.intValue());
        }
        prepByKey.put(key, ps);
        trackPrepCacheGrowth();

        return ps;
    }

    private static PreparedStatement prepareWithRsProps(
            final Connection physical,
            final String sql,
            final int resultSetType,
            final int resultSetConcurrency,
            final int resultSetHoldability)
            throws SQLException {
        try {
            return physical.prepareStatement(
                    sql, resultSetType, resultSetConcurrency, resultSetHoldability);
        } catch (SQLFeatureNotSupportedException ex) {
            // Same as the Statement provider: only a statement that took the connection's HOLD
            // is refused here, and core's 3-arg prepare takes it without the check.
            return physical.prepareStatement(sql, resultSetType, resultSetConcurrency);
        }
    }

    private static String owner(final String ownerId) {
        return ownerId == null ? SHARED_PREP_OWNER : ownerId;
    }

    private static boolean isCachedPrepUsable(final PreparedStatement ps) throws SQLException {
        if (ps == null || ps.isClosed()) {
            return false;
        }

        Connection conn = ps.getConnection();
        return conn == null || !conn.isClosed();
    }

    /**
     * Closes only the physical prepared statements owned by one logical PreparedStatement. Wired to
     * {@code LBPreparedStatement.close()} so closing one logical PS does not destroy the cached
     * physical PS (and open ResultSets) of other logical PS on the same connection. Closing the
     * connection releases all of them ({@link #releasePreparedStatements()}).
     */
    public void closePrepForOwner(final String ownerId) throws SQLException {
        final String owner = owner(ownerId);
        final List<PreparedStatement> owned;
        synchronized (this) {
            owned =
                    takePrepWhere(
                            new PrepKeyMatcher() {
                                public boolean matches(final String key) {
                                    return owner.equals(ownerSegment(key));
                                }
                            });
        }
        // Closed outside the lock: one whose result is still open commits, as in core, and a read
        // leg's commit reaches the other legs only when LB is not holding this lock.
        for (int i = 0; i < owned.size(); i++) {
            closeQuietly(owned.get(i));
        }
    }

    /** Predicate over prep cache keys for {@link #removePrepWhere}. */
    private interface PrepKeyMatcher {
        boolean matches(String key);
    }

    /** Removes and quietly closes every prep cache entry whose key matches {@code matcher}. */
    private void removePrepWhere(final PrepKeyMatcher matcher) throws SQLException {
        final List<PreparedStatement> removed = takePrepWhere(matcher);
        for (int i = 0; i < removed.size(); i++) {
            closeQuietly(removed.get(i));
        }
    }

    private List<PreparedStatement> takePrepWhere(final PrepKeyMatcher matcher) {
        List<String> keysToRemove = new ArrayList<String>();
        for (String key : prepByKey.keySet()) {
            if (matcher.matches(key)) {
                keysToRemove.add(key);
            }
        }

        List<PreparedStatement> removed = new ArrayList<PreparedStatement>();
        for (int i = 0; i < keysToRemove.size(); i++) {
            removed.add(prepByKey.remove(keysToRemove.get(i)));
        }
        return removed;
    }

    /** The owner segment of a "{@code endpointId|ownerId|cacheKey}" prep cache key. */
    private static String ownerSegment(final String key) {
        int firstBar = key.indexOf('|');
        if (firstBar < 0) {
            return SHARED_PREP_OWNER;
        }
        int secondBar = key.indexOf('|', firstBar + 1);
        if (secondBar < 0) {
            return SHARED_PREP_OWNER;
        }
        return key.substring(firstBar + 1, secondBar);
    }

    public synchronized Connection getPhyConn(final Endpoint endpoint) throws SQLException {
        if (endpoint == null) {
            throw LbExceptions.internalState("missing endpoint for connection lookup");
        }

        return ensureConn(endpoint);
    }

    private Connection ensureConn(final Endpoint endpoint) throws SQLException {
        Connection physical = connsByEpId.get(endpoint.getId());
        if (physical != null && sessRwEp != null && physical == connsByEpId.get(sessRwEp.getId())) {
            noteIfClosedUnderneath(physical);
        }
        // Core fails every call on a connection its network timeout closed. Reopening the write
        // leg ran the next statement in a new server session, a transaction seeming to go on
        // (ISSUE-24).
        if (legClosedUnderneath) {
            throw LbExceptions.connectionClosed();
        }
        // A read leg on its own connection is on a node core never reads from, and holds no
        // transaction (one keeps every statement on RW), so a closed one is replaced.
        if (physical != null && physical.isClosed()) {
            connsByEpId.remove(endpoint.getId());
            dropPrepForEp(endpoint.getId());
            physical = null;
        }
        if (physical != null) {
            return physical;
        }

        if (isSessionLeg(endpoint)) {
            final boolean readLeg = !endpoint.equals(sessRwEp);
            // As the ladder and core's reconnect skip a host listed unreachable: only the session
            // that claims its probe dials it, and the others move their read leg at once.
            if (readLeg
                    && unreachFilter.isUnreachable(endpoint)
                    && !backoff.tryClaimProbe(endpoint.getId(), System.nanoTime())) {
                throw LbExceptions.readLegUnreachable(endpoint.getId());
            }
            try {
                physical = openConnection(endpoint);
            } catch (SQLException dialFailed) {
                // A read leg that cannot be reopened is lost, and the caller moves it. Recorded as
                // the ladder records a dial, so no session dials the node again before its probe.
                if (readLeg) {
                    noteDialFailure(endpoint, dialFailed, "RO", "the read leg moves");
                }
                throw dialFailed;
            }
            if (readLeg) {
                unreachFilter.markReachable(endpoint);
            }
            connsByEpId.put(endpoint.getId(), physical);
            publishRwSocket(); // when it was the write leg that was opened
            return physical;
        }

        throw LbExceptions.physicalNotBound(endpoint.getId());
    }

    private boolean isSessionLeg(final Endpoint endpoint) {
        if (endpoint == null || sessRwEp == null) {
            return false;
        }

        if (endpoint.equals(sessRwEp)) {
            return true;
        }

        return sessRoEp != null && endpoint.getId().equals(sessRoEp.getId());
    }

    /**
     * Applies the autocommit mode, write leg first: its outcome is the session's, and a refusal
     * there leaves both legs as they were. A read leg that cannot follow is dropped rather than
     * left in the other mode; it reopens in the session's mode on the next read.
     */
    public synchronized void applyPhyAutoCommit(final boolean autoCommit) throws SQLException {
        if (sessRwEp == null) {
            return;
        }

        Connection rwPhysical = connsByEpId.get(sessRwEp.getId());
        Connection roPhysical = separateRoPhysicalOrNull(rwPhysical);
        if (rwPhysical != null) {
            rwPhysical.setAutoCommit(autoCommit);
        }
        if (roPhysical == null) {
            return;
        }

        try {
            roPhysical.setAutoCommit(autoCommit);
        } catch (SQLException refused) {
            connsByEpId.remove(sessRoEp.getId());
            dropPrepForEp(sessRoEp.getId());
            if (!connInUseElsewhere(roPhysical)) {
                closeQuietly(roPhysical);
            }
            LbLog.warn(
                    LOGGER,
                    logContext,
                    "LB AUTOCOMMIT [RO]: read leg refused autoCommit="
                            + autoCommit
                            + "; dropped, reopens in the session's mode | readLeg="
                            + sessRoEp.getId()
                            + " | cause: "
                            + causeOf(refused));
        }
    }

    public synchronized void applyToOpenReadLeg(final String opDesc, final SessionStateApplier op)
            throws SQLException {
        if (sessRwEp == null) {
            return;
        }

        Connection roPhysical = separateRoPhysicalOrNull(connsByEpId.get(sessRwEp.getId()));
        if (roPhysical == null) {
            return;
        }

        try {
            op.applyTo(roPhysical);
        } catch (SQLException refused) {
            if (!UnreachableEndpoints.shouldMarkUnreachable(refused)
                    && !UnreachableEndpoints.isTimeout(refused)
                    && !roPhysical.isClosed()) {
                throw refused;
            }
            connsByEpId.remove(sessRoEp.getId());
            try {
                dropPrepForEp(sessRoEp.getId());
            } catch (SQLException closeFailed) {
                // The leg is dropped either way; its statements die with the connection below.
            }
            if (!connInUseElsewhere(roPhysical)) {
                closeQuietly(roPhysical);
            }
            LbLog.warn(
                    LOGGER,
                    logContext,
                    "LB SESSION SET [RO]: read leg lost during "
                            + opDesc
                            + "; dropped, reopens with the session state | readLeg="
                            + sessRoEp.getId()
                            + " | cause: "
                            + causeOf(refused));
        }
    }

    /** One operation applied to a single physical leg. */
    private interface LegOperation {
        void apply(Connection physical) throws SQLException;
    }

    /**
     * Applies one operation to BOTH session legs, the read leg even when the write leg failed, so
     * neither leg is skipped as collateral damage of the other's failure. The write-leg failure is
     * what the caller sees; a read-leg failure masked by it is attached to it as suppressed, and
     * logged. A read-leg failure alone drops that leg instead: the write leg's outcome is the
     * session's, as core's one connection's is.
     *
     * @param logTag the {@code "LB ..."} prefix identifying the operation in the warnings
     * @param opDesc how the operation reads in the warnings, e.g. {@code "commit"}
     * @param op the operation to run on each leg
     * @throws SQLException the write-leg failure
     */
    private void applyToBothLegs(final String logTag, final String opDesc, final LegOperation op)
            throws SQLException {
        if (sessRwEp == null) {
            return;
        }

        final Connection rwPhysical = connsByEpId.get(sessRwEp.getId());
        final Connection roPhysical = separateRoPhysicalOrNull(rwPhysical);

        SQLException rwFailure = null;
        if (rwPhysical != null) {
            try {
                op.apply(rwPhysical);
            } catch (SQLException failure) {
                rwFailure = failure;
            }
        }

        if (roPhysical != null) {
            try {
                op.apply(roPhysical);
            } catch (SQLException roFailure) {
                if (rwFailure == null) {
                    connsByEpId.remove(sessRoEp.getId());
                    dropPrepForEp(sessRoEp.getId());
                    if (!connInUseElsewhere(roPhysical)) {
                        closeQuietly(roPhysical);
                    }
                    LbLog.warn(
                            LOGGER,
                            logContext,
                            logTag
                                    + " [RO]: "
                                    + opDesc
                                    + " failed on the read leg after the write leg succeeded;"
                                    + " dropped, reopens on the next read | readLeg="
                                    + sessRoEp.getId()
                                    + " | cause: "
                                    + causeOf(roFailure));
                    return;
                }
                if (roFailure != rwFailure) {
                    rwFailure.addSuppressed(roFailure);
                }
                LbLog.warn(
                        LOGGER,
                        logContext,
                        logTag
                                + " [RO]: "
                                + opDesc
                                + " failed on the read leg while the write leg was already failing;"
                                + " reporting the write failure | readLeg="
                                + (sessRoEp == null ? "?" : sessRoEp.getId())
                                + " | cause: "
                                + causeOf(roFailure));
            }
        }

        if (rwFailure != null) {
            throw rwFailure;
        }
    }

    public synchronized void commitPhyTx() throws SQLException {
        endPhyTx(true);
    }

    public synchronized void rollbackPhyTx() throws SQLException {
        endPhyTx(false);
    }

    /**
     * Ends the physical transaction on BOTH legs, even when the first one fails.
     *
     * <p>The RW leg used to run first and unguarded, so anything it threw skipped the RO leg. A
     * skipped rollback is the dangerous one: the read leg keeps an open transaction on the slave,
     * pinning old versions there for as long as the session lives. The RW failure is still what the
     * caller sees, with an RO failure it masked attached; an RO failure alone drops the read leg
     * ({@link #applyToBothLegs}).
     *
     * <p>Reaching the RO leg with an open transaction takes an autocommit-mode prepare on the read
     * endpoint, because manual-commit pins routing to RW ({@code
     * SessionRoutingState.shouldRouteToRw}). That makes the window narrow, not absent.
     *
     * @param commit {@code true} to commit both legs, {@code false} to roll both back
     */
    private void endPhyTx(final boolean commit) throws SQLException {
        applyToBothLegs(
                "LB TX END",
                commit ? "commit" : "rollback",
                new LegOperation() {
                    public void apply(final Connection physical) throws SQLException {
                        if (commit) {
                            physical.commit();
                        } else {
                            physical.rollback();
                        }
                    }
                });
    }

    /**
     * The separate RO physical connection to also commit/rollback, or null. Manual-commit sets
     * autoCommit=false on the RO connection too, so a read routed there opens a
     * transaction/snapshot that the logical commit/rollback must close, or it lingers on the slave
     * for the session's life. Returns null when RO reuses the RW connection (roOnRw), which the RW
     * leg already handled.
     */
    private Connection separateRoPhysicalOrNull(final Connection rwPhysical) {
        if (sessRoEp == null) {
            return null;
        }
        Connection roPhysical = connsByEpId.get(sessRoEp.getId());
        return roPhysical != rwPhysical ? roPhysical : null;
    }

    public String getRoFallbackReason() {
        if (binding.isReadOnRwFallback()) {
            return RO_PHYSICAL_FAILOVER_REASON;
        }

        return FallbackReason.NONE;
    }

    /**
     * Propagate a successful (re)bind: clear the JCI unreachable entry so other sessions stop
     * excluding the endpoint, and re-arm the backoff so its next probe needs no wait.
     */
    private void markRecovered(final Endpoint endpoint) {
        unreachFilter.markReachable(endpoint);
        backoff.reset(endpoint.getId());
    }

    public synchronized PhysicalRecoveryResult recoverRw(final PhysicalRecoveryContext ctx)
            throws SQLException {
        try {
            return recoverRwLocked(ctx);
        } finally {
            publishBinding();
        }
    }

    private PhysicalRecoveryResult recoverRwLocked(final PhysicalRecoveryContext ctx)
            throws SQLException {
        if (ctx == null) {
            throw new IllegalArgumentException("PhysicalRecoveryContext must not be null");
        }

        if (ctx.isTxActive()) {
            throw LbExceptions.failoverTxForbidden("RW");
        }

        if (ctx.getFailedLeg() != SessionLeg.RW) {
            throw new IllegalArgumentException(
                    "recoverRw requires failedLeg RW, got " + ctx.getFailedLeg());
        }

        Endpoint failed = ctx.getFailedEndpoint();
        EndpointTopology topology = ctx.getTopology();
        List<Endpoint> order = failoverOrder(failed, topology, FailoverGroup.RW);
        Set<String> exclude = excludedIdsWith(ctx.getExcludeEndpointIds(), failed);

        // Single-RW topology: the failed endpoint is the only RW candidate, so hard-excluding it
        // leaves nothing and runtime recovery could never succeed - the session would depend on a
        // pool rebind, stranding RW even after a transient blip. RO has roOnRw as a last resort, RW
        // has no such fallback. So allow ONE reconnect attempt to the failed endpoint: the connect
        // is itself the reachability probe, so a truly down master still fails fast. This relaxes
        // only the single-candidate case; with other RW endpoints an explicit ctx exclude holds.
        if (order.size() == 1 && exclude.contains(failed.getId())) {
            exclude.remove(failed.getId());
        }

        // Every RW candidate is tried (budget 0), NOT capped by the runtime-failover max attempts
        // per group. The RW candidates form a single group, so a budget of 1 meant one dial per
        // recovery: with three or more RW endpoints, a session whose first live sibling also failed
        // to connect exhausted the group and never dialed the rest - brokerGroupExhausted while a
        // working RW broker was up. RO survives that cut because its ladder is split into tiers and
        // bottoms out at roOnRw; RW has neither, and a failed write is not re-executed. The bind
        // path already dials all RW candidates.
        BindResult bind = openFirstReachable(order, "RW", exclude, 0);

        // A master-read or RW-only read leg shared the failed connection: place it as a bind would.
        // Left on the failed endpoint, the next read dialed it again.
        final boolean readRidesOnRwEp =
                !roOnRw && sessRoEp != null && sessRoEp.getId().equals(failed.getId());
        replaceRwConn(failed, bind.endpoint, bind.connection);
        if (readRidesOnRwEp) {
            placeReadRidingRw(homeRwEp, topology, "FAILOVER");
        }
        markRecovered(bind.endpoint);
        recordFailover("RW", failed.getId(), bind.endpoint.getId());

        return new PhysicalRecoveryResult(bind.endpoint, SessionLeg.RW, null);
    }

    public synchronized PhysicalRecoveryResult recoverRo(final PhysicalRecoveryContext ctx)
            throws SQLException {
        return recoverRo(ctx, null);
    }

    synchronized PhysicalRecoveryResult recoverRo(
            final PhysicalRecoveryContext ctx, final String rwFallbackReasonOverride)
            throws SQLException {
        try {
            return recoverRoLocked(ctx, rwFallbackReasonOverride);
        } finally {
            publishBinding();
        }
    }

    private PhysicalRecoveryResult recoverRoLocked(
            final PhysicalRecoveryContext ctx, final String rwFallbackReasonOverride)
            throws SQLException {
        if (ctx == null) {
            throw new IllegalArgumentException("PhysicalRecoveryContext must not be null");
        }

        if (ctx.isTxActive()) {
            throw LbExceptions.failoverTxForbidden("RO");
        }

        if (ctx.getFailedLeg() != SessionLeg.RO) {
            throw new IllegalArgumentException(
                    "recoverRo requires failedLeg RO, got " + ctx.getFailedLeg());
        }

        Endpoint failed = ctx.getFailedEndpoint();
        EndpointTopology topology = ctx.getTopology();
        SQLException lastRoFailure = null;

        // The read leg always climbs its ladder here: reclaim home first, then same-role siblings,
        // then cross-role. The just-failed endpoint is in `exclude`, so the dial loop skips it.
        // Falls back to failed-seeded order when no home is recorded (legacy/simple binding).
        //
        // The ladder is passed as TIERS so the attempt budget applies per role group: spending it
        // on a dead sibling must not hide a live cross-role rung behind roOnRw (see
        // readCandidateTiers).
        List<List<Endpoint>> roTiers =
                homeReadEp != null
                        ? readCandidateTiers(homeReadEp, topology)
                        : Collections.singletonList(
                                failoverOrder(failed, topology, FailoverGroup.RO));
        Set<String> exclude = excludedIdsWith(ctx.getExcludeEndpointIds(), failed);
        try {
            BindResult bind =
                    openFirstReachablePerGroup(
                            roTiers, "RO", exclude, config.getRuntimeFailoverMaxAttempts(), false);
            replaceRoConn(failed, bind.endpoint, bind.connection, false);
            markRecovered(bind.endpoint);
            recordFailover("RO", failed.getId(), bind.endpoint.getId());
            return new PhysicalRecoveryResult(bind.endpoint, SessionLeg.RO, null);
        } catch (SQLException roFailure) {
            lastRoFailure = roFailure;
        }

        if (!config.isRoPhysicalFailoverToRw()) {
            if (lastRoFailure != null) {
                throw lastRoFailure;
            }
            throw LbExceptions.failoverExhausted("RO", "rwFallback=disabled", lastRoFailure);
        }

        return failoverRoToRw(
                failed,
                topology,
                lastRoFailure,
                rwFallbackReasonOverride != null
                        ? rwFallbackReasonOverride
                        : RO_PHYSICAL_FAILOVER_REASON);
    }

    private PhysicalRecoveryResult failoverRoToRw(
            final Endpoint failedRo,
            final EndpointTopology topology,
            final SQLException roFailureCause,
            final String fallbackReason)
            throws SQLException {
        Connection rwConn = null;
        Endpoint rwEndpoint = sessRwEp;

        if (rwEndpoint != null) {
            rwConn = connsByEpId.get(rwEndpoint.getId());
        }

        if (rwConn == null) {
            Endpoint preferredRw =
                    rwEndpoint != null
                            ? rwEndpoint
                            : (topology.getRwEndpoints().isEmpty()
                                    ? null
                                    : topology.getRwEndpoints().get(0));

            if (preferredRw == null) {
                throw LbExceptions.failoverRoRwFallbackFailed(roFailureCause);
            }

            List<Endpoint> rwOrder = failoverOrder(preferredRw, topology, FailoverGroup.RW);
            BindResult rwBind =
                    openFirstReachable(
                            rwOrder,
                            "RW",
                            Collections.<String>emptySet(),
                            config.getRuntimeFailoverMaxAttempts());
            rwEndpoint = rwBind.endpoint;
            rwConn = rwBind.connection;
            putConnClosingDisplaced(rwEndpoint.getId(), rwConn);
            sessRwEp = rwEndpoint;
        }

        Connection previous = connsByEpId.get(failedRo.getId());
        connsByEpId.remove(failedRo.getId());
        dropPrepForEp(failedRo.getId());

        String logicalRoKey = sessRoEp != null ? sessRoEp.getId() : failedRo.getId();
        putConnClosingDisplaced(logicalRoKey, rwConn);
        setRoOnRw(true, rwEndpoint.getId(), "RO ladder exhausted at runtime");
        // Reads now share the RW connection: the last rung of the ladder. Counted as a failover to
        // the RW endpoint so the operator sees where the read went, and the roOnRw gauge rises too.
        recordFailover("RO", logicalRoKey, rwEndpoint.getId());

        if (previous != null && previous != rwConn && !connInUseElsewhere(previous)) {
            closeQuietly(previous);
        }

        return new PhysicalRecoveryResult(rwEndpoint, SessionLeg.RW, fallbackReason);
    }

    /**
     * Lazy read failback. While a session is displaced - its read leg failed over to a same-role
     * sibling, a cross-role endpoint, or onto the RW connection ({@code roOnRw}) - this checks
     * whether a strictly better read endpoint has recovered and rebinds the read role to it. The
     * candidate ladder is home-first ({@link #readCandidateOrder}), so a fully recovered topology
     * lands the session back on its weighted home and the readWeight distribution self-heals with
     * no pool recycling.
     *
     * <p>LB-JDBC runs no health-check thread, so failback is observed lazily on the read path,
     * through the probe gate of {@link #openFirstReachablePerGroup}.
     *
     * <p><b>Caller contract:</b> must not be called while a transaction is active - it can replace
     * the read connection and close the old one, destroying any open ResultSet. Unlike {@link
     * #recoverRo}/{@link #recoverRw} it takes no {@code ctx} and enforces no guard of its own; the
     * sole caller ({@code LoadBalanceConnection.maybeRestoreRoBinding}) gates it through {@code
     * shouldRouteToRw()}. Any new call site must uphold the same guard.
     *
     * @return the read endpoint now bound, or {@code null} when nothing changed (failback disabled,
     *     already at the best endpoint, none better reachable, or the reconnect failed)
     */
    public synchronized Endpoint restoreRoIfRecovered() throws SQLException {
        try {
            return restoreRoIfRecoveredLocked();
        } finally {
            publishBinding();
        }
    }

    private Endpoint restoreRoIfRecoveredLocked() throws SQLException {
        if (!config.isReadFailbackEnabled() || homeReadEp == null || sessTopo == null) {
            return null;
        }
        if (!isReadDisplaced()) {
            return null;
        }

        final List<Endpoint> order = readCandidateOrder(homeReadEp, sessTopo);

        // Current rung index in the ladder; roOnRw ranks below every real read rung.
        final int curIdx = roOnRw ? order.size() : rungRankOf(order, sessRoEp);

        // All endpoints strictly better than the current one. With the backoff bypass a candidate
        // may still be down (a claimed probe, not a JCI-cleared recovery), so probe the whole
        // sublist best-first: a single target would let a still-down higher endpoint starve a
        // genuinely recovered lower one every window.
        final List<Endpoint> targets =
                new ArrayList<Endpoint>(order.subList(0, Math.min(curIdx, order.size())));
        if (targets.isEmpty()) {
            return null; // already at the best rung
        }

        // Master-read session: its read home IS the RW endpoint (see bindSessionRwOnlyLocked).
        // Reuse the live RW connection instead of opening a second one to the same broker - the
        // second would land on the same connsByEpId key, displace the RW connection and close it,
        // so a read-path failback would tear down the write leg. Reuse also restores exactly the
        // bind-time state.
        final Endpoint bestRung = targets.get(0);
        if (sessRwEp != null && bestRung.getId().equals(sessRwEp.getId())) {
            final Endpoint reused = rebindReadOntoRwConn(bestRung);
            if (reused != null) {
                return reused;
            }
        }

        final BindResult bind;
        try {
            bind = openFirstReachable(targets, "RO", Collections.<String>emptySet(), 0);
        } catch (SQLException ex) {
            return null; // probes failed (still down); retry on a later read
        }

        final Endpoint previousReadKey = sessRoEp != null ? sessRoEp : homeReadEp;
        // Capture before replaceRoConn clears it: on a roOnRw session the read was on the RW leg,
        // that is the endpoint it climbed back FROM.
        final String fromId =
                roOnRw && sessRwEp != null ? sessRwEp.getId() : previousReadKey.getId();
        final boolean cameOffRw = roOnRw;
        replaceRoConn(previousReadKey, bind.endpoint, bind.connection, false);
        markRecovered(bind.endpoint);
        recordFailback("RO", fromId, bind.endpoint.getId());
        // Same visibility as the RW leg (see restoreRwIfRecovered): the read leg moving back is
        // otherwise invisible in the log, leaving metrics as the only way to tell a recovered
        // readWeight distribution from a still-displaced one.
        final boolean atHome = homeReadEp != null && bind.endpoint.equals(homeReadEp);
        LbLogDedup.warn(
                LOGGER,
                logContext,
                "FAILBACK|RO|" + fromId + "|" + bind.endpoint.getId(),
                "LB FAILBACK [RO]: "
                        + fromId
                        + " -> "
                        + bind.endpoint.getId()
                        + (cameOffRw ? " (read leg left the RW connection)" : "")
                        + (atHome
                                ? "  (weighted home recovered; readWeight distribution restored)"
                                : "  (climbed to a better rung; weighted home "
                                        + (homeReadEp == null ? "?" : homeReadEp.getId())
                                        + " still unreachable)"));
        return bind.endpoint;
    }

    /**
     * Lazy RW failback. The RW connection is rerouted when it is bound to a secondary RW broker
     * instead of the primary master. This occurs because the initial fallback in {@code
     * openFirstReachable} or a runtime {@link #recoverRw} redirected it while the master was
     * unreachable (broker down or CAS saturated: {@code CAS_ER_FREE_SERVER} also marks a host as
     * unreachable). RW has no priority hierarchy - the only preferred target is {@link
     * #getHomeRwEndpoint() the master}. Therefore, this method checks only the master endpoint and,
     * upon success, rebinds the RW connection (and the read connection as well, if reads are routed
     * over RW).
     *
     * <p>Without this mechanism, a rerouted session would continue writing to the secondary broker
     * for its entire lifetime, and only connection pool recycling ({@code maxLifetime}, evict)
     * could restore it to the primary master.
     *
     * <p>The reachability gate is the same probe gate as RO failback.
     *
     * <p><b>Caller contract:</b> like {@link #restoreRoIfRecovered()}, this method replaces the
     * active physical connection and closes the previous one, terminating any active resources on
     * it. Call it only at a safe boundary - when no statement is executing and no uncommitted
     * transaction exists since the last commit or rollback. {@code
     * LoadBalanceConnection.failbackRwIfStatementAllows} enforces this rule.
     *
     * @return the currently bound RW endpoint, or {@code null} if no change occurred (failback is
     *     disabled, already connected to master, master remains blocked, or the probe failed)
     * @throws SQLException if the rebind fails after opening the probe connection
     */
    public synchronized Endpoint restoreRwIfRecovered() throws SQLException {
        try {
            return restoreRwIfRecoveredLocked();
        } finally {
            publishBinding();
        }
    }

    private Endpoint restoreRwIfRecoveredLocked() throws SQLException {
        if (!config.isWriteFailbackEnabled() || homeRwEp == null || sessTopo == null) {
            return null;
        }
        if (!isRwDisplaced()) {
            return null;
        }

        // Mirror of rebindReadOntoRwConn: a master-read session's read leg may have returned home
        // first, in which case it already holds a live connection to this endpoint. Reuse it
        // instead
        // of opening a second one, which would land on the same connsByEpId key and close the read
        // leg's connection. Whenever both roles name one endpoint they must share one connection,
        // whichever leg gets there first.
        if (sessRoEp != null && sessRoEp.getId().equals(homeRwEp.getId())) {
            final Endpoint reused = rebindRwOntoReadConn(homeRwEp);
            if (reused != null) {
                return reused;
            }
        }

        final BindResult bind;
        try {
            bind =
                    openFirstReachable(
                            Collections.singletonList(homeRwEp),
                            "RW",
                            Collections.<String>emptySet(),
                            0);
        } catch (SQLException ex) {
            return null; // master still down (or still CAS-saturated); retry on a later boundary
        }

        final Endpoint from = sessRwEp;
        // RW-only / master-read sessions map the read role onto the RW endpoint id itself; that
        // logical key must move with the RW leg, otherwise reads stay keyed to the stranded node.
        final boolean readRidesOnRwEp = sessRoEp != null && sessRoEp.getId().equals(from.getId());
        replaceRwConn(from, bind.endpoint, bind.connection);
        if (readRidesOnRwEp) {
            // replaceRwConn re-published the connection under the old id for the roOnRw case; drop
            // that stale key (the connection itself lives on under the new RW id) and move the read
            // role, and its home when the read home was the RW endpoint, onto the master.
            connsByEpId.remove(from.getId());
            sessRoEp = bind.endpoint;
            if (homeReadEp != null && homeReadEp.getId().equals(from.getId())) {
                homeReadEp = bind.endpoint;
            }
        }
        markRecovered(bind.endpoint);
        recordFailback("RW", from.getId(), bind.endpoint.getId());
        LbLogDedup.warn(
                LOGGER,
                logContext,
                "FAILBACK|RW|" + from.getId() + "|" + bind.endpoint.getId(),
                "LB FAILBACK [RW]: "
                        + from.getId()
                        + " -> "
                        + bind.endpoint.getId()
                        + " (master recovered; RW leg returned to the master node)");
        return bind.endpoint;
    }

    /**
     * Mirror of {@link #rebindReadOntoRwConn}: rebinds the RW role onto the connection the read leg
     * already holds for the same endpoint, without opening anything.
     *
     * @param rwEp the master RW endpoint, which the read role is already bound to
     * @return {@code rwEp} when the RW role was rebound, or {@code null} when there is no usable
     *     connection to reuse (the caller then takes the normal probe path)
     * @throws SQLException if dropping the stale prepares of the displaced RW endpoint fails
     */
    private Endpoint rebindRwOntoReadConn(final Endpoint rwEp) throws SQLException {
        final Connection shared = connsByEpId.get(rwEp.getId());
        if (shared == null || shared.isClosed()) {
            return null;
        }

        final Endpoint from = sessRwEp;
        final Connection previous = connsByEpId.get(from.getId());
        connsByEpId.remove(from.getId());
        dropPrepForEp(from.getId());
        sessRwEp = rwEp;

        if (previous != null && previous != shared && !connInUseElsewhere(previous)) {
            closeQuietly(previous);
        }
        markRecovered(rwEp);
        recordFailback("RW", from.getId(), rwEp.getId());
        LbLogDedup.warn(
                LOGGER,
                logContext,
                "FAILBACK|RW|" + from.getId() + "|" + rwEp.getId(),
                "LB FAILBACK [RW]: "
                        + from.getId()
                        + " -> "
                        + rwEp.getId()
                        + " (master recovered; RW leg rejoined the read leg's connection on the master;"
                        + " reused, no new connection opened)");
        return rwEp;
    }

    /**
     * Rebinds the read role onto the live RW physical connection — the master-read state {@link
     * #bindSessionRwOnlyLocked} produces — without opening anything. {@code roOnRw} stays {@code
     * false} because for such a session the RW endpoint IS the weighted home, not a fallback rung.
     *
     * @param rwEp the RW endpoint, which is also this session's read home
     * @return {@code rwEp} when the read role was rebound, or {@code null} when there is no usable
     *     RW connection to reuse (the caller then takes the normal probe path)
     * @throws SQLException if dropping the stale read prepares fails
     */
    private Endpoint rebindReadOntoRwConn(final Endpoint rwEp) throws SQLException {
        final Connection rwConn = connsByEpId.get(rwEp.getId());
        if (rwConn == null || rwConn.isClosed()) {
            return null;
        }

        final Endpoint previousReadKey = sessRoEp != null ? sessRoEp : homeReadEp;
        final String fromId =
                roOnRw && sessRwEp != null ? sessRwEp.getId() : previousReadKey.getId();
        final Connection previous = connsByEpId.get(previousReadKey.getId());
        if (!previousReadKey.getId().equals(rwEp.getId())) {
            connsByEpId.remove(previousReadKey.getId());
            dropPrepForEp(previousReadKey.getId());
        }
        sessRoEp = rwEp;
        // Not a fallback any more: this session's read home IS the RW endpoint, so reads sharing
        // that connection is the intended placement.
        setRoOnRw(false, rwEp.getId(), "read home is the RW endpoint");

        if (previous != null && previous != rwConn && !connInUseElsewhere(previous)) {
            closeQuietly(previous);
        }
        markRecovered(rwEp);
        recordFailback("RO", fromId, rwEp.getId());
        LbLogDedup.warn(
                LOGGER,
                logContext,
                "FAILBACK|RO|" + fromId + "|" + rwEp.getId(),
                "LB FAILBACK [RO]: "
                        + fromId
                        + " -> "
                        + rwEp.getId()
                        + " (read leg returned to its home on the RW connection; reused, no new"
                        + " connection opened)");
        return rwEp;
    }

    /** A session's RW leg is displaced when it is not bound to the master RW endpoint. */
    public synchronized boolean isRwDisplaced() {
        if (sessRwEp == null || homeRwEp == null) {
            return false;
        }
        return !sessRwEp.getId().equals(homeRwEp.getId());
    }

    /**
     * The master RW endpoint this session should be bound to, or {@code null} when unbound.
     *
     * @return the home RW endpoint, or {@code null}
     */
    synchronized Endpoint getHomeRwEndpoint() {
        return homeRwEp;
    }

    /** A session is displaced when reads are not currently served by the weighted home endpoint. */
    public synchronized boolean isReadDisplaced() {
        if (roOnRw) {
            return true;
        }
        if (sessRoEp == null || homeReadEp == null) {
            return false;
        }
        return !sessRoEp.getId().equals(homeReadEp.getId());
    }

    /**
     * Best-first read candidate ladder anchored on {@code home}: home, then same-role siblings,
     * then cross-role. Slave ROs are the RO endpoints that are not replica SOs; replica SOs are the
     * REPL endpoints. Used by failover (the failed endpoint is skipped via {@code exclude}) and by
     * failback.
     *
     * <p><b>Each tier is rotated per session</b> ({@link #assignedLadderOffset()}). With several
     * slaves or replicas, every displaced session used to take the first entry of the tier in
     * declaration order, so one node absorbed the whole displaced share. The tier order itself is
     * untouched, so home still comes first and failback still climbs toward home.
     */
    private List<Endpoint> readCandidateOrder(
            final Endpoint home, final EndpointTopology topology) {
        final List<Endpoint> order = new ArrayList<Endpoint>();
        final List<List<Endpoint>> tiers = readCandidateTiers(home, topology);
        for (int i = 0; i < tiers.size(); i++) {
            appendNew(order, tiers.get(i));
        }
        return order;
    }

    /**
     * The same ladder as {@link #readCandidateOrder}, kept as SEPARATE TIERS: {@code [home]},
     * {@code [same-role siblings]}, {@code [cross-role]}. Empty tiers are kept so a caller can tell
     * "no sibling exists" from "the sibling failed".
     *
     * <p>Recovery needs the tier boundaries, because {@link
     * LoadBalanceSettings#getRuntimeFailoverMaxAttempts} bounds connect attempts PER ROLE GROUP.
     * Counted over the flattened ladder, the default of 1 means one dial per recovery: a displaced
     * replica spends it on its sibling SO, never reaches the cross-role slave RO, and lands on
     * {@code roOnRw} - the master - while a slave RO is alive. Which sessions escaped that depended
     * on whether another session had already flagged the sibling unreachable, so race order decided
     * the outcome. Covered by {@code LadderSpreadLbTest} phase 7 and {@code
     * SessionPhysicalConnManagerLadderSpreadTest#crossRoleIsReachedWhenTheSiblingTierFails}.
     */
    private List<List<Endpoint>> readCandidateTiers(
            final Endpoint home, final EndpointTopology topology) {
        final List<List<Endpoint>> tiers = new ArrayList<List<Endpoint>>();
        if (home != null) {
            tiers.add(Collections.singletonList(home));
        }
        if (topology == null) {
            return tiers;
        }

        final List<Endpoint> replEps = topology.getReplEndpoints();
        final List<Endpoint> slaveRoEps = subtractById(topology.getRoEndpoints(), replEps);
        final boolean homeIsReplica = containsById(replEps, home);

        if (homeIsReplica) {
            tiers.add(siblingsWithoutHomeRotated(replEps, home)); // sibling replicas (SO)
            tiers.add(siblingsWithoutHomeRotated(slaveRoEps, home)); // cross-role slave ROs
        } else {
            tiers.add(siblingsWithoutHomeRotated(slaveRoEps, home)); // sibling slaves (RO)
            tiers.add(siblingsWithoutHomeRotated(replEps, home)); // cross-role replica SOs
        }
        return tiers;
    }

    /**
     * Rotates a candidate tier by this session's ladder offset, so sessions displaced at the same
     * time do not all land on the tier's first node. A rotation, not a shuffle, keeps the tier's
     * relative order, and the offset is fixed per session so the ladder - and with it {@code
     * rungRankOf}'s notion of a better target - stays stable across repeated failback probes.
     *
     * <p><b>{@code home} is removed before rotating</b>, not deduplicated afterwards. Rotating a
     * tier that still holds home wastes the rotations that put home first: with tier {@code
     * [A,B,C]} and {@code home=A}, offsets 0 and 1 both leave B first among the siblings, so B
     * draws two thirds of the displaced share. Rotating the {@code size-1} sibling list spreads
     * them evenly.
     */
    private List<Endpoint> siblingsWithoutHomeRotated(
            final List<Endpoint> tier, final Endpoint home) {
        if (tier == null || tier.isEmpty()) {
            return tier;
        }
        final List<Endpoint> siblings =
                containsById(tier, home)
                        ? subtractById(tier, Collections.singletonList(home))
                        : tier;
        if (siblings.size() <= 1) {
            return siblings;
        }
        final int off = assignedLadderOffset(home) % siblings.size();
        if (off == 0) {
            return siblings;
        }
        final List<Endpoint> rotated = new ArrayList<Endpoint>(siblings.size());
        for (int i = 0; i < siblings.size(); i++) {
            rotated.add(siblings.get((i + off) % siblings.size()));
        }
        return rotated;
    }

    /**
     * This session's tier rotation offset, assigned on first use from the counter for its home
     * endpoint (see {@link #LADDER_ROTATION} for why the counter must be per-home and not
     * JVM-wide). Assigned once and then fixed, so repeated failback probes see a stable ladder.
     */
    private int assignedLadderOffset(final Endpoint home) {
        if (ladderOffset < 0) {
            final String key = home == null ? "" : home.getId();
            AtomicInteger counter = LADDER_ROTATION.get(key);
            if (counter == null) {
                final AtomicInteger created = new AtomicInteger();
                counter = LADDER_ROTATION.putIfAbsent(key, created);
                if (counter == null) {
                    counter = created;
                }
            }
            ladderOffset = counter.getAndIncrement() & 0x7fffffff;
        }
        return ladderOffset;
    }

    /**
     * Rank of {@code ep} within {@code order}, compared by endpoint id: its position when present,
     * and {@code order.size()} - one past the last entry, so ranked below everything - when it is
     * absent or {@code null}.
     *
     * <p><b>Not the {@code indexOf} contract.</b> {@code List.indexOf} answers "not found" with
     * {@code -1}. This answers with a rank, because every caller compares positions instead of
     * looking one up: {@code restoreRoIfRecovered} collects the endpoints strictly better than the
     * current one, and an absent (or {@code roOnRw}) read leg must rank <em>worst</em> so that all
     * of them qualify. With {@code -1} it would collect nothing and read failback would never fire.
     *
     * <p>Callers therefore compare against {@code size()}, not against zero: {@link #containsById}
     * tests {@code < size()} and {@link #appendNew} tests {@code == size()}.
     *
     * @param order the candidate list to rank within
     * @param ep the endpoint to rank; {@code null} ranks last
     * @return the position of {@code ep}, or {@code order.size()} when it is not in {@code order}
     */
    private static int rungRankOf(final List<Endpoint> order, final Endpoint ep) {
        if (ep == null) {
            return order.size();
        }
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i).getId().equals(ep.getId())) {
                return i;
            }
        }
        return order.size();
    }

    private static boolean containsById(final List<Endpoint> list, final Endpoint ep) {
        return ep != null && rungRankOf(list, ep) < list.size();
    }

    private static List<Endpoint> subtractById(
            final List<Endpoint> from, final List<Endpoint> remove) {
        final List<Endpoint> out = new ArrayList<Endpoint>();
        for (int i = 0; i < from.size(); i++) {
            final Endpoint e = from.get(i);
            if (!containsById(remove, e)) {
                out.add(e);
            }
        }
        return out;
    }

    /** Append endpoints not already present (by id) to {@code order}. */
    private static void appendNew(final List<Endpoint> order, final List<Endpoint> add) {
        for (int i = 0; i < add.size(); i++) {
            final Endpoint e = add.get(i);
            if (rungRankOf(order, e) == order.size()) {
                order.add(e);
            }
        }
    }

    /**
     * The immutable weighted read assignment (ratio anchor) for this session, or {@code null}.
     *
     * @return the home read endpoint, or {@code null}
     */
    synchronized Endpoint getHomeReadEndpoint() {
        return homeReadEp;
    }

    /**
     * Rebinds the read role from {@code previousRoEp} onto {@code newRo}, or onto the RW connection
     * when {@code rwFallback}. The first parameter is the endpoint the read leg is
     * <em>leaving</em>, which is not always a failed one: {@link #restoreRoIfRecovered()} calls
     * this on the failback path, where the leg is climbing back to a better rung and nothing failed
     * at all.
     */
    private void replaceRoConn(
            final Endpoint previousRoEp,
            final Endpoint newRo,
            final Connection newConn,
            final boolean rwFallback)
            throws SQLException {
        // A read leg that rode the write connection leaves it to the write leg: the key and the
        // connection, with its session, are the write leg's.
        final boolean leavesTheRwConn =
                sessRwEp != null && previousRoEp.getId().equals(sessRwEp.getId());
        Connection previous = leavesTheRwConn ? null : connsByEpId.get(previousRoEp.getId());
        if (!leavesTheRwConn) {
            connsByEpId.remove(previousRoEp.getId());
            dropPrepForEp(previousRoEp.getId());
        }

        setRoOnRw(
                rwFallback,
                sessRwEp != null ? sessRwEp.getId() : "?",
                rwFallback
                        ? "read leg replaced by the RW connection"
                        : "read leg replaced by " + newRo.getId());

        if (rwFallback) {
            String logicalRoKey = sessRoEp != null ? sessRoEp.getId() : previousRoEp.getId();
            putConnClosingDisplaced(logicalRoKey, newConn);
        } else {
            putConnClosingDisplaced(newRo.getId(), newConn);
            sessRoEp = newRo;
        }

        if (previous != null && previous != newConn && !connInUseElsewhere(previous)) {
            closeQuietly(previous);
        }
    }

    private void replaceRwConn(
            final Endpoint failedRw, final Endpoint newRw, final Connection newConn)
            throws SQLException {
        Connection previous = connsByEpId.get(failedRw.getId());
        connsByEpId.remove(failedRw.getId());
        dropPrepForEp(failedRw.getId());

        putConnClosingDisplaced(newRw.getId(), newConn);
        sessRwEp = newRw;

        if (roOnRw && sessRoEp != null) {
            putConnClosingDisplaced(sessRoEp.getId(), newConn);
        }

        if (previous != null && previous != newConn && !connInUseElsewhere(previous)) {
            closeQuietly(previous);
        }
    }

    /** Only with metricsEnabled: the counter is JVM-wide, so another pool's would mix in. */
    private void recordFailover(final String role, final String fromId, final String toId) {
        if (config.getMetricsConfig().isEnabled()) {
            MetricsRegistry.recordFailover(role, fromId, toId);
        }
    }

    /** As {@link #recordFailover}. */
    private void recordFailback(final String role, final String fromId, final String toId) {
        if (config.getMetricsConfig().isEnabled()) {
            MetricsRegistry.recordFailback(role, fromId, toId);
        }
    }

    private static Set<String> excludedIdsWith(
            final Set<String> excludeEndpointIds, final Endpoint failedEndpoint) {
        Set<String> merged = new HashSet<String>();
        if (excludeEndpointIds != null) {
            merged.addAll(excludeEndpointIds);
        }

        if (failedEndpoint != null) {
            merged.add(failedEndpoint.getId());
        }
        return merged;
    }

    private void dropPrepForEp(final String endpointId) throws SQLException {
        removePrepWhere(
                new PrepKeyMatcher() {
                    public boolean matches(final String key) {
                        return key.startsWith(endpointId + "|");
                    }
                });
    }

    /**
     * Binds {@code newConn} at {@code key}, reclaiming any live connection already there. Failover
     * recovery can pick a candidate (home, for instance) that still has an open physical connection
     * cached; a plain {@code put} would drop that reference without closing it and leave its prep
     * cache bound to the lost connection while {@code getPhyConn} returns the new one - a split
     * physical connection. Closing the displaced connection and dropping its endpoint's prep
     * entries keeps one live connection per endpoint. A connection still referenced under another
     * key (a roOnRw session) is left open.
     */
    private void putConnClosingDisplaced(final String key, final Connection newConn)
            throws SQLException {
        Connection displaced = connsByEpId.put(key, newConn);
        if (displaced == null || displaced == newConn) {
            return;
        }
        dropPrepForEp(key);
        if (!connInUseElsewhere(displaced)) {
            closeQuietly(displaced);
        }
    }

    private boolean connInUseElsewhere(final Connection connection) {
        for (Connection each : connsByEpId.values()) {
            if (each == connection) {
                return true;
            }
        }
        return false;
    }

    private Connection openConnection(final Endpoint endpoint) throws SQLException {
        checkNotReleased();
        JdbcPhyConnSpec spec = config.buildPhysicalJdbcSpec(clientInfo, endpoint);

        // The physical connect uses the per-broker classic URL (spec.getJdbcUrl()); core reports
        // the URI (loadbalance://) URL the user wrote, password-masked, in JDBC errors and the CAS
        // DB_INFO handshake instead. Only for URI (://) logical URLs - a classic alt-host logical
        // URL is already reported (and password-masked) by the driver's own resolvedUrl path.
        Properties physicalProps = spec.getConnectionProperties();
        String userUrl = null;
        if (logicalJdbcUrl != null && logicalJdbcUrl.indexOf("://") >= 0) {
            userUrl = CUBRIDDriver.maskUriUrlPassword(logicalJdbcUrl, physicalProps);
        }

        Connection conn =
                connectionFactory.getConnection(spec.getJdbcUrl(), physicalProps, userUrl);

        // Single chokepoint for every fresh physical connection (initial bind, recoverRw/recoverRo,
        // failoverRoToRw, restoreRoIfRecovered/restoreRwIfRecovered, ensureConn reopen). Re-apply
        // the session state (autoCommit/isolation/lockTimeout/casChangeMode/holdability/SETs) so
        // a connection opened mid-session is not left at the driver defaults.
        if (sessionStateApplier != null) {
            try {
                sessionStateApplier.applyTo(conn);
            } catch (SQLException e) {
                closeQuietly(conn);
                throw e;
            }
        }

        return conn;
    }

    private void closeConnsLocked() {
        Set<Connection> distinct = new HashSet<Connection>(connsByEpId.values());

        for (Connection c : distinct) {
            closeQuietly(c);
        }
        connsByEpId.clear();
        sessRwEp = null;
        sessRoEp = null;
        homeReadEp = null;
        homeRwEp = null;
        sessTopo = null;
        clearRoOnRw();
    }

    private void closePrepLocked() {
        for (PreparedStatement ps : prepByKey.values()) {
            closeQuietly(ps);
        }
        prepByKey.clear();
        prepCacheWarned = false;
    }

    /**
     * Reports cache growth as it happens, and warns once when it passes the threshold.
     *
     * <p>The warning fires a single time, so a leak that keeps growing would look exactly like one
     * that stopped at the threshold. A snapshot every {@link #PREP_CACHE_SNAPSHOT_EVERY} entries
     * turns that into a visible slope: the interval between snapshots is how fast statements are
     * created without being closed, and a settled session stops producing them.
     *
     * <p>Sampled on entry count rather than on a timer: a JDBC driver should not run a thread for
     * diagnostics, and the count is the quantity in question anyway.
     */
    private void trackPrepCacheGrowth() {
        final int size = prepByKey.size();
        if (size > 0 && size % PREP_CACHE_SNAPSHOT_EVERY == 0) {
            LbLog.fine(
                    LOGGER,
                    logContext,
                    "LB PREP CACHE: "
                            + size
                            + " physical prepared statements held across "
                            + connsByEpId.size()
                            + " connection(s)");
        }

        if (prepCacheWarned || size < PREP_CACHE_WARN_THRESHOLD) {
            return;
        }
        prepCacheWarned = true;
        LbLog.warn(
                LOGGER,
                logContext,
                "LB physical prepared-statement cache exceeded "
                        + PREP_CACHE_WARN_THRESHOLD
                        + " entries ("
                        + prepByKey.size()
                        + "); this usually means PreparedStatements are being created without being"
                        + " closed. The cache is not auto-evicted (evicting a live statement would"
                        + " destroy an open ResultSet); close PreparedStatements to release entries.");
    }

    private static void closeQuietly(final PreparedStatement ps) {
        if (ps == null) {
            return;
        }

        try {
            ps.close();
        } catch (SQLException e) {
        }
    }

    private static void closeQuietly(final Connection c) {
        if (c == null) {
            return;
        }

        try {
            c.close();
        } catch (SQLException e) {
        }
    }

    /** A failure for a log line, a server error with its message only under lbLogSql=raw. */
    private String causeOf(final SQLException failure) {
        return LbLog.cause(failure, config.getLbLogConfig().isSqlRaw());
    }
}
