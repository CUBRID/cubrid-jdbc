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

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * getUDTs and getClientInfoProperties return an empty result set with the columns JDBC defines, and
 * a metadata result set supports getHoldability and findColumn like any other result set.
 */
public final class MetaDataDefaultsTest {

    @Test
    public void getUDTsReturnsNoRowsWithTheJdbcColumns() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        ResultSet rs = conn.getMetaData().getUDTs(null, null, "%", null);

        ResultSetMetaData columns = rs.getMetaData();
        assertEquals(7, columns.getColumnCount());
        assertEquals("TYPE_CAT", columns.getColumnName(1));
        assertEquals("TYPE_SCHEM", columns.getColumnName(2));
        assertEquals("TYPE_NAME", columns.getColumnName(3));
        assertEquals("CLASS_NAME", columns.getColumnName(4));
        assertEquals("DATA_TYPE", columns.getColumnName(5));
        assertEquals("REMARKS", columns.getColumnName(6));
        assertEquals("BASE_TYPE", columns.getColumnName(7));
        assertEquals(Types.INTEGER, columns.getColumnType(5));
        assertEquals(Types.SMALLINT, columns.getColumnType(7));
        assertFalse(rs.next());
    }

    @Test
    public void getClientInfoPropertiesReturnsNoRowsWithTheJdbcColumns() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        ResultSet rs = conn.getMetaData().getClientInfoProperties();

        ResultSetMetaData columns = rs.getMetaData();
        assertEquals(4, columns.getColumnCount());
        assertEquals("NAME", columns.getColumnName(1));
        assertEquals("MAX_LEN", columns.getColumnName(2));
        assertEquals("DEFAULT_VALUE", columns.getColumnName(3));
        assertEquals("DESCRIPTION", columns.getColumnName(4));
        assertEquals(Types.INTEGER, columns.getColumnType(2));
        assertFalse(rs.next());
    }

    @Test
    public void metaDataResultSetHoldsCursorsOverCommit() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        ResultSet rs = conn.getMetaData().getCatalogs();

        assertEquals(ResultSet.HOLD_CURSORS_OVER_COMMIT, rs.getHoldability());
    }

    @Test
    public void holdabilityOfAClosedMetaDataResultSetIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        ResultSet rs = conn.getMetaData().getCatalogs();
        rs.close();

        SQLException e = assertThrows(SQLException.class, () -> rs.getHoldability());
        assertEquals(CUBRIDJDBCErrorCode.result_set_closed, e.getErrorCode());
    }

    @Test
    public void findColumnWithANullNameIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        ResultSet rs = conn.getMetaData().getCatalogs();

        SQLException e = assertThrows(SQLException.class, () -> rs.findColumn(null));
        assertEquals(CUBRIDJDBCErrorCode.invalid_column_name, e.getErrorCode());
    }

    @Test
    public void metaDataOfAClosedConnectionIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        DatabaseMetaData meta = conn.getMetaData();
        conn.close();

        SQLException e =
                assertThrows(SQLException.class, () -> meta.getUDTs(null, null, "%", null));
        assertEquals(CUBRIDJDBCErrorCode.dbmetadata_closed, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> meta.getClientInfoProperties());
        assertEquals(CUBRIDJDBCErrorCode.dbmetadata_closed, e.getErrorCode());
    }

    @Test
    public void sqlKeywordsListStatistics() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        List<String> keywords = Arrays.asList(conn.getMetaData().getSQLKeywords().split(", "));
        assertTrue(keywords.contains("STATISTICS"));
        assertFalse(keywords.contains("TATISTICS"));
    }
}
