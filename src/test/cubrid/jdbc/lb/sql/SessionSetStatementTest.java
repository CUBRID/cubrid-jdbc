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

package cubrid.jdbc.lb.sql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public class SessionSetStatementTest {

    /** What {@code execute} runs of {@code sql}: every statement. */
    private static SessionSetStatement parse(final String sql) {
        return SessionSetStatement.parse(sql, true);
    }

    private static Map<String, String> replay(final String sql) {
        return parse(sql).getReplay();
    }

    private static List<String> replayed(final String sql) {
        return new ArrayList<String>(replay(sql).values());
    }

    private static Set<String> pins(final String sql) {
        return parse(sql).getPins();
    }

    private static Set<String> unpins(final String sql) {
        return parse(sql).getUnpins();
    }

    private static Set<String> only(final String reason) {
        return Collections.singleton(reason);
    }

    private static void assertUntracked(final String sql) {
        assertFalse(sql, parse(sql).changesSession());
    }

    @Test
    public void namesAndTimezoneAreReplayedVerbatim() {
        assertEquals(
                "SET NAMES utf8 COLLATE utf8_bin",
                replay("SET NAMES utf8 COLLATE utf8_bin").get(SessionSetStatement.NAMES_KEY));
        assertEquals("set names euckr", replay("set names euckr;").get("NAMES"));
        assertEquals(
                "SET TIMEZONE 'Asia/Seoul'",
                replay("  SET TIMEZONE 'Asia/Seoul'").get(SessionSetStatement.TIMEZONE_KEY));
        assertEquals(
                "set time zone '+09:00'",
                replay("set time zone '+09:00'").get(SessionSetStatement.TIMEZONE_KEY));
    }

    @Test
    public void sessionParametersAreReplayedOnePerKey() {
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'default_week_format=1'"),
                replayed("set system parameters 'default_week_format=1'"));
        assertEquals(
                Arrays.asList(
                        "SET SYSTEM PARAMETERS 'intl_date_lang=ko_KR'",
                        "SET SYSTEM PARAMETERS 'return_null_on_function_errors=yes'"),
                replayed(
                        "SET SYSTEM PARAMETERS 'intl_date_lang=ko_KR; return_null_on_function_errors"
                                + "=yes'"));
        // SET TIMEZONE and the timezone parameter change one setting, so they share a key.
        assertTrue(
                replay("set system parameters 'timezone=UTC'")
                        .containsKey(SessionSetStatement.TIMEZONE_KEY));
    }

    /** {@code login()} changes the session's user, so the read leg logs in too. */
    @Test
    public void loginIsReplayed() {
        final String key = SessionSetStatement.LOGIN_KEY;
        assertEquals(
                "CALL login('u', 'pw') ON CLASS db_user",
                replay("CALL login('u', 'pw') ON CLASS db_user").get(key));
        assertEquals(
                "call /* c */ LOGIN ('u', 'pw') on class db_user",
                replay("  call /* c */ LOGIN ('u', 'pw') on class db_user").get(key));
        assertEquals(
                "CALL login('u', 'pw') ON CLASS db_user",
                replay("CALL login('u', 'pw') ON CLASS db_user; SELECT 1").get(key));
        assertEquals(only(key), pins("CALL login(?, ?) ON CLASS db_user"));
        assertUntracked("CALL login_audit('u')");
        assertUntracked("CALL p()");
    }

    /** The engine reads a quoted routine name as the same name, so these log in too. */
    @Test
    public void quotedLoginIsLogin() {
        final String key = SessionSetStatement.LOGIN_KEY;
        assertEquals(
                "CALL \"login\"('u', 'pw') ON CLASS db_user",
                replay("CALL \"login\"('u', 'pw') ON CLASS db_user").get(key));
        assertEquals(
                "call /* c */ `LOGIN` ('u', 'pw') on class db_user",
                replay("call /* c */ `LOGIN` ('u', 'pw') on class db_user").get(key));
        assertEquals(only(key), pins("CALL [login](?, ?) ON CLASS db_user"));
        assertUntracked("CALL \"login_audit\"('u')");
        assertUntracked("CALL \"log\"\"in\"('u')");
        assertUntracked("CALL [login]");
    }

    /**
     * Without the class db_user as its target the server runs a stored procedure named login, or
     * fails; running it again on another leg would run the procedure again (r5 M3).
     */
    @Test
    public void loginWithoutTheDbUserClassIsAProcedureCall() {
        assertUntracked("CALL login('alice', '10.0.0.1')");
        assertUntracked("CALL login(?, ?)");
        assertNull(parse("CALL login(?, ?)").getBoundKey());
        assertUntracked("CALL login('u', ') ON CLASS db_user')");
        assertUntracked("CALL login('u', 'pw') ON CLASS login_audit");
        assertUntracked("CALL login('u', 'pw') ON db_user");
    }

    /** The server drops an owner before the name: a login under any owner is a login. */
    @Test
    public void loginUnderAnOwnerIsLogin() {
        final String key = SessionSetStatement.LOGIN_KEY;
        assertEquals(
                "CALL dba.login('u', 'pw') ON CLASS db_user",
                replay("CALL dba.login('u', 'pw') ON CLASS db_user").get(key));
        assertEquals(
                "CALL [dba] . \"login\"('u', 'pw') ON CLASS db_user",
                replay("CALL [dba] . \"login\"('u', 'pw') ON CLASS db_user").get(key));
        assertEquals(
                "CALL u_2.login(CLASS db_user, 'u', 'pw')",
                replay("CALL u_2.login(CLASS db_user, 'u', 'pw')").get(key));
        assertUntracked("CALL dba.login('alice')");
        assertUntracked("CALL login.p('u') ON CLASS db_user");
    }

    /** The server also takes the class as the first argument, and its name quoted. */
    @Test
    public void loginOnTheDbUserClassGivenFirstOrQuotedIsLogin() {
        final String key = SessionSetStatement.LOGIN_KEY;
        assertEquals(
                "CALL login(CLASS db_user, 'u', 'pw')",
                replay("CALL login(CLASS db_user, 'u', 'pw')").get(key));
        assertEquals(
                "call login( /* c */ class [DB_USER] , 'u', 'pw')",
                replay("call login( /* c */ class [DB_USER] , 'u', 'pw')").get(key));
        assertEquals(
                "CALL login('u', f(')')) ON /* c */ CLASS \"db_user\"",
                replay("CALL login('u', f(')')) ON /* c */ CLASS \"db_user\"").get(key));
        assertEquals(key, parse("CALL login(CLASS db_user, ?, ?)").getBoundKey());
    }

    /** A parameter LB cannot place pins. */
    @Test
    public void unknownParameterPinsUntilClose() {
        final Set<String> unknown = only(SessionSetStatement.UNKNOWN_PIN);
        assertEquals(unknown, pins("set system parameters 'compat_mode=mysql'"));
        assertEquals(unknown, pins("set system parameters 'no_equals_sign'"));
        assertEquals(unknown, pins("set system parameters ?"));
    }

    /** Session-scoped in every release that reads it (10.2 to 11.4), so the read leg gets it. */
    @Test
    public void numericDivisionScaleIsReplayed() {
        final String sql = "set system parameters 'compat_numeric_division_scale=yes'";
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'compat_numeric_division_scale=yes'"),
                replayed(sql));
        assertTrue(pins(sql).isEmpty());
    }

    /**
     * A server- or CAS-wide parameter changed the RW node only: reported, not replayed or pinned.
     */
    @Test
    public void nonSessionParameterIsReportedWithoutPin() {
        SessionSetStatement s = parse("set system parameters 'group_concat_max_len=10000'");
        assertEquals(Arrays.asList("group_concat_max_len"), s.getNonSessionParams());
        assertTrue(s.getPins().isEmpty());
        assertTrue(s.getReplay().isEmpty());

        s = parse("set system parameters 'default_week_format=1; error_log_level=warning'");
        assertEquals(Arrays.asList("error_log_level"), s.getNonSessionParams());
        assertTrue(s.getPins().isEmpty());
        assertEquals(1, s.getReplay().size());
    }

    /**
     * The engine splits a parameter list on white space too (prm_get_next_param_value): the ';'
     * between pairs and the '=' after a name are optional.
     */
    @Test
    public void aListSplitOnWhiteSpaceIsReadAsTheEngineReadsIt() {
        SessionSetStatement s =
                parse("SET SYSTEM PARAMETERS 'group_concat_max_len=4096 default_week_format=3'");
        assertEquals(Arrays.asList("group_concat_max_len"), s.getNonSessionParams());
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'default_week_format=3'"),
                new ArrayList<String>(s.getReplay().values()));

        s = parse("SET SYSTEM PARAMETERS 'default_week_format=3 group_concat_max_len=4096'");
        assertEquals(Arrays.asList("group_concat_max_len"), s.getNonSessionParams());
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'default_week_format=3'"),
                new ArrayList<String>(s.getReplay().values()));

        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'default_week_format=3'"),
                replayed(
                        "SET SYSTEM PARAMETERS"
                                + " 'optimizer_enable_merge_join=no default_week_format=3'"));
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'default_week_format=3'"),
                replayed("SET SYSTEM PARAMETERS 'default_week_format 3'"));
    }

    @Test
    public void aStatementThatPreparesOrDropsANamedStatementIsFound() {
        assertTrue(SessionSetStatement.preparesOrDropsAStatement("PREPARE s FROM 'SELECT 1'"));
        assertTrue(
                SessionSetStatement.preparesOrDropsAStatement(
                        "SELECT 1; /* c */ deallocate prepare s"));
        assertTrue(SessionSetStatement.preparesOrDropsAStatement("SELECT 1;DROP PREPARE s"));
        assertFalse(SessionSetStatement.preparesOrDropsAStatement("SELECT 'PREPARE s' FROM t"));
        assertFalse(SessionSetStatement.preparesOrDropsAStatement("EXECUTE s; DROP TABLE t"));
    }

    /** r5 m20: DROP VARIABLE drops a variable of the session, as DEALLOCATE VARIABLE does. */
    @Test
    public void droppingAVariableChangesTheSession() {
        assertTrue(SessionSetStatement.preparesOrDropsAStatement("SELECT 1; DROP VARIABLE @v"));
        assertTrue(SessionSetStatement.preparesOrDropsAStatement("drop /* c */ variable v1, v2"));
        assertTrue(SessionSetStatement.preparesOrDropsAStatement("DEALLOCATE VARIABLE @v"));
        assertFalse(SessionSetStatement.preparesOrDropsAStatement("DROP VIEW v"));
    }

    /**
     * r9 m2: a TO_RO string that changes the session runs on RW, so a change either reading of a
     * backslash finds counts.
     */
    @Test
    public void aChangeEitherReadingOfABackslashFindsCounts() {
        assertTrue(
                SessionSetStatement.assignsUserVariable(
                        "SELECT /*+ TO_RO */ 'It\\'s', @a := 1 FROM db_root"));
        assertTrue(
                SessionSetStatement.preparesOrDropsAStatement(
                        "SELECT 'a\\'', 'b'; DROP VARIABLE v; -- '"));
        assertFalse(SessionSetStatement.assignsUserVariable("SELECT '@a := 1\\b' FROM t"));
        assertFalse(
                SessionSetStatement.preparesOrDropsAStatement("SELECT 'x; DROP VARIABLE v\\b'"));
    }

    /**
     * r9 m3: a variable name is an identifier as the engine reads it: {@code #} and every non-ASCII
     * character are identifier characters.
     */
    @Test
    public void aVariableNameWithHashOrASymbolIsOneName() {
        for (String sql :
                new String[] {
                    "SELECT /*+ TO_RO */ @a#b := 1 FROM db_root",
                    "SELECT /*+ TO_RO */ @점수★ := 1 FROM db_root",
                    "SELECT /*+ TO_RO */ @x① := 1 FROM db_root",
                    "SELECT /*+ TO_RO */ 1 FROM db_root; SET @a#b = 1"
                }) {
            assertTrue(sql, SessionSetStatement.assignsUserVariable(sql));
        }
        assertEquals(only(SessionSetStatement.EXEC_STATS_PIN), pins("SET @collect_exec_stats = 1"));
        assertEquals(Collections.<String>emptySet(), pins("SET @collect_exec_stats#2 = 1"));
    }

    /**
     * r9 C1: {@code no_backslash_escapes} is the server's, and the two readings of a backslash may
     * find different statements. What only one finds ran on one kind of server only: it is neither
     * replayed nor pinned (spec 15.3). Quotes doubled, as the default server reads them, hide a SET
     * the other reading finds; {@code 'It\'s'} ends where only a server with {@code
     * no_backslash_escapes=no} ends it (r3 m3), and a comment may hide a quote from one reading.
     */
    @Test
    public void aSetOnlyOneReadingOfABackslashFindsIsNeitherReplayedNorPinned() {
        final String[] oneReadingOnly = {
            "SELECT a FROM t WHERE b = 'z\\''; SET OPTIMIZATION LEVEL 2; -- '",
            "SELECT a FROM t WHERE b = 'z\\''; SET @collect_exec_stats = 1; -- '",
            "SELECT 'It\\'s' FROM t; SET NAMES euckr",
            "SELECT 'It\\'s' FROM t; SET TIMEZONE 'Asia\\/Seoul'",
            "SELECT 'C:\\'; SET NAMES utf8; -- \\''",
            "SET SYSTEM PARAMETERS 'timezone=\\'Asia/Seoul\\''",
            "SET SYSTEM PARAMETERS 'timezone=\\'Asia Seoul\\'; default_week_format=3'"
        };
        for (String sql : oneReadingOnly) {
            final SessionSetStatement set = parse(sql);
            assertFalse(sql, set.changesSession());
            assertTrue(sql, set.getPinsIfFailed().isEmpty());
        }
        // What both readings find still counts.
        assertEquals(
                Arrays.asList("SET NAMES utf8", "SET TIMEZONE 'Asia/Seoul'"),
                replayed("SET NAMES utf8; SELECT 'a\\b'; SET TIMEZONE 'Asia/Seoul'"));
    }

    /**
     * r9 M1: {@code executeQuery}, {@code executeUpdate} and a batch entry run the first statement
     * of a string. What follows it changed nothing, and the first failing changed nothing either; a
     * bound login is replayed with its values only when it is the whole text.
     */
    @Test
    public void aCallThatRunsTheFirstStatementChangesWhatThatOneDoes() {
        final String update = "UPDATE t SET s = s; SET TIMEZONE 'Asia/Tokyo'";
        assertFalse(SessionSetStatement.parse(update, false).changesSession());
        assertTrue(SessionSetStatement.parse(update, false).getPinsIfFailed().isEmpty());
        assertEquals(only("PARAM:TIMEZONE"), parse(update).getPinsIfFailed());

        final SessionSetStatement set =
                SessionSetStatement.parse("SET NAMES utf8; SET TIMEZONE 'Asia/Tokyo'", false);
        assertEquals(
                Arrays.asList("SET NAMES utf8"), new ArrayList<String>(set.getReplay().values()));
        assertTrue(set.getPinsIfFailed().isEmpty());

        final String login = "CALL login(?, ?) ON CLASS db_user";
        assertEquals(
                SessionSetStatement.LOGIN_KEY,
                SessionSetStatement.parse(login + ";", false).getBoundKey());
        final SessionSetStatement loginFirst =
                SessionSetStatement.parse(login + "; SELECT 1", false);
        assertNull(loginFirst.getBoundKey());
        assertEquals(only(SessionSetStatement.LOGIN_KEY), loginFirst.getPins());
        // Readings that end the first statement at different places agree on none of it.
        assertFalse(
                SessionSetStatement.parse(
                                "SET NAMES 'utf8\\'; SET TIMEZONE 'Asia/Tokyo'; -- \\''", false)
                        .changesSession());
    }

    /**
     * r6 M3: the escaped reading only finds a statement; the text replayed is the one written,
     * which the server reads as it read the original. A password with a backslash was replayed as
     * {@code 'Pa__s1'}.
     */
    @Test
    public void aStatementWithABackslashIsReplayedAsWritten() {
        assertEquals(
                Arrays.asList("CALL login('alice', 'Pa\\ss1') ON CLASS db_user"),
                replayed("CALL login('alice', 'Pa\\ss1') ON CLASS db_user"));
        assertEquals(
                Arrays.asList("SET TIMEZONE 'Asia\\Seoul'"),
                replayed("SET TIMEZONE 'Asia\\Seoul'"));
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'timezone=Asia\\Seoul'"),
                replayed("SET SYSTEM PARAMETERS 'timezone=Asia\\Seoul'"));
    }

    /**
     * r7 m3: a parameter whose value has a backslash is replayed as written, which the server read:
     * unescaping only the doubled quotes and quoting the value again made {@code \'} a {@code \''},
     * a syntax error, and a write leg that replays it could not open. Its other pairs, read as the
     * server reads the list, keep their own keys. A value {@code \'} escapes is read one way only.
     */
    @Test
    public void aParameterWithABackslashIsReplayedAsWritten() {
        final SessionSetStatement s =
                parse("SET SYSTEM PARAMETERS 'timezone=Asia\\Seoul; default_week_format=3'");
        assertEquals(
                "SET SYSTEM PARAMETERS 'timezone=Asia\\Seoul'",
                s.getReplay().get(SessionSetStatement.TIMEZONE_KEY));
        assertEquals(
                "SET SYSTEM PARAMETERS 'default_week_format=3'",
                s.getReplay().get("PARAM:DEFAULT_WEEK_FORMAT"));
        // Quoted again, a '"' in the value would take a backslash the server may read as an escape.
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'intl_date_lang=''a \"b'''"),
                replayed("SET SYSTEM PARAMETERS 'intl_date_lang=''a \"b'''"));
    }

    /** The engine reads '@' as a token of its own: white space or a comment may follow it. */
    @Test
    public void aVariableNameAfterSpaceOrCommentIsSeen() {
        assertEquals(
                only(SessionSetStatement.EXEC_STATS_PIN), pins("SET @ collect_exec_stats = 1"));
        assertEquals(
                only(SessionSetStatement.EXEC_STATS_PIN),
                pins("SET @/* on */collect_exec_stats = 1"));
        assertTrue(
                SessionSetStatement.assignsUserVariable("SELECT /*+ TO_RO */ a, @ v := 1 FROM t"));
    }

    /** A name with no value fails in the engine; what it would have set is unknown. */
    @Test
    public void aNameWithNoValueIsAnUnknownChange() {
        assertEquals(
                only(SessionSetStatement.UNKNOWN_PIN),
                pins("SET SYSTEM PARAMETERS 'default_week_format'"));
    }

    @Test
    public void parametersThatChangeNoReadAreIgnored() {
        assertUntracked("set system parameters 'xasl_debug_dump=yes'");
        assertUntracked("set system parameters 'insert_execution_mode=1; csql_auto_commit=no'");
        assertUntracked("set system parameters 'deduplicate_key_level=10'");
        // Session-scoped from 11.4 only, and it sets how a hash scan runs, not what a read returns.
        assertUntracked("set system parameters 'max_hash_list_scan_size=8M'");
        assertEquals(
                Arrays.asList("SET SYSTEM PARAMETERS 'timezone=UTC'"),
                replayed("set system parameters 'like_term_selectivity=0.1; timezone=UTC'"));
    }

    @Test
    public void transactionSettingsAreReplayedUnderOneKeyEach() {
        assertEquals(
                "SET TRANSACTION ISOLATION LEVEL READ COMMITTED",
                replay("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                        .get(SessionSetStatement.ISOLATION_LEVEL_KEY));
        assertTrue(
                replay("set system parameters 'isolation_level=4'")
                        .containsKey(SessionSetStatement.ISOLATION_LEVEL_KEY));
        assertEquals(
                "set transaction lock timeout 5",
                replay("set transaction lock timeout 5;")
                        .get(SessionSetStatement.LOCK_TIMEOUT_KEY));
        // lock_timeout_in_secs is the deprecated half of the lock_timeout pair.
        assertTrue(
                replay("set system parameters 'lock_timeout_in_secs=5'")
                        .containsKey(SessionSetStatement.LOCK_TIMEOUT_KEY));
    }

    /** One statement setting both is replayed as two, each under its own key. */
    @Test
    public void transactionStatementSettingBothIsSplit() {
        assertEquals(
                Arrays.asList(
                        "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE",
                        "SET TRANSACTION LOCK TIMEOUT 5"),
                replayed("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE, LOCK TIMEOUT 5"));
        assertEquals(
                "set transaction isolation level 4",
                replay("set transaction lock timeout ?, isolation level 4")
                        .get(SessionSetStatement.ISOLATION_LEVEL_KEY));
        assertEquals(
                only(SessionSetStatement.LOCK_TIMEOUT_KEY),
                pins("set transaction lock timeout ?, isolation level 4"));
        // A comma inside an isolation level name does not start a second clause.
        assertEquals(
                Arrays.asList(
                        "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ CLASS, READ COMMITTED"
                                + " INSTANCES"),
                replayed(
                        "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ CLASS, READ COMMITTED"
                                + " INSTANCES"));
    }

    /** r9 m4: a clause is named by its first word, not by a word in a comment. */
    @Test
    public void aCommentDoesNotNameATransactionClause() {
        final String isolation =
                "SET TRANSACTION ISOLATION LEVEL READ COMMITTED /* lock timeout stays */";
        assertEquals(isolation, replay(isolation).get(SessionSetStatement.ISOLATION_LEVEL_KEY));
        assertEquals(Collections.emptySet(), pins(isolation));
        final String lock = "SET TRANSACTION LOCK TIMEOUT 10 -- not the isolation level";
        assertEquals(lock, replay(lock).get(SessionSetStatement.LOCK_TIMEOUT_KEY));
        assertEquals(Collections.emptySet(), pins(lock));
        final String before = "SET TRANSACTION /* isolation */ LOCK TIMEOUT 10";
        assertEquals(
                Collections.singleton(SessionSetStatement.LOCK_TIMEOUT_KEY),
                replay(before).keySet());
        assertEquals(
                Arrays.asList(
                        "SET TRANSACTION ISOLATION LEVEL 4 /* no lock timeout */",
                        "SET TRANSACTION LOCK TIMEOUT 5"),
                replayed(
                        "SET TRANSACTION ISOLATION LEVEL 4 /* no lock timeout */, LOCK TIMEOUT 5"));
    }

    @Test
    public void optimizationLevelIsReplayedLikeItsParameter() {
        // Levels 2/258/514 plan without executing, so a read leg left at 1 would return rows.
        assertEquals(
                "SET OPTIMIZATION LEVEL 2",
                replay("SET OPTIMIZATION LEVEL 2").get("PARAM:OPTIMIZATION_LEVEL"));
        assertTrue(
                replay("set system parameters 'optimization_level=1'")
                        .containsKey("PARAM:OPTIMIZATION_LEVEL"));
        assertEquals(only("PARAM:OPTIMIZATION_LEVEL"), pins("SET OPTIMIZATION LEVEL ?"));
        assertEquals(only(SessionSetStatement.UNKNOWN_PIN), pins("SET OPTIMIZATION FOO 1"));
    }

    /** The cost functions belong to the CAS process, not to the session, and change no result. */
    @Test
    public void optimizationCostIsReportedAndPinsNothing() {
        SessionSetStatement s = parse("SET OPTIMIZATION COST 'iscan' '0'");

        assertEquals(Arrays.asList("optimization cost"), s.getNonSessionParams());
        assertTrue(s.getPins().isEmpty());
        assertTrue(s.getReplay().isEmpty());
        assertTrue(s.changesSession());
    }

    /** The two forms the server accepts values for; a run's values make them replayable. */
    @Test
    public void aLoginOrALockTimeoutGivenValuesNamesItsKey() {
        assertEquals(
                SessionSetStatement.LOGIN_KEY,
                parse("CALL login(?, ?) ON CLASS db_user").getBoundKey());
        assertEquals(
                SessionSetStatement.LOCK_TIMEOUT_KEY,
                parse("SET TRANSACTION LOCK TIMEOUT ?").getBoundKey());
        assertEquals(
                "one statement and a ';' after it",
                SessionSetStatement.LOGIN_KEY,
                parse("CALL login(?, ?) ON CLASS db_user;").getBoundKey());
        // Without the values it pins under the same key, as before.
        assertEquals(
                only(SessionSetStatement.LOGIN_KEY), pins("CALL login(?, ?) ON CLASS db_user"));
    }

    /**
     * r9 m1: a backslash both readings agree on keeps what a string pins if it fails and a login's
     * values, as the same text without it does.
     */
    @Test
    public void aBackslashKeepsWhatAFailedStringPinsAndALoginsValues() {
        assertEquals(
                only("NAMES"),
                parse("SET NAMES utf8; INSERT INTO paths VALUES ('C:\\temp')").getPinsIfFailed());
        assertEquals(
                SessionSetStatement.LOGIN_KEY,
                parse("CALL login('dom\\user', ?) ON CLASS db_user").getBoundKey());
    }

    @Test
    public void noOtherStatementNamesABoundKey() {
        assertNull(parse("CALL login('u', 'p') ON CLASS db_user").getBoundKey());
        assertNull(parse("SET NAMES ?").getBoundKey());
        assertNull(parse("SET OPTIMIZATION LEVEL ?").getBoundKey());
        assertNull(parse("SET TRANSACTION ISOLATION LEVEL ?").getBoundKey());
        assertNull(parse("SET TRANSACTION LOCK TIMEOUT ?; SET NAMES utf8").getBoundKey());
        assertNull(parse("SET TRANSACTION ISOLATION LEVEL 4, LOCK TIMEOUT ?").getBoundKey());
        assertNull(parse("SELECT 1 FROM db_root").getBoundKey());
    }

    /** Both legs trace; SHOW TRACE then runs where the traced query ran. */
    @Test
    public void queryTraceIsReplayedUnderOneKey() {
        final String key = SessionSetStatement.QUERY_TRACE_KEY;
        assertEquals("SET TRACE ON", replay("SET TRACE ON").get(key));
        assertEquals("set trace on output json", replay("set trace on output json").get(key));
        assertEquals("SET TRACE OFF", replay("SET TRACE OFF").get(key));
        assertEquals(
                "SET SYSTEM PARAMETERS 'query_trace=yes'",
                replay("set system parameters 'query_trace=yes'").get(key));
        assertTrue(pins("SET TRACE ON").isEmpty());
        assertFalse(replay("set system parameters 'query_trace_format=json'").isEmpty());
    }

    /**
     * SHOW EXEC STATISTICS reports what its own session collected so far, and a session collects
     * only while its {@code @collect_exec_stats} is on: split over two legs the totals would
     * differ.
     */
    @Test
    public void execStatisticsCollectionPinsUntilTurnedOff() {
        final Set<String> stats = only(SessionSetStatement.EXEC_STATS_PIN);
        assertEquals(stats, pins("SET @collect_exec_stats = 1"));
        assertEquals(stats, pins("set @COLLECT_EXEC_STATS := 1"));
        assertEquals(stats, pins("SET @a = (1, 2), @collect_exec_stats = 1"));
        assertEquals(stats, pins("SET @collect_exec_stats = ?"));
        assertEquals(stats, unpins("SET @collect_exec_stats = 0 -- off"));
        assertEquals(stats, unpins("SET @collect_exec_stats = 0, @v = 1"));
        assertUntracked("SET @collect_exec_statsx = 1, @v = '@collect_exec_stats'");
    }

    /** The variable is the same one however it is written: with a comment, quoted, or by :=. */
    @Test
    public void execStatisticsSwitchIsReadInEveryFormTheServerTakes() {
        final Set<String> stats = only(SessionSetStatement.EXEC_STATS_PIN);
        final String[] on = {
            "SET /*c*/ @collect_exec_stats = 1",
            "SET\n-- turn on\n@collect_exec_stats = 1",
            "SET @collect_exec_stats /*on*/ = 1",
            "SET @a = 1, /*c*/ @collect_exec_stats = 1",
            "SET @\"collect_exec_stats\" = 1",
            "SELECT @collect_exec_stats := 1 FROM db_root",
            "SELECT 1 FROM db_root; SELECT @collect_exec_stats := 1 FROM db_root",
        };
        for (String sql : on) {
            assertEquals(sql, stats, pins(sql));
        }
        assertEquals(stats, unpins("SET /*c*/ @collect_exec_stats = 0"));
        assertUntracked("SELECT @collect_exec_stats FROM db_root");
        assertUntracked("SELECT 1 FROM t WHERE @collect_exec_stats = 1");
        assertUntracked("SET @a = (SELECT 1 FROM db_root WHERE @collect_exec_stats = 1)");
    }

    @Test
    public void otherStatementsAreNotTracked() {
        assertUntracked("SET @v = 1");
        assertUntracked("SELECT 'set names utf8' FROM t");
        assertUntracked("SETTINGS");
        assertUntracked(null);
        assertUntracked("SELECT 1; SELECT 2");
    }

    /** A bound value is not in the text, so the setting pins until a literal SET of it. */
    @Test
    public void boundValuePinsUnderItsSetting() {
        assertEquals(only(SessionSetStatement.TIMEZONE_KEY), pins("SET TIMEZONE ?"));
        assertEquals(only(SessionSetStatement.NAMES_KEY), pins("SET NAMES ?"));
        assertEquals(
                only(SessionSetStatement.ISOLATION_LEVEL_KEY),
                pins("SET TRANSACTION ISOLATION LEVEL ?"));
    }

    /** Each statement of a multi-statement string counts on its own; a later one wins. */
    @Test
    public void multiStatementStringIsReadInOrder() {
        assertEquals(Arrays.asList("SET NAMES utf8"), replayed("SELECT 1; SET NAMES utf8"));
        assertEquals(Arrays.asList("SET NAMES utf8"), replayed("SET NAMES utf8;  -- done\n"));
        assertEquals(
                Arrays.asList("SET NAMES euckr", "SET TIMEZONE 'UTC'"),
                replayed("SET NAMES euckr; SELECT 2; SET TIMEZONE 'UTC'"));
        assertEquals(Arrays.asList("SET NAMES euckr"), replayed("SET NAMES utf8; SET NAMES euckr"));

        final String stats = "SET @collect_exec_stats = 1; SET NAMES utf8";
        assertEquals(only(SessionSetStatement.EXEC_STATS_PIN), pins(stats));
        assertEquals(Arrays.asList("SET NAMES utf8"), replayed(stats));

        final String onOff = "SET @collect_exec_stats = 1; SET @collect_exec_stats = 0";
        assertTrue(pins(onOff).isEmpty());
        assertEquals(only(SessionSetStatement.EXEC_STATS_PIN), unpins(onOff));
        assertEquals(Arrays.asList("SET TRACE OFF"), replayed("SET TRACE ON; SET TRACE OFF"));

        assertTrue(pins("SET TIMEZONE ?; SET TIMEZONE 'UTC'").isEmpty());
        assertEquals(
                Arrays.asList("SET TIMEZONE 'UTC'"),
                replayed("SET TIMEZONE ?; SET TIMEZONE 'UTC'"));
        assertEquals(
                only(SessionSetStatement.TIMEZONE_KEY), pins("SET TIMEZONE 'UTC'; SET TIMEZONE ?"));
        assertTrue(replay("SET TIMEZONE 'UTC'; SET TIMEZONE ?").isEmpty());
    }

    /** A failed string may have run any of its SETs; a single failed statement ran none. */
    @Test
    public void everySettingOfAMultiStatementStringPinsIfItFails() {
        assertEquals(
                new ArrayList<String>(
                        Arrays.asList(
                                SessionSetStatement.NAMES_KEY, SessionSetStatement.EXEC_STATS_PIN)),
                new ArrayList<String>(
                        parse("SET NAMES utf8; SET @collect_exec_stats = 0; SELECT 1")
                                .getPinsIfFailed()));
        assertEquals(
                only(SessionSetStatement.UNKNOWN_PIN),
                parse("SELECT 1; SET SYSTEM PARAMETERS 'no_such=1'").getPinsIfFailed());
        assertTrue(parse("SET NAMES utf8").getPinsIfFailed().isEmpty());
        assertTrue(parse("SET NAMES utf8;").getPinsIfFailed().isEmpty());
        assertTrue(
                parse("SET TRANSACTION ISOLATION LEVEL 4, LOCK TIMEOUT 5")
                        .getPinsIfFailed()
                        .isEmpty());
        assertTrue(
                parse("SELECT 1; SET SYSTEM PARAMETERS 'sort_buffer_size=1M'")
                        .getPinsIfFailed()
                        .isEmpty());
    }

    @Test
    public void quoteInsideParameterValueIsEscapedForReplay() {
        assertEquals(
                "SET SYSTEM PARAMETERS 'intl_date_lang=it''s'",
                replay("set system parameters 'intl_date_lang=it''s'").get("PARAM:INTL_DATE_LANG"));
    }

    @Test
    public void assignmentOfAUserVariableIsRecognized() {
        final String[] assign = {
            "SET @a = 5",
            "set @a := 5",
            "SET /* c */ @a = 5",
            "SET @x = 1, @a = 5",
            "SET @\"a\" = 5",
            "SELECT 1 FROM db_root; SET @a = 5",
            "SELECT @a := 5 FROM db_root",
            "SELECT @a /* c */ := @a + 1 FROM db_root",
        };
        for (String sql : assign) {
            assertTrue(sql, SessionSetStatement.assignsUserVariable(sql));
        }
    }

    @Test
    public void readOfAUserVariableIsNotAnAssignment() {
        final String[] read = {
            "SELECT @a FROM db_root",
            "SELECT 1 FROM t WHERE @a = 5",
            "UPDATE t SET v = 1 WHERE k = @a",
            "SET NAMES utf8; SELECT 1 FROM t WHERE @a = 5",
            "SELECT '@a := 5' FROM db_root",
            "SELECT 1 /* SET @a = 5 */ FROM db_root",
            "SELECT 1 FROM db_root",
        };
        for (String sql : read) {
            assertFalse(sql, SessionSetStatement.assignsUserVariable(sql));
        }
    }

    /**
     * r6 m5: creating a routine runs none of its body, so nothing in it changes the session; a
     * statement after the body runs and does. The routine is one statement however many ';' its
     * body holds.
     */
    @Test
    public void aRoutineBodyChangesNoSessionButAStatementAfterItDoes() {
        final String body = "CREATE PROCEDURE p() AS n INT; BEGIN SELECT 1 INTO n FROM db_root; ";
        assertUntracked(body + "SELECT @collect_exec_stats := 1 INTO n FROM db_root; END");
        assertFalse(
                SessionSetStatement.assignsUserVariable(
                        body + "SELECT @a := 1 INTO n FROM db_root; END"));
        assertTrue(
                SessionSetStatement.assignsUserVariable(body + "END; SELECT @a := 1 FROM db_root"));
        assertEquals(
                "SET NAMES utf8",
                replay(body + "END; SET NAMES utf8").get(SessionSetStatement.NAMES_KEY));
        assertEquals(
                only(SessionSetStatement.NAMES_KEY),
                parse(body + "END; SET NAMES utf8").getPinsIfFailed());
        assertTrue(parse(body + "SET NAMES utf8; END").getPinsIfFailed().isEmpty());
        assertTrue(SessionSetStatement.preparesOrDropsAStatement(body + "END; DROP VARIABLE v"));
    }

    /** Statistics collection and a lock timeout leave how a statement compiles alone. */
    @Test
    public void onlySomePinReasonsChangeHowAStatementCompiles() {
        assertFalse(SessionSetStatement.changesCompilation(Collections.<String>emptySet()));
        assertFalse(
                SessionSetStatement.changesCompilation(
                        Arrays.asList(
                                SessionSetStatement.EXEC_STATS_PIN,
                                SessionSetStatement.LOCK_TIMEOUT_KEY)));
        assertTrue(
                SessionSetStatement.changesCompilation(
                        Arrays.asList(
                                SessionSetStatement.EXEC_STATS_PIN,
                                SessionSetStatement.LOGIN_KEY)));
        assertTrue(
                SessionSetStatement.changesCompilation(
                        Collections.singleton(SessionSetStatement.UNKNOWN_PIN)));
        assertTrue(
                SessionSetStatement.changesCompilation(
                        Collections.singleton(SessionSetStatement.TIMEZONE_KEY)));
    }

    /**
     * The level set through the isolation_level parameter, by number or by the engine's names, and
     * the INSTANCES half of a CLASS/INSTANCES pair, which the engine takes as the level.
     */
    @Test
    public void isolationLevelOfTheParameterAndOfAClassInstancesPairIsRead() {
        final int rr = java.sql.Connection.TRANSACTION_REPEATABLE_READ;
        final int ser = java.sql.Connection.TRANSACTION_SERIALIZABLE;
        assertEquals(ser, isolation("SET SYSTEM PARAMETERS 'isolation_level=6'"));
        assertEquals(ser, isolation("SET SYSTEM PARAMETERS 'isolation_level=TRAN_SERIALIZABLE'"));
        assertEquals(rr, isolation("SET SYSTEM PARAMETERS 'isolation_level=rep_read'"));
        assertEquals(0, isolation("SET SYSTEM PARAMETERS 'isolation_level=4'"));
        assertEquals(
                0,
                isolation(
                        "SET TRANSACTION ISOLATION LEVEL"
                                + " REPEATABLE READ CLASS, READ COMMITTED INSTANCES"));
        assertEquals(
                rr,
                isolation(
                        "SET TRANSACTION ISOLATION LEVEL"
                                + " REPEATABLE READ CLASS, REPEATABLE READ INSTANCES"));
        assertEquals(
                0,
                isolation(
                        "SET TRANSACTION ISOLATION LEVEL"
                                + " READ COMMITTED INSTANCES, REPEATABLE READ CLASS"));
        assertEquals(
                ser, isolation("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE, LOCK TIMEOUT 5"));
    }

    private static int isolation(final String sql) {
        return SessionSetStatement.isolationAboveReadCommitted(sql);
    }

    @Test
    public void isolationLevelOfASetTransactionIsRead() {
        final int rr = java.sql.Connection.TRANSACTION_REPEATABLE_READ;
        final int ser = java.sql.Connection.TRANSACTION_SERIALIZABLE;
        assertEquals(
                ser,
                SessionSetStatement.isolationAboveReadCommitted(
                        "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE"));
        assertEquals(
                rr,
                SessionSetStatement.isolationAboveReadCommitted(
                        "set transaction isolation level repeatable read"));
        assertEquals(
                rr,
                SessionSetStatement.isolationAboveReadCommitted(
                        "SET TRANSACTION ISOLATION LEVEL /* rr */ 5"));
        assertEquals(
                ser,
                SessionSetStatement.isolationAboveReadCommitted(
                        "SET TRANSACTION ISOLATION LEVEL 6"));
        assertEquals(
                0,
                SessionSetStatement.isolationAboveReadCommitted(
                        "SET TRANSACTION ISOLATION LEVEL READ COMMITTED"));
        assertEquals(
                0,
                SessionSetStatement.isolationAboveReadCommitted(
                        "SET TRANSACTION ISOLATION LEVEL 4"));
    }
}
