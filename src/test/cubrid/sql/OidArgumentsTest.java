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

package cubrid.sql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashMap;
import org.junit.Test;

/** An argument a CUBRIDOID cannot take is refused with an SQLException. */
public final class OidArgumentsTest {

    @Test
    public void setValuesWithoutOneValuePerColumnIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDOID oid = CUBRIDOIDImpl.getNewInstance(conn, "@1|2|3");

        SQLException e =
                assertThrows(SQLException.class, () -> oid.setValues(null, new Object[] {1}));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> oid.setValues(new String[] {"a"}, null));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        e =
                assertThrows(
                        SQLException.class,
                        () -> oid.setValues(new String[] {"a"}, new Object[] {1, 2}));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
    }

    @Test
    public void nullColumnNameIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDOID oid = CUBRIDOIDImpl.getNewInstance(conn, "@1|2|3");

        SQLException e = assertThrows(SQLException.class, () -> oid.addToSet(null, 1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_column_name, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> oid.removeFromSet(null, 1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_column_name, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> oid.addToSequence(null, 1, 1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_column_name, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> oid.putIntoSequence(null, 1, 1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_column_name, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> oid.removeFromSequence(null, 1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_column_name, e.getErrorCode());
    }

    @Test
    public void valueThatCannotBeStoredIsRefusedWithItsClassName() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDOID oid = CUBRIDOIDImpl.getNewInstance(conn, "@1|2|3");

        SQLException e =
                assertThrows(
                        SQLFeatureNotSupportedException.class,
                        () ->
                                oid.setValues(
                                        new String[] {"a", "b"}, new Object[] {1, new Object()}));
        assertEquals(CUBRIDJDBCErrorCode.not_supported, e.getErrorCode());
        assertEquals("Not supported method - cannot store java.lang.Object", e.getMessage());
        e =
                assertThrows(
                        SQLFeatureNotSupportedException.class,
                        () -> oid.addToSet("a", new Object()));
        assertEquals(CUBRIDJDBCErrorCode.not_supported, e.getErrorCode());
        assertEquals("Not supported method - cannot store java.lang.Object", e.getMessage());
    }

    @Test
    public void arrayThatCannotBeStoredIsRefusedWithItsClassName() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDOID oid = CUBRIDOIDImpl.getNewInstance(conn, "@1|2|3");
        Object[] mixed = {1, "a"};
        Object[] maps = {new HashMap<String, String>()};

        SQLException e =
                assertThrows(
                        SQLFeatureNotSupportedException.class,
                        () -> oid.setValues(new String[] {"q"}, new Object[] {mixed}));
        assertEquals(CUBRIDJDBCErrorCode.not_supported, e.getErrorCode());
        assertEquals("Not supported method - cannot store [Ljava.lang.Object;", e.getMessage());
        e =
                assertThrows(
                        SQLFeatureNotSupportedException.class,
                        () -> oid.setValues(new String[] {"q"}, new Object[] {maps}));
        assertEquals(CUBRIDJDBCErrorCode.not_supported, e.getErrorCode());
        assertEquals("Not supported method - cannot store [Ljava.lang.Object;", e.getMessage());
        e =
                assertThrows(
                        SQLFeatureNotSupportedException.class,
                        () -> oid.addToSequence("q", 1, mixed));
        assertEquals(CUBRIDJDBCErrorCode.not_supported, e.getErrorCode());
        assertEquals("Not supported method - cannot store [Ljava.lang.Object;", e.getMessage());
    }

    @Test
    public void arrayOfOneTypeOrEmptyArrayIsSent() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDOID oid = CUBRIDOIDImpl.getNewInstance(conn, "@1|2|3");

        socket.replyNext(new byte[0]);
        oid.setValues(new String[] {"q"}, new Object[] {new Integer[] {1, 2}});
        socket.replyNext(new byte[0]);
        oid.setValues(new String[] {"q"}, new Object[] {new Object[0]});
    }

    @Test
    public void malformedOidStringIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        String[] malformed = {null, "", "1|2|3", "@1|2", "@|2|3", "@x|2|3", "@1|99999|3"};

        for (String oid : malformed) {
            SQLException e =
                    assertThrows(
                            oid, SQLException.class, () -> CUBRIDOIDImpl.getNewInstance(conn, oid));
            assertEquals(oid, CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        }
        SQLException e =
                assertThrows(
                        SQLException.class, () -> CUBRIDOIDImpl.getNewInstance(null, "@1|2|3"));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
    }
}
