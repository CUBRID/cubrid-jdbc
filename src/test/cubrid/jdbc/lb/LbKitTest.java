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

package cubrid.jdbc.lb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.driver.KitServer;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UUnreachableHostList;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.config.LoadBalanceUrlParser;
import cubrid.jdbc.lb.statement.LBStatement;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Test;

/**
 * LB on the kit cluster. The invariants hold in every scenario. A defect found but not fixed yet is
 * pinned with {@link #knownDefect}: such a test passes while the defect is there and fails once it
 * is gone, so the fix turns it into a plain test. None is pinned today.
 */
public class LbKitTest {
    private final LbKit kit = new LbKit(2);

    @After
    public void tearDown() {
        kit.close();
    }

    interface Check {
        void run() throws Exception;
    }

    /** Passes while {@code check} fails; fails once the defect {@code issue} is fixed. */
    static void knownDefect(final String issue, final Check check) throws Exception {
        try {
            check.run();
        } catch (AssertionError stillThere) {
            return;
        } catch (SQLException stillThere) {
            return;
        }
        fail(issue + " no longer fails: move this check out of the known defects");
    }

    /** The rows of {@code rs}, closed after the last as an application closes it. */
    static List<Integer> rows(final ResultSet rs) throws SQLException {
        final List<Integer> out = new ArrayList<Integer>();
        while (rs.next()) {
            out.add(rs.getInt(1));
        }
        rs.close(); // core's stays open after its last row
        return out;
    }

    @Test
    public void readsRunOnTheSlaveWritesOnTheMasterAndCloseLeavesNoLeg() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();

        assertEquals(3, rows(st.executeQuery("SELECT a FROM t")).size());
        assertEquals(1, st.executeUpdate("UPDATE t SET a = 1"));
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());

        conn.close();

        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
        assertEquals(Collections.emptyList(), kit.server.live());
        boolean readOnSlave = false;
        boolean writeOnMaster = false;
        for (KitServer.Request r : kit.server.requests()) {
            readOnSlave |= r.what.equals("EXECUTE SELECT a FROM t") && r.endpoint.equals(kit.ro(2));
            writeOnMaster |=
                    r.what.equals("EXECUTE UPDATE t SET a = 1") && r.endpoint.equals(kit.rw(1));
        }
        assertTrue(kit.server.requests().toString(), readOnSlave && writeOnMaster);
    }

    @Test
    public void aSlaveThatGoesAwayDoesNotChangeTheResultOfReads() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        final List<Integer> before = rows(st.executeQuery("SELECT a FROM t"));

        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);

        assertEquals(before, rows(st.executeQuery("SELECT a FROM t")));
        assertEquals(before, rows(st.executeQuery("SELECT a FROM t")));
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
    }

    /**
     * r9 m21: a write the master did not answer inside a transaction is reported (-21003), not run
     * again and not moved; the commit fails on the lost socket, as core's (sandbox 2026-12-04).
     */
    @Test
    public void aWriteLostOnTheMasterIsReportedAndNotRunAgain() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        st.executeQuery("SELECT a FROM t").close();
        conn.setAutoCommit(false);
        st.executeUpdate("UPDATE t SET a = 1");

        kit.server.fault(kit.rw(1), KitServer.Fault.LOST_ON_REQUEST);
        try {
            st.executeUpdate("UPDATE t SET a = 2");
            fail("a write the master did not answer is reported");
        } catch (SQLException lost) {
            assertEquals(cubrid.jdbc.jci.UErrorCode.ER_COMMUNICATION, lost.getErrorCode());
        }
        try {
            conn.commit();
            fail("the commit goes to the lost socket");
        } catch (SQLException lost) {
            assertEquals(cubrid.jdbc.jci.UErrorCode.ER_COMMUNICATION, lost.getErrorCode());
        }
        st.executeUpdate("UPDATE t SET a = 3");

        assertEquals(
                Collections.<String>emptyList(),
                kit.unrequestedExecutions(
                        Arrays.asList(
                                "SELECT a FROM t",
                                "UPDATE t SET a = 1",
                                "UPDATE t SET a = 2",
                                "UPDATE t SET a = 3")));
        final List<String> lostWrite = new ArrayList<String>();
        for (KitServer.Request r : kit.server.requests()) {
            if (r.what.equals("EXECUTE UPDATE t SET a = 2")) {
                lostWrite.add(r.endpoint);
            }
        }
        assertEquals("sent once, to the master", Arrays.asList(kit.rw(1)), lostWrite);
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
    }

    /**
     * r9 m21: outside a transaction core sends a write the master did not answer again in the same
     * call, to the master that answers the reconnect, so the application sees no failure.
     */
    @Test
    public void aWriteLostOnTheMasterOutsideATransactionIsSentAgainByCore() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        kit.server.fault(kit.rw(1), KitServer.Fault.LOST_ON_REQUEST);

        assertEquals(1, st.executeUpdate("UPDATE t SET a = 2"));

        assertEquals(1, kit.runs(kit.rw(1), "UPDATE t SET a = 2"));
        assertEquals(0, kit.runs(kit.rw(2), "UPDATE t SET a = 2"));
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
    }

    /**
     * r5 M3: without the class db_user as its target, {@code CALL login(..)} runs a stored
     * procedure named login, once, where the application ran it. A login on db_user reaches the
     * read leg.
     */
    @Test
    public void aProcedureNamedLoginRunsOnceAndALoginReachesTheReadLeg() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        st.execute("CALL login('alice')");
        st.execute("CALL login('u', 'pw') ON CLASS db_user");
        st.execute("CALL login(CLASS db_user, 'v', 'pw')");
        st.execute("CALL dba.login('w', 'pw') ON CLASS db_user");
        rows(st.executeQuery("SELECT a FROM t"));

        assertEquals(
                Collections.<String>emptyList(),
                kit.unrequestedExecutions(
                        Arrays.asList(
                                "CALL login('alice')",
                                "CALL login('u', 'pw') ON CLASS db_user",
                                "CALL login(CLASS db_user, 'v', 'pw')",
                                "CALL dba.login('w', 'pw') ON CLASS db_user",
                                "SELECT a FROM t")));
        assertEquals(0, kit.runs(kit.ro(2), "CALL login('alice')"));
        assertEquals(1, kit.runs(kit.ro(2), "CALL login('u', 'pw') ON CLASS db_user"));
        assertEquals(1, kit.runs(kit.ro(2), "CALL login(CLASS db_user, 'v', 'pw')"));
        assertEquals(1, kit.runs(kit.ro(2), "CALL dba.login('w', 'pw') ON CLASS db_user"));
    }

    /**
     * r9 m22: I3 counts a listed session statement the application's calls did not run, and a read
     * the application did not send. Here a leg the test opens itself runs them.
     */
    @Test
    public void unrequestedExecutionsCountsWhatTheApplicationsCallsDidNotRun() throws Exception {
        final Connection leg =
                kit.server.getConnection(
                        "jdbc:cubrid:" + kit.ro(1) + ":kitdb:::", new Properties());
        try {
            final Statement st = leg.createStatement();
            st.execute("SET NAMES euckr");
            st.execute("SELECT s1.NEXT_VALUE");
        } finally {
            leg.close();
        }

        assertEquals(
                Arrays.asList(
                        "SET NAMES euckr ran 1 times, sent 0",
                        "SELECT s1.NEXT_VALUE ran 1 times, sent 0"),
                kit.unrequestedExecutions(Collections.<String>emptyList()));
        assertEquals(
                Arrays.asList("SELECT s1.NEXT_VALUE ran 1 times, sent 0"),
                kit.unrequestedExecutions(
                        Collections.<String>emptyList(), Arrays.asList("SET NAMES euckr")));
    }

    /**
     * r6 M3: a login whose password has a backslash runs on the read leg and on the write leg a
     * failover opens as written. The server refuses the password with the backslash rewritten.
     */
    @Test
    public void aLoginWithABackslashInItsPasswordIsReplayedAsWritten() throws Exception {
        final String login = "CALL login('alice', 'Pa\\ss1') ON CLASS db_user";
        kit.server.failStatement(login.replace("\\s", "__"), -171);
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        st.execute(login);
        rows(st.executeQuery("SELECT a FROM t"));
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);

        // Core's reconnect is refused (-21013): LB opens node 2 and runs the write there.
        st.executeUpdate("UPDATE t SET a = 0");

        assertEquals(1, kit.runs(kit.ro(2), login));
        assertEquals(1, kit.runs(kit.rw(2), login));
        assertEquals(1, kit.runs(kit.rw(2), "UPDATE t SET a = 0"));
        for (KitServer.Request r : kit.server.requests()) {
            assertTrue(r.toString(), r.what.indexOf("Pa__s1") < 0);
        }
    }

    /**
     * r7 m12: an index outside the placeholders fails with core's code. Prepared, the setter fails
     * as core's does. With the prepare deferred (the read broker is down at prepareStatement) the
     * setter has no statement to check on, so the check is the execution's (spec §15.5.6): it is
     * core's, on the statement prepared then, not a copy that also counted a {@code ?} in a
     * literal.
     */
    @Test
    public void anIndexOutsideThePlaceholdersFailsWithCoresCode() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final String sql = "SELECT a FROM t WHERE a = ? AND b = ?";
        try {
            conn.prepareStatement(sql).setInt(3, 3);
            fail("prepared: the setter checks the index");
        } catch (SQLException outside) {
            assertEquals(CUBRIDJDBCErrorCode.invalid_index, outside.getErrorCode());
        }

        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        final PreparedStatement deferred = conn.prepareStatement(sql);
        deferred.setInt(1, 1);
        deferred.setInt(3, 3); // nothing to check on yet
        try {
            deferred.executeQuery();
            fail("the execution checks the index");
        } catch (SQLException outside) {
            assertEquals(CUBRIDJDBCErrorCode.invalid_index, outside.getErrorCode());
        }
    }

    /**
     * r7 m3: a parameter whose value {@code \'} escapes was quoted again on the write leg a
     * failover opens; the server refused that replay (-493), so no write leg could open and every
     * write failed until close. Only a server with {@code no_backslash_escapes=no} reads that
     * value, and a SET one reading of a backslash finds is not replayed (r9 C1, spec 15.3): the leg
     * opens.
     */
    @Test
    public void aParameterWithABackslashDoesNotKeepANewWriteLegFromOpening() throws Exception {
        final String set = "SET SYSTEM PARAMETERS 'timezone=\\'Asia/Seoul\\''";
        kit.server.failStatement("SET SYSTEM PARAMETERS 'timezone=\\''Asia/Seoul\\'''", -493);
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        st.execute(set);
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);

        // Core's reconnect is refused (-21013): LB opens node 2 and runs the write there.
        st.executeUpdate("UPDATE t SET a = 0");

        assertEquals(0, kit.runs(kit.rw(2), set));
        assertEquals(1, kit.runs(kit.rw(2), "UPDATE t SET a = 0"));
    }

    /**
     * r6 m3: after another statement's failover and failback replaced the leg a CALL ran on, its
     * results answer as core's do after core reconnects (measured on the sandbox): the count the
     * statement holds, no result set, an empty keys result, no more results. Its plan fails, as
     * core's does there.
     */
    @Test
    public void aCallsResultsAfterItsLegWasReplacedAnswerAsCoresAfterItsReconnect()
            throws Exception {
        final Connection conn =
                kit.open("readWeight=slave:1", "writeFailbackProbeIntervalMs", Integer.valueOf(0));
        final Statement st = conn.createStatement();
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        st.executeUpdate("UPDATE t SET a = 1"); // run again on node 2 after core's -21013
        assertEquals(1, kit.runs(kit.rw(2), "UPDATE t SET a = 1"));
        conn.setAutoCommit(false);
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        cs.setInt(1, 1);
        cs.execute();
        final int count = cs.getUpdateCount();
        conn.commit();
        kit.brokerBack(kit.rw(1));
        st.executeUpdate("UPDATE t SET a = 2");
        conn.commit(); // fails the write leg back
        st.executeUpdate("UPDATE t SET a = 3");
        assertEquals("the write leg is back", 1, kit.runs(kit.rw(1), "UPDATE t SET a = 3"));

        assertEquals(count, cs.getUpdateCount());
        assertEquals(null, cs.getResultSet());
        final ResultSet keys = cs.getGeneratedKeys();
        assertTrue("an empty keys result", keys != null && !keys.next());
        assertEquals(false, cs.getMoreResults());
        assertEquals(-1, cs.getUpdateCount());
        try {
            ((cubrid.jdbc.driver.CUBRIDStatement) cs).getQueryplan();
            fail("core's plan request fails after its reconnect");
        } catch (SQLException closed) {
            // core: -21017; LB: the closed statement's own error
        }
    }

    /**
     * r7 m1: after another statement's failback replaced the leg a CALL ran on, its statement
     * attributes are read and set as core's are, on the statement: no prepare reaches a server, and
     * the count of its run stays. The CALL prepared again at its next run has them.
     */
    @Test
    public void aCallsAttributesAfterItsLegWasReplacedAskNoServer() throws Exception {
        final Connection conn = onTheSiblingWriteLeg();
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        cs.setInt(1, 1);
        cs.setQueryTimeout(7);
        cs.execute();
        assertEquals(1, cs.getUpdateCount());
        failTheWriteLegBack(conn);
        final int prepares = prepares();

        assertEquals(7, cs.getQueryTimeout());
        cs.setQueryTimeout(9);
        cs.setMaxRows(5);
        cs.setFetchSize(3);
        cs.setMaxFieldSize(10);
        assertEquals(9, cs.getQueryTimeout());
        assertEquals(5, cs.getMaxRows());
        assertEquals(3, cs.getFetchSize());
        assertEquals(10, cs.getMaxFieldSize());
        assertEquals(ResultSet.FETCH_FORWARD, cs.getFetchDirection());
        assertEquals(ResultSet.TYPE_FORWARD_ONLY, cs.getResultSetType());
        assertEquals(ResultSet.CONCUR_READ_ONLY, cs.getResultSetConcurrency());
        assertEquals(ResultSet.CLOSE_CURSORS_AT_COMMIT, cs.getResultSetHoldability());
        assertEquals(1, cs.getUpdateCount());
        assertEquals(kit.server.requests().toString(), prepares, prepares());

        cs.execute();

        final Statement physical = (Statement) field(cs, "call");
        assertEquals(prepares + 1, prepares());
        assertEquals(9, physical.getQueryTimeout());
        assertEquals(5, physical.getMaxRows());
        assertEquals(3, physical.getFetchSize());
        assertEquals(10, physical.getMaxFieldSize());
    }

    private static Object field(final Object owner, final String name) throws Exception {
        final java.lang.reflect.Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    /** A connection whose write leg failed over to node 2, in manual commit. */
    private Connection onTheSiblingWriteLeg() throws Exception {
        final Connection conn =
                kit.open("readWeight=slave:1", "writeFailbackProbeIntervalMs", Integer.valueOf(0));
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        final int before = kit.runs(kit.rw(2), "UPDATE t SET a = 1");
        // Core's reconnect is refused (-21013): LB opens node 2 and runs the write there.
        conn.createStatement().executeUpdate("UPDATE t SET a = 1");
        assertEquals(before + 1, kit.runs(kit.rw(2), "UPDATE t SET a = 1"));
        conn.setAutoCommit(false);
        return conn;
    }

    /** Node 1's write broker is back, and another statement's commit fails the write leg back. */
    private void failTheWriteLegBack(final Connection conn) throws Exception {
        conn.commit();
        kit.brokerBack(kit.rw(1));
        final Statement st = conn.createStatement();
        st.executeUpdate("UPDATE t SET a = 2");
        conn.commit();
        final int before = kit.runs(kit.rw(1), "UPDATE t SET a = 3");
        st.executeUpdate("UPDATE t SET a = 3");
        assertEquals(
                "the write leg is back", before + 1, kit.runs(kit.rw(1), "UPDATE t SET a = 3"));
    }

    /**
     * r6: wasNull() after the CALL's leg was replaced says what the last OUT value read said, as
     * core's does after its reconnect (it keeps the flag on the statement, and a read that fails
     * there leaves it).
     */
    @Test
    public void wasNullAfterTheCallsLegWasReplacedIsWhatTheLastReadSaid() throws Exception {
        for (String routine : new String[] {"q", "nulls"}) {
            final Connection conn = onTheSiblingWriteLeg();
            final CallableStatement cs = conn.prepareCall("CALL " + routine + "(?)");
            cs.setInt(1, 1);
            cs.execute();
            cs.getInt(1);
            final boolean wasNull = cs.wasNull();
            failTheWriteLegBack(conn);

            assertEquals(routine, wasNull, cs.wasNull());
            try {
                cs.getInt(1);
                fail("the OUT value of a run on the replaced leg");
            } catch (SQLException gone) {
                // core: -21017; LB: -21103
            }
            assertEquals(routine, wasNull, cs.wasNull());
        }
    }

    /** r9 m23 (W2): wasNull() answers for a NULL that getString read, as core's does. */
    @Test
    public void wasNullAfterGetStringReadANullIsTrue() throws Exception {
        final CallableStatement cs = kit.open("readWeight=slave:1").prepareCall("CALL nulls(?)");
        cs.registerOutParameter(1, Types.VARCHAR);
        cs.execute();

        assertEquals(null, cs.getString(1));
        assertTrue(cs.wasNull());
    }

    /**
     * r9 m23 (4b): the count core's getMoreResults() leaves (-1) stays once the CALL's leg was
     * replaced, as core's stays after its reconnect.
     */
    @Test
    public void aCallsCountAfterGetMoreResultsStaysOnceItsLegWasReplaced() throws Exception {
        final Connection conn = onTheSiblingWriteLeg();
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        cs.setInt(1, 1);
        cs.execute();
        assertEquals(1, cs.getUpdateCount());
        assertEquals(false, cs.getMoreResults());
        assertEquals(-1, cs.getUpdateCount());

        failTheWriteLegBack(conn);

        assertEquals(-1, cs.getUpdateCount());
    }

    interface NamedSetter {
        void set(CallableStatement cs) throws SQLException;
    }

    /**
     * r9 m23 (N1-N3): a value set by name is bound again on the write leg a failover opens, as one
     * set by its index is.
     */
    @Test
    public void aValueSetByNameIsBoundAgainOnTheNextWriteLeg() throws Exception {
        final Timestamp ts = Timestamp.valueOf("2026-01-02 03:04:05");
        final Object[] values = {"v1", null, ts};
        final NamedSetter[] setters = {
            cs -> cs.setString("p1", "v1"),
            cs -> cs.setNull("p1", Types.VARCHAR),
            cs -> cs.setTimestamp("p1", ts)
        };
        for (int i = 0; i < setters.length; i++) {
            final LbKit two = new LbKit(2);
            try {
                final Connection conn = two.open("readWeight=slave:1");
                final CallableStatement cs = conn.prepareCall("CALL q(?, ?)");
                setters[i].set(cs);
                cs.setInt(2, 7);
                cs.execute();
                two.server.fault(two.rw(1), KitServer.Fault.REFUSE);
                final Statement st = conn.createStatement();
                try {
                    st.executeUpdate("UPDATE t SET a = 1");
                    fail("lost inside the transaction the CALL left open");
                } catch (SQLException lost) {
                    assertEquals(UErrorCode.ER_COMMUNICATION, lost.getErrorCode());
                }
                st.executeUpdate("UPDATE t SET a = 1"); // on node 2

                cs.execute();

                final String run = "CALL q(?, ?) " + Arrays.asList(values[i], Integer.valueOf(7));
                assertEquals(two.server.requests().toString(), 1, two.runs(two.rw(2), run));
            } finally {
                two.close();
            }
        }
    }

    /**
     * r9 m8: a closed CALL's getUpdateCount() refuses as core's does, closed by close() or with its
     * connection, and also after its leg was replaced; open, it says the count it held.
     */
    @Test
    public void aClosedCallsUpdateCountRefusesAsCoresDoes() throws Exception {
        final Connection core =
                kit.server.getConnection(
                        "jdbc:cubrid:" + kit.rw(1) + ":kitdb:::", new Properties());
        final CallableStatement coreClosed = core.prepareCall("CALL q(?)");
        coreClosed.close();
        final CallableStatement coreWithConn = core.prepareCall("CALL q(?)");
        core.close();
        assertEquals("core", "-21102", updateCount(coreClosed));
        assertEquals("core, connection closed", "-21102", updateCount(coreWithConn));

        final Connection lb = kit.open("readWeight=slave:1");
        final CallableStatement closed = lb.prepareCall("CALL q(?)");
        closed.close();
        final CallableStatement withConn = lb.prepareCall("CALL q(?)");
        lb.close();
        assertEquals("cs.close()", "-21102", updateCount(closed));
        assertEquals("conn.close()", "-21102", updateCount(withConn));

        final Connection conn = onTheSiblingWriteLeg();
        final CallableStatement replaced = conn.prepareCall("CALL q(?)");
        replaced.setInt(1, 1);
        replaced.execute();
        failTheWriteLegBack(conn);
        replaced.setInt("p1", 2); // prepared again on the new leg, not run
        assertEquals("open, leg replaced", "1", updateCount(replaced));
        replaced.close();
        assertEquals("closed, leg replaced", "-21102", updateCount(replaced));
    }

    private static String updateCount(final CallableStatement cs) {
        try {
            return String.valueOf(cs.getUpdateCount());
        } catch (SQLException refused) {
            return String.valueOf(refused.getErrorCode());
        }
    }

    /**
     * r6 n2: the CALL prepared again after its leg was replaced has the current-transaction flag
     * core's statement has after its reconnect: what the application set, or true once a run came
     * after it, as core's execution sets it (measured on the sandbox).
     */
    @Test
    public void aCallPreparedAgainHasTheCurrentTransactionFlagCoresStatementHas() throws Exception {
        for (boolean runAfterSetting : new boolean[] {false, true}) {
            final Connection conn = onTheSiblingWriteLeg();
            final CallableStatement cs = conn.prepareCall("CALL q(?)");
            cs.setInt(1, 1);
            ((cubrid.jdbc.driver.CUBRIDStatement) cs).setCurrentTransaction(false);
            if (runAfterSetting) {
                cs.execute();
            }
            failTheWriteLegBack(conn);
            final int prepared = preparesOn(kit.rw(1), "CALL q(?)");
            cs.setInt("p1", 2); // core asks the server for the names
            assertEquals("prepared again", prepared + 1, preparesOn(kit.rw(1), "CALL q(?)"));

            assertEquals(
                    "run after setting: " + runAfterSetting,
                    runAfterSetting,
                    ((cubrid.jdbc.driver.CUBRIDStatement) cs).isFromCurrentTransaction());
        }
    }

    /**
     * r6 n2: SQL the CALL's statement runs makes the flag true as well, as it does on core's one
     * statement (measured on the sandbox).
     */
    @Test
    public void sqlTheCallsStatementRunsSetsItsCurrentTransactionFlag() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        ((cubrid.jdbc.driver.CUBRIDStatement) cs).setCurrentTransaction(false);
        cs.execute("UPDATE t SET a = 1");

        assertTrue(((cubrid.jdbc.driver.CUBRIDStatement) cs).isFromCurrentTransaction());
    }

    /**
     * r6: a prepared statement's plan after its leg was replaced fails, as core's does after its
     * reconnect (-21017: its prepared server statement is gone). A Statement's has no plan there,
     * in core too.
     */
    @Test
    public void aPreparedStatementsPlanAfterItsLegWasReplacedFailsAsCores() throws Exception {
        final Connection conn = onTheSiblingWriteLeg();
        final PreparedStatement ps = conn.prepareStatement("UPDATE t SET a = 4");
        ps.executeUpdate();
        final Statement st = conn.createStatement();
        st.executeUpdate("UPDATE t SET a = 5");
        failTheWriteLegBack(conn);

        try {
            ((cubrid.jdbc.driver.CUBRIDStatement) ps).getQueryplan();
            fail("core's prepared statement has no server statement after its reconnect");
        } catch (SQLException gone) {
            // core: -21017; LB: the closed statement's own error
        }
        assertEquals("", ((cubrid.jdbc.driver.CUBRIDStatement) st).getQueryplan());
    }

    /**
     * r7 m4: a prepared statement that last ran on the read leg has no plan once another statement
     * moved that leg, by a failover or a failback, as a Statement has none there. Core's connection
     * reads on the master and keeps the plan; nothing of core's is lost there, so it fails nothing.
     */
    @Test
    public void aPreparedStatementsPlanAfterItsReadLegWasReplacedIsEmpty() throws Exception {
        for (boolean failBack : new boolean[] {false, true}) {
            final LbKit three = new LbKit(3);
            try {
                final Connection conn =
                        three.open(
                                "readWeight=slave:1",
                                "readFailbackProbeIntervalMs",
                                Integer.valueOf(0));
                final PreparedStatement ps = conn.prepareStatement("SELECT a FROM t WHERE a > ?");
                ps.setInt(1, 0);
                rows(ps.executeQuery());
                final int home = physicalThatRan(three, "SELECT a FROM t WHERE a > ? [0]");
                final String homeRo = endpointOf(three, home);
                three.server.fault(homeRo, KitServer.Fault.REFUSE);
                rows(conn.createStatement().executeQuery("SELECT a FROM t"));
                if (failBack) {
                    rows(ps.executeQuery()); // on the leg the read moved to
                    three.brokerBack(homeRo);
                    for (int i = 0; i < 5; i++) {
                        rows(conn.createStatement().executeQuery("SELECT a FROM t"));
                    }
                    assertEquals(
                            "the read leg is back home", homeRo, lastEndpoint(three, "SELECT a"));
                }

                assertEquals(
                        "failback: " + failBack,
                        "",
                        ((cubrid.jdbc.driver.CUBRIDStatement) ps).getQueryplan());
                assertTrue(!ps.isClosed());
            } finally {
                three.close();
            }
        }
    }

    /**
     * r9 m9: the same once the prepared statement last ran a SQL text of its own on the read leg,
     * which LB runs on a plain statement there: that one is recorded on the read leg too.
     */
    @Test
    public void aPreparedStatementsPlanAfterItsSqlTextsReadLegWasReplacedIsEmpty()
            throws Exception {
        final LbKit three = new LbKit(3);
        try {
            final Connection conn = three.open("readWeight=slave:1");
            final PreparedStatement ps = conn.prepareStatement("SELECT a FROM t WHERE a > ?");
            rows(ps.executeQuery("SELECT b FROM t"));
            final String homeRo = endpointOf(three, physicalThatRan(three, "SELECT b FROM t"));
            three.server.fault(homeRo, KitServer.Fault.REFUSE);
            rows(conn.createStatement().executeQuery("SELECT a FROM t"));

            assertEquals("", ((cubrid.jdbc.driver.CUBRIDStatement) ps).getQueryplan());
            assertTrue(!ps.isClosed());
        } finally {
            three.close();
        }
    }

    /**
     * r9 m23 (Q3): a master-read session reads on the write connection, as core's one connection
     * does. Once that connection was replaced, a prepared statement's plan fails as core's fails
     * after its reconnect, for its own run and for a SQL text it ran.
     */
    @Test
    public void aPlanOfAReadOnTheReplacedWriteConnectionFails() throws Exception {
        assertThePlanOfAReadOnTheReplacedWriteConnectionFails(false);
    }

    @Test
    public void aPlanOfASqlTextReadOnTheReplacedWriteConnectionFails() throws Exception {
        assertThePlanOfAReadOnTheReplacedWriteConnectionFails(true);
    }

    private void assertThePlanOfAReadOnTheReplacedWriteConnectionFails(final boolean sqlText)
            throws Exception {
        final Connection conn = kit.open("readWeight=master:1");
        final PreparedStatement ps = conn.prepareStatement("SELECT a FROM t WHERE a > ?");
        ps.setInt(1, 0);
        rows(sqlText ? ps.executeQuery("SELECT b FROM t") : ps.executeQuery());
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        conn.createStatement().executeUpdate("UPDATE t SET a = 1");
        assertEquals("the write leg moved", 1, kit.runs(kit.rw(2), "UPDATE t SET a = 1"));

        try {
            ((cubrid.jdbc.driver.CUBRIDStatement) ps).getQueryplan();
            fail("core's plan request fails after its reconnect");
        } catch (SQLException gone) {
            // core: -21017; LB: the closed statement's own error (spec 15.5.5)
        }
    }

    private static int physicalThatRan(final LbKit on, final String what) {
        for (KitServer.Request r : on.server.requests()) {
            if (r.code == 0 && r.what.endsWith(" " + what)) {
                return r.physical;
            }
        }
        throw new AssertionError("ran: " + what + " " + on.server.requests());
    }

    private static String endpointOf(final LbKit on, final int physical) {
        for (KitServer.Request r : on.server.requests()) {
            if (r.physical == physical) {
                return r.endpoint;
            }
        }
        throw new AssertionError("physical " + physical);
    }

    private static String lastEndpoint(final LbKit on, final String prefix) {
        String last = null;
        for (KitServer.Request r : on.server.requests()) {
            if (r.code == 0 && r.what.startsWith("EXECUTE " + prefix)) {
                last = r.endpoint;
            }
        }
        return last;
    }

    /**
     * r5 M2: a read leg closed by a fetch timeout is reopened on the next read. When its node stays
     * silent the reopen fails, the node is listed unreachable and the read moves as a failed read
     * does; core reads on the master and never sees the slave. Later reads do not dial the node.
     */
    @Test
    public void aSilentReadNodeIsLeftAfterOneFailedReopen() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        conn.setNetworkTimeout(Executors.newSingleThreadExecutor(), 1000);
        final Statement st = conn.createStatement();
        final List<Integer> expected = rows(st.executeQuery("SELECT a FROM t"));

        final ResultSet rs = st.executeQuery("SELECT a FROM t");
        assertTrue(rs.next());
        kit.server.fault(kit.ro(2), KitServer.Fault.DIAL_TIMEOUT);
        try {
            rows(rs);
            fail("a cursor on the node that went silent fails, as documented in spec 15.5.5");
        } catch (SQLException documented) {
            // the read in flight is lost
        }

        assertEquals(expected, rows(st.executeQuery("SELECT a FROM t")));
        final int dials = kit.server.dials(kit.ro(2));
        assertEquals(expected, rows(st.executeQuery("SELECT a FROM t")));
        assertEquals("the silent node is not dialed again", dials, kit.server.dials(kit.ro(2)));
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
    }

    /**
     * r5 M2, the other way a read leg goes: a setter that times out on it drops it. The next read
     * reopens it; when its node stays silent the read moves, as above.
     */
    @Test
    public void aReadLegDroppedByASetterMovesWhenItsNodeStaysSilent() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        conn.setNetworkTimeout(Executors.newSingleThreadExecutor(), 1000);
        final Statement st = conn.createStatement();
        final List<Integer> expected = rows(st.executeQuery("SELECT a FROM t"));

        kit.server.fault(kit.ro(2), KitServer.Fault.DIAL_TIMEOUT);
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);

        assertEquals(expected, rows(st.executeQuery("SELECT a FROM t")));
        final int dials = kit.server.dials(kit.ro(2));
        assertEquals(expected, rows(st.executeQuery("SELECT a FROM t")));
        assertEquals("the silent node is not dialed again", dials, kit.server.dials(kit.ro(2)));
        assertEquals(Collections.<String>emptyList(), kit.legLeaks());
    }

    /**
     * r5 m16: an open result of a CALL holds RW failback until it closes. Core's commit leaves it
     * open here (ISSUE-34 skips the CALL after a removed PreparedStatement).
     */
    @Test
    public void anOpenCallResultHoldsFailbackUntilItCloses() throws Exception {
        final LoadBalanceConnection conn =
                kit.open("readWeight=slave:1", "writeFailbackProbeIntervalMs", Integer.valueOf(0));
        final Statement st = conn.createStatement();
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        try {
            st.executeUpdate("UPDATE t SET a = 1");
        } catch (SQLException moved) {
            // the write leg moves to node 2
        }
        st.executeUpdate("UPDATE t SET a = 1");
        assertEquals(kit.rw(2), conn.getCurrentRwEndpoint().getId());
        kit.brokerBack(kit.rw(1));

        conn.setAutoCommit(false);
        final PreparedStatement before =
                conn.prepareStatement(
                        "UPDATE t SET a = 2",
                        ResultSet.TYPE_FORWARD_ONLY,
                        ResultSet.CONCUR_READ_ONLY,
                        ResultSet.CLOSE_CURSORS_AT_COMMIT);
        final CallableStatement cs = conn.prepareCall("CALL q()");
        before.executeUpdate();
        final ResultSet call = cs.executeQuery();
        conn.commit();

        assertTrue("core's commit left the cursor open", !call.isClosed());
        assertEquals(
                "failback waits for the cursor", kit.rw(2), conn.getCurrentRwEndpoint().getId());
        assertEquals(3, rows(call).size());

        call.close();
        conn.commit();
        assertEquals(kit.rw(1), conn.getCurrentRwEndpoint().getId());
    }

    /**
     * r9 m11: a statement run again with its last result open, read to its end as core's stays,
     * fails the read leg back once the slave is back. Its run closes that result first, as core's
     * does, so it is no cursor the application holds.
     */
    @Test
    public void aStatementRunAgainWithItsResultOpenFailsTheReadLegBack() throws Exception {
        assertTheReadLegFailsBackWithTheResultOpen(false);
    }

    @Test
    public void aPreparedStatementRunAgainWithItsResultOpenFailsTheReadLegBack() throws Exception {
        assertTheReadLegFailsBackWithTheResultOpen(true);
    }

    private void assertTheReadLegFailsBackWithTheResultOpen(final boolean prepared)
            throws Exception {
        final Connection conn =
                kit.open("readWeight=slave:1", "readFailbackProbeIntervalMs", Integer.valueOf(0));
        final Statement st = conn.createStatement();
        final PreparedStatement ps = conn.prepareStatement("SELECT a FROM t");
        rows(prepared ? ps.executeQuery() : st.executeQuery("SELECT a FROM t"));
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        ResultSet rs = prepared ? ps.executeQuery() : st.executeQuery("SELECT a FROM t");
        while (rs.next()) {}
        assertTrue("the read moved", !kit.ro(2).equals(lastEndpoint(kit, "SELECT a")));
        kit.brokerBack(kit.ro(2));

        for (int i = 0; i < 3; i++) {
            final ResultSet previous = rs;
            rs = prepared ? ps.executeQuery() : st.executeQuery("SELECT a FROM t");
            while (rs.next()) {}
            assertTrue("the run closed the previous result", previous.isClosed());
        }

        assertEquals("the read leg is back", kit.ro(2), lastEndpoint(kit, "SELECT a"));
    }

    /** r9 m11: the same on the write leg, for a read a hint sends there. */
    @Test
    public void aStatementRunAgainWithItsResultOpenFailsTheWriteLegBack() throws Exception {
        final LoadBalanceConnection conn = onTheAlternativeWriteBroker();
        final Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT /*+ TO_RW */ a FROM t");
        while (rs.next()) {}
        kit.brokerBack(kit.rw(1));

        for (int i = 0; i < 3; i++) {
            rs = st.executeQuery("SELECT /*+ TO_RW */ a FROM t");
            while (rs.next()) {}
        }

        assertEquals(kit.rw(1), conn.getCurrentRwEndpoint().getId());
    }

    /** r9 m11: another statement's open result still holds the failback until it closes. */
    @Test
    public void anotherStatementsOpenResultHoldsTheReadLegFailback() throws Exception {
        final Connection conn =
                kit.open("readWeight=slave:1", "readFailbackProbeIntervalMs", Integer.valueOf(0));
        final Statement st = conn.createStatement();
        rows(st.executeQuery("SELECT a FROM t"));
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        rows(st.executeQuery("SELECT a FROM t"));
        final ResultSet held = conn.createStatement().executeQuery("SELECT b FROM t");
        assertTrue(held.next());
        kit.brokerBack(kit.ro(2));

        rows(st.executeQuery("SELECT a FROM t"));

        assertTrue("failback waits", !kit.ro(2).equals(lastEndpoint(kit, "SELECT a")));
        assertTrue("the other result stays open", !held.isClosed());
        assertTrue(held.next());
        held.close();
        rows(st.executeQuery("SELECT a FROM t"));
        assertEquals(kit.ro(2), lastEndpoint(kit, "SELECT a"));
    }

    /**
     * r9 m11: core's run fails when closing its previous result fails: the autocommit commit of a
     * server cursor's transaction, on a lost socket (sandbox 2026-12-04). So does a run on the
     * statement that made the result. A result of another leg is gone with that leg.
     */
    @Test
    public void aRunFailsWhenClosingItsOwnPreviousResultFails() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        final Statement st = conn.createStatement();
        final SQLException failure = new SQLException("closing failed", null, -9999);
        st.executeQuery("SELECT /*+ TO_RW */ a FROM t");
        closeFails(st, failure);
        try {
            st.executeQuery("SELECT /*+ TO_RW */ a FROM t");
            fail("the run reports what closing the previous result failed with");
        } catch (SQLException e) {
            assertTrue(e.toString(), e == failure);
        }
        assertEquals(3, rows(st.executeQuery("SELECT /*+ TO_RW */ a FROM t")).size());

        st.executeQuery("SELECT a FROM t");
        closeFails(st, failure);
        assertEquals(1, st.executeUpdate("UPDATE t SET a = 1"));
    }

    private static void closeFails(final Statement st, final SQLException failure)
            throws Exception {
        final Field lastRs = LBStatement.class.getDeclaredField("lastRs");
        lastRs.setAccessible(true);
        lastRs.set(
                st,
                Proxy.newProxyInstance(
                        LbKitTest.class.getClassLoader(),
                        new Class<?>[] {ResultSet.class},
                        new InvocationHandler() {
                            public Object invoke(
                                    final Object proxy, final Method m, final Object[] args)
                                    throws SQLException {
                                if ("close".equals(m.getName())) {
                                    throw failure;
                                }
                                return "isClosed".equals(m.getName()) ? Boolean.FALSE : null;
                            }
                        }));
    }

    /**
     * r9 m7: in autocommit on a displaced write leg, a CallableStatement run again commits first
     * only what its own last run left open, as core's execute() does ({@code if (!completed)
     * complete()}). An autocommit UPDATE ended that run, and another CALL's transaction is open: it
     * stays open with its result set, whether the master is back or not.
     */
    @Test
    public void aCallRunAgainLeavesAnotherCallsTransactionOpenWithTheMasterBack() throws Exception {
        assertACallRunAgainLeavesAnotherCallsTransactionOpen(true);
    }

    @Test
    public void aCallRunAgainLeavesAnotherCallsTransactionOpenWithTheMasterDown() throws Exception {
        assertACallRunAgainLeavesAnotherCallsTransactionOpen(false);
    }

    private void assertACallRunAgainLeavesAnotherCallsTransactionOpen(final boolean masterBack)
            throws Exception {
        final LoadBalanceConnection conn = onTheAlternativeWriteBroker();
        final CallableStatement cs1 = conn.prepareCall("CALL p1()");
        cs1.execute();
        conn.createStatement().executeUpdate("UPDATE t SET a = 2"); // ends cs1's run
        final ResultSet rs = conn.prepareCall("CALL q()").executeQuery();
        assertTrue(rs.next());
        if (masterBack) {
            kit.brokerBack(kit.rw(1));
        }

        final int mark = kit.server.requests().size();
        cs1.execute();

        final List<KitServer.Request> sent = kit.server.requests();
        for (KitServer.Request each : sent.subList(mark, sent.size())) {
            assertTrue(sent.subList(mark, sent.size()).toString(), !"COMMIT".equals(each.what));
        }
        assertTrue("the other CALL's result set stays open", !rs.isClosed());
        assertTrue(rs.next());
        assertEquals(kit.rw(2), conn.getCurrentRwEndpoint().getId());
    }

    /**
     * ISSUE-42 with the transaction ends counted: a CallableStatement whose own run is still open
     * commits it before it runs again, so the write leg returns to the master.
     */
    @Test
    public void aCallRunAgainCommitsItsOwnOpenRunForTheFailback() throws Exception {
        final LoadBalanceConnection conn = onTheAlternativeWriteBroker();
        final CallableStatement cs = conn.prepareCall("CALL p1()");
        cs.execute();
        kit.brokerBack(kit.rw(1));

        final int mark = kit.server.requests().size();
        cs.execute();

        final List<KitServer.Request> sent = kit.server.requests();
        final String what = sent.subList(mark, sent.size()).toString();
        assertEquals(what, kit.rw(2), sent.get(mark).endpoint);
        assertEquals(what, "COMMIT", sent.get(mark).what);
        assertEquals(kit.rw(1), conn.getCurrentRwEndpoint().getId());
    }

    /**
     * An autocommit session whose write leg failed over to node 2, with the failback probed at
     * once.
     */
    private LoadBalanceConnection onTheAlternativeWriteBroker() throws SQLException {
        final LoadBalanceConnection conn =
                kit.open("readWeight=slave:1", "writeFailbackProbeIntervalMs", Integer.valueOf(0));
        final Statement st = conn.createStatement();
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        try {
            st.executeUpdate("UPDATE t SET a = 1");
        } catch (SQLException moved) {
            // the write leg moves to node 2
        }
        st.executeUpdate("UPDATE t SET a = 1");
        assertEquals(kit.rw(2), conn.getCurrentRwEndpoint().getId());
        return conn;
    }

    /**
     * r5 m17: reads that share the write connection (a master-role session, or one whose read
     * brokers all failed) prepare there. A prepare that times out fails as core's does, with -21031
     * from prepareStatement, and the session is closed.
     */
    @Test
    public void aPrepareThatTimesOutOnTheWriteConnectionFailsAsOnCore() throws Exception {
        assertPrepareTimesOutAsOnCore(kit.open("readWeight=master:1"));

        kit.server.fault(kit.ro(1), KitServer.Fault.REFUSE);
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        kit.brokerBack(kit.rw(1));
        assertPrepareTimesOutAsOnCore(kit.open("readWeight=slave:1"));
    }

    private void assertPrepareTimesOutAsOnCore(final Connection conn) throws Exception {
        conn.setNetworkTimeout(Executors.newSingleThreadExecutor(), 1000);
        kit.server.fault(kit.rw(1), KitServer.Fault.DIAL_TIMEOUT);
        try {
            conn.prepareStatement("SELECT a FROM t");
            fail("core reports the timeout from prepareStatement");
        } catch (SQLException timedOut) {
            assertEquals(cubrid.jdbc.jci.UErrorCode.ER_NETWORK_TIMEOUT, timedOut.getErrorCode());
        }
        assertTrue("core's timeout closed the connection", conn.isClosed());
    }

    /**
     * r5 m6: a session property that a failover rebinds is set again by the setter, not replayed as
     * a write; the record says which.
     */
    @Test
    public void aSetterAfterFailoverIsNotRecordedAsAWrite() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);

        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);

        assertEquals(kit.rw(2), ((LoadBalanceConnection) conn).getCurrentRwEndpoint().getId());
        boolean recorded = false;
        for (String line : kit.log()) {
            if (line.contains("leg rebound but not replayed")) {
                recorded = true;
                assertTrue(line, !line.contains("write may already have been applied"));
                assertTrue(line, line.contains("session property"));
            }
        }
        assertTrue(kit.log().toString(), recorded);
    }

    /**
     * r5 D2: a prepare on the write connection that gets no answer (-21024) fails in
     * prepareStatement(), as core's does, instead of waiting again in the execution.
     */
    @Test
    public void aWritePrepareThatTimesOutFailsInPrepareStatement() throws Exception {
        final Connection conn = kit.open("readWeight=slave:1");
        kit.server.failRequest("PREPARE UPDATE t SET a = 1", cubrid.jdbc.jci.UErrorCode.ER_TIMEOUT);
        try {
            conn.prepareStatement("UPDATE t SET a = 1");
            fail("core reports the timeout from prepareStatement");
        } catch (SQLException timedOut) {
            assertEquals(cubrid.jdbc.jci.UErrorCode.ER_TIMEOUT, timedOut.getErrorCode());
        }
    }

    /**
     * r5 D1: two threads share one connection, as JDBC allows. Core runs one statement at a time on
     * a connection, so a write waits for a read in flight. Here the write ran meanwhile, and when
     * the read then failed with its broker down, its failure was taken for one of the write leg:
     * the write connection was replaced by a new server session.
     */
    @Test(timeout = 60000)
    public void aStatementWaitsForAnotherThreadsStatementOnTheSameConnection() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        final String read = "SELECT a FROM t";
        final String write = "UPDATE t SET a = 1";
        final KitServer.Hold held = kit.server.hold("EXECUTE " + read);
        final List<Throwable> failures = Collections.synchronizedList(new ArrayList<Throwable>());
        final Thread reader = run(conn, read, failures);
        assertTrue(held.reached.await(10, java.util.concurrent.TimeUnit.SECONDS));
        final Thread writer = run(conn, write, failures);
        writer.join(500);
        final boolean wroteMeanwhile = sent("EXECUTE " + write);

        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);
        held.release.countDown();
        reader.join();
        writer.join();
        final Statement next = conn.createStatement();
        next.executeUpdate(write);
        next.close();

        assertEquals("[]", failures.toString());
        assertTrue("the write ran while the read was in flight", !wroteMeanwhile);
        assertEquals("the write leg kept its connection", 1, kit.server.dials(kit.rw(1)));
        for (String line : kit.log()) {
            assertTrue(line, line.indexOf("failed=" + kit.rw(1)) < 0);
        }
    }

    private static Thread run(
            final Connection conn, final String sql, final List<Throwable> failures) {
        final Thread t =
                new Thread(
                        new Runnable() {
                            public void run() {
                                try {
                                    final Statement s = conn.createStatement();
                                    s.execute(sql);
                                    s.close();
                                } catch (Throwable e) {
                                    failures.add(e);
                                }
                            }
                        });
        t.start();
        return t;
    }

    /**
     * r7 M2: a master-read session's read leg sits on a slave's read broker while the write leg is
     * back home. When that broker fails, the read leg climbs to its home, the write endpoint, and
     * shares the write connection there, as core's one connection keeps its session: it does not
     * open a second connection on that endpoint, which would take the write connection's place.
     */
    @Test
    public void aReadLegClimbingHomeToTheWriteEndpointKeepsTheWriteSession() throws Exception {
        final Connection conn =
                kit.open(
                        "readWeight=master:1",
                        "writeFailbackProbeIntervalMs",
                        Integer.valueOf(0),
                        "readFailbackProbeIntervalMs",
                        Integer.valueOf(600000));
        final Statement st = conn.createStatement();
        st.executeQuery("SELECT a FROM t").close();
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        st.executeQuery("SELECT a FROM t").close(); // the read leg moves to node 2's read broker
        kit.brokerBack(kit.rw(1));
        st.executeUpdate("UPDATE t SET a = 1"); // the write leg fails back home
        st.execute("SET @z = 9");
        kit.server.fault(kit.ro(2), KitServer.Fault.REFUSE);

        st.executeQuery("SELECT b FROM t").close(); // the read leg climbs home
        st.executeQuery("SELECT @z").close();

        final int session = physicalThatRan("SET @z = 9");
        assertEquals("one session for SET and SELECT", session, physicalThatRan("SELECT @z"));
        for (KitServer.Request r : kit.server.requests()) {
            assertTrue(
                    "the write connection was closed: " + r,
                    !(r.physical == session && r.what.equals("CLOSE")));
        }
        assertEquals(Collections.emptyList(), kit.legLeaks());
    }

    /**
     * r9 m23 (2b): a host given without a read port names one endpoint for both legs. Bound there
     * after the master's broker refused, the legs share one connection, and none is left open once
     * the session closes.
     */
    @Test
    public void legsBoundOnOneEndpointShareItsConnection() throws Exception {
        final KitServer server = new KitServer().node("oneportA", 33000).node("oneportB", 33000);
        server.fault("oneportA:33000", KitServer.Fault.REFUSE);
        final String url =
                "jdbc:cubrid:loadbalance://oneportA:33000,oneportB:33000/kitdb:::?readWeight=slave:1";
        final Properties info = new Properties();
        try {
            final Connection conn =
                    LoadBalanceConnection.openFromSettings(
                            url,
                            info,
                            LoadBalanceSettings.fromUrl(LoadBalanceUrlParser.parse(url), info),
                            server);
            final Statement st = conn.createStatement();
            st.execute("SET @z = 9");
            st.executeQuery("SELECT @z").close();
            st.executeUpdate("UPDATE t SET a = 1");
            assertEquals(server.requests().toString(), 1, server.live().size());

            conn.close();

            assertEquals(Collections.emptyList(), server.live());
        } finally {
            UUnreachableHostList.getInstance().remove("oneportA:33000");
        }
    }

    private int physicalThatRan(final String sql) {
        int found = -1;
        for (KitServer.Request r : kit.server.requests()) {
            if (r.code == 0 && r.what.endsWith(" " + sql)) {
                found = r.physical;
            }
        }
        assertTrue("ran: " + sql, found >= 0);
        return found;
    }

    private int prepares() {
        int n = 0;
        for (KitServer.Request r : kit.server.requests()) {
            if (r.what.startsWith("PREPARE ")) {
                n++;
            }
        }
        return n;
    }

    private int preparesOn(final String endpoint, final String sql) {
        int n = 0;
        for (KitServer.Request r : kit.server.requests()) {
            if (r.endpoint.equals(endpoint) && r.what.equals("PREPARE " + sql)) {
                n++;
            }
        }
        return n;
    }

    private boolean sent(final String what) {
        for (KitServer.Request r : kit.server.requests()) {
            if (r.what.equals(what)) {
                return true;
            }
        }
        return false;
    }

    /**
     * r9 m6: the write broker went away under a CALL, and the reconnect was refused (-21013). Core
     * with altHosts sends the CALL to the next host in the same call; LB runs it once on the write
     * leg that replaces the lost one, as it does an INSERT.
     */
    @Test
    public void aCallTheWriteBrokerCouldNotTakeRunsOnceOnTheNextWriteLeg() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        conn.setAutoCommit(false);
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        cs.setInt(1, 1);
        cs.execute();
        conn.commit();
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE); // first in its transaction: -21013

        cs.setInt(1, 2);
        cs.execute();
        conn.commit();

        assertEquals(Arrays.asList(kit.rw(1) + " [1]", kit.rw(2) + " [2]"), callsRun("CALL q(?)"));
    }

    /**
     * r9 m6: a CALL whose answer was lost (-21003) may have run, so it is not run again. Core
     * reports that loss inside a transaction only; outside one it sends the CALL again (r9 m21).
     */
    @Test
    public void aCallWhoseAnswerWasLostIsNotRunAgain() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        conn.setAutoCommit(false);
        final CallableStatement cs = conn.prepareCall("CALL q(?)");
        cs.setInt(1, 1);
        cs.execute();
        conn.commit();
        conn.createStatement().executeUpdate("UPDATE t SET a = 1"); // a transaction is open
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);

        cs.setInt(1, 2);
        try {
            cs.execute();
            fail("the answer was lost");
        } catch (SQLException lost) {
            assertEquals(cubrid.jdbc.jci.UErrorCode.ER_COMMUNICATION, lost.getErrorCode());
        }
        conn.rollback();

        assertEquals(Arrays.asList(kit.rw(1) + " [1]"), callsRun("CALL q(?)"));
    }

    /**
     * r9 m15: a Blob or Clob from createBlob()/createClob() belongs to the connection, as core's
     * does, so once the write leg is replaced it is read and written on the next one, as core's is
     * after its reconnect.
     */
    @Test
    public void aLobCreatedBeforeTheWriteLegChangedIsUsedOnTheNextOne() throws Exception {
        final LoadBalanceConnection conn = kit.open("readWeight=slave:1");
        final Blob blob = conn.createBlob();
        final Clob clob = conn.createClob();
        blob.setBytes(1, new byte[] {1, 2, 3});
        clob.setString(1, "abc");
        conn.createStatement().executeUpdate("UPDATE t SET a = 1"); // commits the LOBs' transaction
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        conn.createStatement().executeUpdate("UPDATE t SET a = 2"); // on node 2
        final int before = kit.server.requests().size();

        blob.getBytes(1, 3);
        blob.setBytes(4, new byte[] {4});
        clob.getSubString(1, 3);
        clob.setString(4, "d");
        conn.createBlob();

        final List<String> lob = new ArrayList<String>();
        for (KitServer.Request r :
                kit.server.requests().subList(before, kit.server.requests().size())) {
            if (r.what.startsWith("LOB_")) {
                lob.add(r.endpoint + " " + r.what + (r.code == 0 ? "" : " -> " + r.code));
            }
        }
        final String rw2 = kit.rw(2) + " ";
        assertEquals(
                Arrays.asList(
                        rw2 + "LOB_READ",
                        rw2 + "LOB_WRITE",
                        rw2 + "LOB_READ",
                        rw2 + "LOB_WRITE",
                        rw2 + "LOB_NEW"),
                lob);
    }

    /** Where {@code sql} ran as a CALL, with the values bound, in order. */
    private List<String> callsRun(final String sql) {
        final List<String> ran = new ArrayList<String>();
        for (KitServer.Request r : kit.server.requests()) {
            if (r.code == 0 && r.what.startsWith("CALL " + sql)) {
                ran.add(r.endpoint + r.what.substring(("CALL " + sql).length()));
            }
        }
        return ran;
    }
}
