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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import java.sql.ClientInfoStatus;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import org.junit.Test;

/** The driver does not store client info: getters return nothing and setters add a warning. */
public final class ConnectionClientInfoTest {

    @Test
    public void getClientInfoReturnsNoProperties() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        assertTrue(conn.getClientInfo().isEmpty());
        assertNull(conn.getClientInfo("ApplicationName"));
    }

    @Test
    public void setClientInfoStoresNothingAndLeavesAWarning() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        conn.setClientInfo("ApplicationName", "app");

        SQLWarning warning = conn.getWarnings();
        assertEquals(
                "Cannot set the client info property ApplicationName; it is not supported",
                warning.getMessage());
        assertNull(warning.getNextWarning());
        assertNull(conn.getClientInfo("ApplicationName"));
    }

    @Test
    public void setClientInfoWithANullNameLeavesAWarning() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        conn.setClientInfo(null, "app");

        assertEquals(
                "Cannot set the client info property null; it is not supported",
                conn.getWarnings().getMessage());
    }

    @Test
    public void setClientInfoPropertiesLeavesAWarningPerName() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Properties properties = new Properties();
        properties.setProperty("ApplicationName", "app");
        properties.setProperty("ClientUser", "user");

        conn.setClientInfo(properties);

        List<String> messages = new ArrayList<>();
        for (SQLWarning w = conn.getWarnings(); w != null; w = w.getNextWarning()) {
            messages.add(w.getMessage());
        }
        Collections.sort(messages);
        assertEquals(
                Arrays.asList(
                        "Cannot set the client info property ApplicationName; it is not supported",
                        "Cannot set the client info property ClientUser; it is not supported"),
                messages);
    }

    @Test
    public void setClientInfoWithNullPropertiesIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        SQLClientInfoException e =
                assertThrows(
                        SQLClientInfoException.class, () -> conn.setClientInfo((Properties) null));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        assertTrue(e.getFailedProperties().isEmpty());
        assertNull(conn.getWarnings());
    }

    @Test
    public void getClientInfoOnAClosedConnectionIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        conn.close();

        SQLException e = assertThrows(SQLException.class, () -> conn.getClientInfo());
        assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        e = assertThrows(SQLException.class, () -> conn.getClientInfo("ApplicationName"));
        assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
    }

    @Test
    public void setClientInfoOnAClosedConnectionNamesTheProperty() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        conn.close();

        SQLClientInfoException e =
                assertThrows(
                        SQLClientInfoException.class,
                        () -> conn.setClientInfo("ApplicationName", "app"));
        assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        assertEquals(Collections.singleton("ApplicationName"), e.getFailedProperties().keySet());
        assertEquals(
                ClientInfoStatus.REASON_UNKNOWN, e.getFailedProperties().get("ApplicationName"));
    }

    @Test
    public void setClientInfoPropertiesOnAClosedConnectionNamesEveryProperty() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Properties properties = new Properties();
        properties.setProperty("ApplicationName", "app");
        properties.setProperty("ClientUser", "user");
        conn.close();

        SQLClientInfoException e =
                assertThrows(SQLClientInfoException.class, () -> conn.setClientInfo(properties));
        assertEquals(CUBRIDJDBCErrorCode.connection_closed, e.getErrorCode());
        assertEquals(properties.stringPropertyNames(), e.getFailedProperties().keySet());
    }

    @Test
    public void isValidWithANegativeTimeoutIsRefused() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        SQLException e = assertThrows(SQLException.class, () -> conn.isValid(-1));
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
    }
}
