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
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

public class IntoVariablesTest {

    /** What {@code execute} runs of {@code sql}: every statement. */
    private static Set<String> assignedBy(final String sql) {
        return IntoVariables.assignedBy(sql, true);
    }

    private static Set<String> droppedBy(final String sql) {
        return IntoVariables.droppedBy(sql, true);
    }

    private static Set<String> assignedIfFailed(final String sql) {
        return IntoVariables.assignedIfFailed(sql, true);
    }

    private static Set<String> names(final String... names) {
        return new HashSet<String>(Arrays.asList(names));
    }

    @Test
    public void intoAndToListsAreAssigned() {
        assertEquals(names("SET1"), assignedBy("select x into set1 from xoo"));
        assertEquals(names("I1"), assignedBy("SELECT i TO i1 FROM n;"));
        assertEquals(names("A", "B"), assignedBy("SELECT x, y INTO :a, :b FROM t WHERE k = 1"));
        assertEquals(names("V"), assignedBy("select 1 into /* c */ v"));
        assertEquals(names("Q"), assignedBy("select 1 into \"q\" from t"));
        assertEquals(names("W"), assignedBy("WITH c AS (SELECT 1 a) SELECT a INTO w FROM c"));
        assertEquals(
                names("V1", "V2"), assignedBy("select 1 into v1; select 2 to v2 from db_root"));
    }

    /** Read both ways, as the classifier reads a backslash: the server's setting decides. */
    @Test
    public void aVariableAfterABackslashEscapedQuoteIsAssigned() {
        assertEquals(names("V"), assignedBy("SELECT 'It\\'s' INTO v FROM db_root"));
    }

    /**
     * A drop lets reads of the name leave RW, so only one both readings of a backslash find counts
     * (r9 C1): a comment hides the quote that closes the other reading's string.
     */
    @Test
    public void aDropOnlyOneReadingOfABackslashFindsDropsNothing() {
        assertEquals(names(), droppedBy("SELECT 'C:\\'; DROP VARIABLE v; -- \\''"));
        assertEquals(names("V"), droppedBy("SELECT 'a\\b'; DROP VARIABLE v"));
    }

    /**
     * r9 M1: {@code executeQuery}, {@code executeUpdate} and a batch entry run the first statement
     * of a string, so what follows it assigns and drops nothing, and its failure assigned nothing.
     */
    @Test
    public void aCallThatRunsTheFirstStatementReadsThatOne() {
        assertEquals(
                names(), IntoVariables.droppedBy("UPDATE t SET a = 1; DROP VARIABLE v", false));
        assertEquals(
                names(),
                IntoVariables.assignedBy(
                        "UPDATE t SET a = 1; SELECT 1 INTO v FROM db_root", false));
        assertEquals(
                names(),
                IntoVariables.assignedIfFailed("SELECT 1 INTO v FROM db_root; SELECT x", false));
        assertEquals(
                names("V"),
                IntoVariables.assignedBy("SELECT 1 INTO v FROM db_root; SELECT 2", false));
        assertEquals(names("V"), droppedBy("UPDATE t SET a = 1; DROP VARIABLE v"));
    }

    @Test
    public void otherStatementsWithAnIntoClauseAssign() {
        assertEquals(
                names("OIDX"), assignedBy("insert into tree2(a, text) values (1, 'A') into oidx;"));
        assertEquals(names("O"), assignedBy("INSERT t VALUES (1) INTO :o"));
        assertEquals(names("R"), assignedBy("REPLACE INTO t VALUES (1) TO r"));
        assertEquals(names("RES"), assignedBy("CALL f(1) INTO :res"));
        assertEquals(names("E"), assignedBy("EVALUATE 1 + 2 INTO e"));
        assertEquals(names("LVL"), assignedBy("GET OPTIMIZATION LEVEL INTO :lvl"));
    }

    @Test
    public void dropVariableNamesWhatItRemoves() {
        assertEquals(names("V1", "V2"), droppedBy("DROP VARIABLE v1, v2;"));
        assertEquals(names("Q"), droppedBy("drop variable \"q\""));
        // @name is a session variable: an INTO/TO variable of the same name stays.
        assertEquals(Collections.emptySet(), droppedBy("DEALLOCATE VARIABLE @v"));
        assertEquals(Collections.emptySet(), droppedBy("DROP VARIABLE @v, @w"));
        assertEquals(Collections.emptySet(), droppedBy("DROP TABLE v"));
        assertEquals(names("A"), droppedBy("SELECT 1 INTO a; DROP VARIABLE a"));
        // An @ of an earlier statement does not reach this one (r6 m5, found in the corpus).
        assertEquals(
                names("A", "B"), droppedBy("SELECT 1 FROM t WHERE @b > 0; DROP VARIABLE a, b"));
    }

    @Test
    public void otherIntoIsNotAnAssignment() {
        assertEquals(Collections.emptySet(), assignedBy("INSERT INTO t VALUES (1)"));
        assertEquals(Collections.emptySet(), assignedBy("INSERT INTO t SELECT a FROM s"));
        assertEquals(
                Collections.emptySet(),
                assignedBy("SELECT * FROM (SELECT 1 a) x WHERE 'into v' = s"));
        assertEquals(Collections.emptySet(), assignedBy(null));
    }

    @Test
    public void bareOrQuotedNameIsAReference() {
        Set<String> vars = names("SET1", "I1");
        assertTrue(IntoVariables.isReferencedIn("select set1 from db_root", vars));
        assertTrue(IntoVariables.isReferencedIn("select t from table(SET1) as tbl(t)", vars));
        assertTrue(IntoVariables.isReferencedIn("select i from n where i1=3", vars));
        assertTrue(IntoVariables.isReferencedIn("select \"i1\" from n", vars));
    }

    @Test
    public void columnLiteralOrCommentIsNotAReference() {
        Set<String> vars = names("SET1");
        assertFalse(IntoVariables.isReferencedIn("select t.set1 from t", vars));
        assertFalse(IntoVariables.isReferencedIn("select 'set1' from t", vars));
        assertFalse(IntoVariables.isReferencedIn("select a /* set1 */ from t", vars));
        assertFalse(IntoVariables.isReferencedIn("select set10 from t", vars));
        assertFalse(
                IntoVariables.isReferencedIn("select 1 from t", Collections.<String>emptySet()));
    }

    /**
     * r9 m2: a reference keeps the read on RW, so one either reading of a backslash finds counts,
     * as {@code assignedBy} reads it: no_backslash_escapes is the server's.
     */
    @Test
    public void aReferenceEitherReadingOfABackslashFindsCounts() {
        Set<String> vars = names("V");
        assertTrue(IntoVariables.isReferencedIn("SELECT 'It\\'s', v FROM db_root", vars));
        assertTrue(
                IntoVariables.isReferencedIn(
                        "SELECT a FROM t WHERE name = 'z\\'' OR v = 1 -- '", vars));
        assertTrue(IntoVariables.isReferencedIn("SELECT 'C:\\', v FROM db_root", vars));
        assertFalse(IntoVariables.isReferencedIn("SELECT 'v\\b' FROM t", vars));
    }

    /** r5 m18: a routine's body is compiled, not run, so its INTO creates no variable. */
    @Test
    public void aRoutineDefinitionAssignsNothing() {
        assertTrue(
                assignedBy(
                                "CREATE OR REPLACE FUNCTION f(p INT) RETURN INT AS a INT; b INT;"
                                        + " BEGIN SELECT 1 INTO a FROM db_root; SELECT 2 INTO b"
                                        + " FROM db_root; RETURN a + b; END;")
                        .isEmpty());
        assertTrue(
                assignedBy(
                                "create procedure p() as x int; begin select 1 into x from"
                                        + " db_root; end;")
                        .isEmpty());
        assertTrue(
                assignedBy(
                                "SELECT 1 FROM db_root; CREATE OR REPLACE PROCEDURE q() AS n INT;"
                                        + " BEGIN SELECT 1 INTO n FROM db_root; SELECT 2 INTO n"
                                        + " FROM db_root; END")
                        .isEmpty());
    }

    /**
     * r6 m5: the server ends a routine's body where its BEGIN and END balance, and runs what
     * follows as statements of their own (measured on 11.4: each variable below then reads back).
     */
    @Test
    public void aStatementAfterARoutineAssignsAndDrops() {
        assertEquals(
                names("V"),
                assignedBy(
                        "CREATE PROCEDURE p() AS BEGIN NULL; END; SELECT 1 INTO v FROM db_root"));
        assertEquals(
                names("W"),
                assignedBy(
                        "CREATE FUNCTION f() RETURN INT AS LANGUAGE JAVA NAME 'A.f() return int';"
                                + " SELECT 2 INTO w FROM db_root"));
        assertEquals(
                names("Y"),
                assignedBy(
                        "CREATE OR REPLACE PROCEDURE p() AS x INT := CASE WHEN 1 = 1 THEN 1"
                                + " ELSE 2 END; BEGIN IF x = 1 THEN SELECT 1 INTO x FROM db_root;"
                                + " END IF; LOOP EXIT; END LOOP; END; SELECT 3 INTO y FROM"
                                + " db_root"));
        assertEquals(
                names("Y"),
                assignedBy(
                        "CREATE PROCEDURE p() IS PROCEDURE q() AS x INT; BEGIN SELECT 1 INTO x"
                                + " FROM db_root; END; BEGIN q(); END p; SELECT 4 INTO y FROM"
                                + " db_root"));
        assertEquals(
                names("X"), droppedBy("CREATE PROCEDURE p() AS BEGIN NULL; END; DROP VARIABLE x"));
        assertEquals(
                names("V"),
                assignedIfFailed(
                        "CREATE PROCEDURE p() AS BEGIN NULL; END; SELECT 6 INTO v FROM db_root;"
                                + " SELECT * FROM no_such"));
        assertTrue(
                assignedIfFailed(
                                "CREATE PROCEDURE p() AS x INT; BEGIN SELECT 1 INTO x FROM"
                                        + " db_root; END")
                        .isEmpty());
    }

    /** r5 m19: CUBRID keeps what ran before a failing statement of the same string. */
    @Test
    public void aFailedStringMayHaveAssignedWhatItsStatementsAssign() {
        assertEquals(
                Collections.singleton("V"),
                assignedIfFailed("SELECT 42 INTO v FROM db_root; INSERT INTO t VALUES (1)"));
        assertTrue(assignedIfFailed("SELECT 42 INTO v FROM db_root").isEmpty());
        assertTrue(assignedIfFailed("SELECT 42 INTO v FROM db_root;").isEmpty());
    }
}
