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

import org.junit.Test;

/**
 * Unit tests for the shared comment/quote scanner used by both {@link KeywordSqlClassifier} and
 * {@link HintParser}. Each {@code skip} case starts at position 0 and asserts the index the lexer
 * advances to (one past the region), so the two consumers can rely on identical lexing.
 */
public class SqlLexerTest {

    @Test
    public void assertPlainTokenNotSkipped() {
        assertEquals(0, SqlLexer.skipCommentOrQuoted("SELECT", 0));
    }

    @Test
    public void assertWhitespaceNotSkippedBySkip() {
        // skipCommentOrQuoted() handles comments/quotes only; whitespace is left to the caller.
        assertEquals(0, SqlLexer.skipCommentOrQuoted("  x", 0));
    }

    @Test
    public void assertLineCommentDashSkippedToEol() {
        // stops at the newline (index 4); the newline itself is left for the caller.
        assertEquals(4, SqlLexer.skipCommentOrQuoted("-- c\nAFTER", 0));
    }

    @Test
    public void assertLineCommentSlashSlashSkippedToEol() {
        assertEquals(4, SqlLexer.skipCommentOrQuoted("// c\nAFTER", 0));
    }

    @Test
    public void assertLineCommentStopsAtCarriageReturn() {
        assertEquals(4, SqlLexer.skipCommentOrQuoted("-- x\rY", 0));
    }

    @Test
    public void assertBlockCommentSkipped() {
        // "/* c */" spans indices 0..6, so the region ends at 7 (' ' before x).
        assertEquals(7, SqlLexer.skipCommentOrQuoted("/* c */ x", 0));
    }

    @Test
    public void assertUnterminatedBlockCommentSkipsToEnd() {
        String s = "/* never closed";
        assertEquals(s.length(), SqlLexer.skipCommentOrQuoted(s, 0));
    }

    @Test
    public void assertSlashStarNotConfusedWithSlashSlash() {
        // '/' followed by '*' is a block comment, not a // line comment.
        assertEquals(5, SqlLexer.skipCommentOrQuoted("/*a*/z", 0));
    }

    @Test
    public void assertSingleQuotedStringSkipped() {
        assertEquals(5, SqlLexer.skipCommentOrQuoted("'abc'X", 0));
    }

    @Test
    public void assertSingleQuoteDoublingEscape() {
        // 'a''b' is one literal containing a'b.
        assertEquals(6, SqlLexer.skipCommentOrQuoted("'a''b'X", 0));
    }

    @Test
    public void assertDoubleQuotedIdentifierSkipped() {
        assertEquals(9, SqlLexer.skipCommentOrQuoted("\"NEXTVAL\"X", 0));
    }

    @Test
    public void assertDoubleQuoteDoublingEscape() {
        assertEquals(6, SqlLexer.skipCommentOrQuoted("\"a\"\"b\"X", 0));
    }

    @Test
    public void assertBracketQuotedIdentifierSkipped() {
        assertEquals(9, SqlLexer.skipCommentOrQuoted("[NEXTVAL]X", 0));
    }

    @Test
    public void assertBacktickQuotedIdentifierSkipped() {
        assertEquals(9, SqlLexer.skipCommentOrQuoted("`NEXTVAL`X", 0));
    }

    @Test
    public void assertUnterminatedQuoteSkipsToEnd() {
        String s = "'unclosed";
        assertEquals(s.length(), SqlLexer.skipCommentOrQuoted(s, 0));
    }

    @Test
    public void assertLeadingWhitespaceAndCommentsSkipped() {
        String s = "  /* a */\n-- b\n // c\n SELECT 1";
        int pos = SqlLexer.skipWhitespaceAndComments(s, 0);
        assertEquals(s.indexOf("SELECT"), pos);
    }

    @Test
    public void assertLeadingSkipStopsAtQuote() {
        // A leading string is where a token begins; it must not be skipped.
        String s = "  'x'";
        assertEquals(2, SqlLexer.skipWhitespaceAndComments(s, 0));
    }

    @Test
    public void assertLeadingUnterminatedCommentSkipsToEnd() {
        String s = "/* never closed SELECT";
        assertEquals(s.length(), SqlLexer.skipWhitespaceAndComments(s, 0));
    }

    /** Backslash escapes are rewritten inside strings; a quoted identifier is left as it is. */
    @Test
    public void backslashEscapesAreReadInsideStringsOnly() {
        assertEquals("SELECT '__' FROM t", SqlLexer.withBackslashEscapes("SELECT '\\'' FROM t"));
        assertEquals(
                "SELECT 1 AS \"a\\\" FROM t",
                SqlLexer.withBackslashEscapes("SELECT 1 AS \"a\\\" FROM t"));
        assertNull(SqlLexer.withBackslashEscapes("SELECT 1 FROM t WHERE a LIKE ? ESCAPE '\\'"));
    }

    private static String firstStatement(final String sql) {
        return sql.substring(0, SqlLexer.statementEnd(sql, 0));
    }

    @Test
    public void aStatementEndsAtItsTopLevelSemicolon() {
        assertEquals("SELECT 1", firstStatement("SELECT 1; SELECT 2"));
        assertEquals("SELECT ';' -- ;\n FROM t", firstStatement("SELECT ';' -- ;\n FROM t; X"));
        assertEquals("SELECT 1", firstStatement("SELECT 1"));
        assertEquals(18, SqlLexer.statementEnd("SELECT 1; SELECT 2;", 9));
    }

    /** r6 m5: the server's lexer reads a routine's body to the END of its outermost block. */
    @Test
    public void aRoutineIsOneStatementWhateverItsBodyHolds() {
        final String[] routines = {
            "CREATE PROCEDURE p() AS BEGIN NULL; END",
            "create or replace procedure p() is begin null; end p",
            "CREATE PROCEDURE p() AS LANGUAGE PLCSQL BEGIN NULL; END",
            "CREATE OR REPLACE FUNCTION f(a INT) RETURN INT IS x INT := CASE WHEN a > 0 THEN 1"
                    + " ELSE 2 END; BEGIN IF a = 1 THEN LOOP EXIT; END LOOP; END IF; CASE a WHEN 1"
                    + " THEN NULL; END CASE; RETURN x; END f",
            "CREATE PROCEDURE p() AS PROCEDURE q() AS BEGIN NULL; END; FUNCTION g RETURN INT AS"
                    + " BEGIN RETURN 1; END; BEGIN q(); END",
            "CREATE PROCEDURE p() AS begin_x INT; endx INT; BEGIN SELECT 'END;' INTO endx FROM"
                    + " db_root; /* END; */ -- END;\n NULL; END",
            "CREATE FUNCTION f() RETURN INT AS LANGUAGE JAVA NAME 'A.f(); return int'",
        };
        for (String routine : routines) {
            assertEquals(routine, firstStatement(routine + "; SELECT 1 INTO v FROM db_root"));
        }
        final String open = "CREATE PROCEDURE p() AS BEGIN NULL; SELECT 1 FROM db_root";
        assertEquals(open, firstStatement(open));
    }

    @Test
    public void onlyCreateProcedureOrFunctionCreatesARoutine() {
        assertTrue(SqlLexer.createsARoutine("/* c */ create or replace function f", 0));
        assertTrue(SqlLexer.createsARoutine("SELECT 1; CREATE PROCEDURE p", 9));
        assertFalse(SqlLexer.createsARoutine("CREATE TABLE procedure_t (a INT)", 0));
        assertFalse(SqlLexer.createsARoutine("CREATE OR PROCEDURE p", 0));
        assertFalse(SqlLexer.createsARoutine("CREATE TRIGGER t", 0));
    }
}
