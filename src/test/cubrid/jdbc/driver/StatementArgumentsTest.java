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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import org.junit.Test;

/** An argument a statement cannot take is refused with an SQLException and changes nothing. */
public final class StatementArgumentsTest {

    @Test
    public void negativeValuesAreRefusedAndTheValueIsKept() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement stmt = conn.createStatement();
        stmt.setMaxRows(5);
        stmt.setMaxFieldSize(6);
        stmt.setFetchSize(7);
        stmt.setQueryTimeout(8);

        SQLException e = assertThrows(SQLException.class, () -> stmt.setMaxRows(-1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> stmt.setMaxFieldSize(-1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> stmt.setFetchSize(-1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> stmt.setQueryTimeout(-1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        e =
                assertThrows(
                        SQLException.class,
                        () -> stmt.setQueryTimeout(UConnection.MAX_QUERY_TIMEOUT + 1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());

        assertEquals(5, stmt.getMaxRows());
        assertEquals(6, stmt.getMaxFieldSize());
        assertEquals(7, stmt.getFetchSize());
        assertEquals(8, stmt.getQueryTimeout());
    }

    @Test
    public void zeroAndTheLargestQueryTimeoutAreAccepted() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement stmt = conn.createStatement();

        stmt.setMaxRows(0);
        stmt.setMaxFieldSize(0);
        stmt.setFetchSize(0);
        stmt.setQueryTimeout(0);
        assertEquals(0, stmt.getMaxRows());
        assertEquals(0, stmt.getMaxFieldSize());
        assertEquals(0, stmt.getFetchSize());
        assertEquals(0, stmt.getQueryTimeout());

        stmt.setQueryTimeout(UConnection.MAX_QUERY_TIMEOUT);
        assertEquals(UConnection.MAX_QUERY_TIMEOUT, stmt.getQueryTimeout());
    }

    @Test
    public void unknownFetchDirectionOnAScrollableStatementIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement stmt =
                conn.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
        stmt.setFetchDirection(ResultSet.FETCH_REVERSE);

        SQLException e = assertThrows(SQLException.class, () -> stmt.setFetchDirection(12345));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        assertEquals(ResultSet.FETCH_REVERSE, stmt.getFetchDirection());
    }

    @Test
    public void unknownFetchDirectionOnAForwardOnlyStatementIsNotScrollable() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement stmt = conn.createStatement();

        SQLException e = assertThrows(SQLException.class, () -> stmt.setFetchDirection(12345));
        assertEquals(CUBRIDJDBCErrorCode.non_scrollable_statement, e.getErrorCode());
    }

    @Test
    public void statementIsNotPoolableUntilAsked() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement stmt = conn.createStatement();

        assertFalse(stmt.isPoolable());
        stmt.setPoolable(true);
        assertTrue(stmt.isPoolable());
        stmt.setPoolable(false);
        assertFalse(stmt.isPoolable());
    }

    @Test
    public void poolableOnAClosedStatementIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement stmt = conn.createStatement();
        stmt.close();

        SQLException e = assertThrows(SQLException.class, () -> stmt.isPoolable());
        assertEquals(CUBRIDJDBCErrorCode.statement_closed, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> stmt.setPoolable(true));
        assertEquals(CUBRIDJDBCErrorCode.statement_closed, e.getErrorCode());
    }

    @Test
    public void negativeStreamLengthIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDPreparedStatement stmt = new CUBRIDPreparedStatement(conn);

        SQLException e =
                assertThrows(
                        SQLException.class,
                        () -> stmt.setAsciiStream(1, new ByteArrayInputStream(new byte[0]), -1));
        assertEquals(CUBRIDJDBCErrorCode.negative_value_for_length, e.getErrorCode());
        e =
                assertThrows(
                        SQLException.class,
                        () -> stmt.setBinaryStream(1, new ByteArrayInputStream(new byte[0]), -1));
        assertEquals(CUBRIDJDBCErrorCode.negative_value_for_length, e.getErrorCode());
        e =
                assertThrows(
                        SQLException.class,
                        () -> stmt.setCharacterStream(1, new StringReader(""), -1));
        assertEquals(CUBRIDJDBCErrorCode.negative_value_for_length, e.getErrorCode());
    }

    @Test
    public void collectionThatCannotBeStoredIsRefusedWithItsClassName() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedInsertWithOneParameter());
        CUBRIDPreparedStatement stmt =
                (CUBRIDPreparedStatement) conn.prepareStatement("INSERT INTO t VALUES (?)");

        SQLException e =
                assertThrows(
                        SQLFeatureNotSupportedException.class,
                        () -> stmt.setCollection(1, new Object[] {"a"}));
        assertEquals(CUBRIDJDBCErrorCode.not_supported, e.getErrorCode());
        assertEquals("Not supported method - cannot store [Ljava.lang.Object;", e.getMessage());

        stmt.setCollection(1, new String[] {"a"});
        stmt.setCollection(1, null);
    }

    /** The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
    private static byte[] preparedInsertWithOneParameter() {
        return ByteBuffer.allocate(14)
                .putInt(-1)
                .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                .putInt(1)
                .put((byte) 0)
                .putInt(0)
                .array();
    }
}
