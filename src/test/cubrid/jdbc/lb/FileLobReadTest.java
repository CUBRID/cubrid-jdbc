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

package cubrid.jdbc.lb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.lb.config.Endpoint;
import cubrid.jdbc.lb.config.EndpointTopology;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.connection.ConnectionTestAccess;
import cubrid.jdbc.lb.state.SharedSelectorState;
import java.nio.ByteBuffer;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Properties;
import org.junit.Test;

/**
 * A LOB kept in a file, which a result set makes for the load-balanced connection, is read, and
 * binds only to its own kind of server.
 */
public final class FileLobReadTest {

    private static final byte[] CONTENT = {'a', 'b', 'c'};

    private StreamSocket socket;

    private void connect(int protocolVersion) throws Exception {
        socket = new StreamSocket(protocolVersion, 0);
        EndpointTopology topology =
                new EndpointTopology(
                        new Endpoint("rw", 33000),
                        Collections.singletonList(new Endpoint("ro", 33001)),
                        Collections.emptyList());
        LoadBalanceSettings settings = LbTestSettings.forTopology(topology);
        LoadBalanceConnection connection = new LoadBalanceConnection(settings);
        connection.setConnectionManager(
                ConnectionTestAccess.newSessionPhysicalConnManager(
                        "jdbc:cubrid:loadbalance://rw:33000/testdb",
                        new Properties(),
                        settings,
                        (url, info) ->
                                url.contains("rw:33000")
                                        ? new WriteLeg()
                                        : new FakePhysicalConnection()));
        connection.setSharedSelectorState(new SharedSelectorState());
        connection.initSessionBindings(topology);
    }

    @Test
    public void aBlobIsRead() throws Exception {
        connect(UConnection.PROTOCOL_V12);

        Blob blob = socket.readBfile(handle());

        assertArrayEquals(CONTENT, blob.getBytes(1, CONTENT.length));
    }

    @Test
    public void aClobIsRead() throws Exception {
        connect(UConnection.PROTOCOL_V12);

        Clob clob = socket.readCfile(handle());

        assertEquals("abc", clob.getSubString(1, CONTENT.length));
    }

    @Test
    public void aLobOfAnOlderServerBindsOnlyToOne() throws Exception {
        connect(UConnection.PROTOCOL_V12);
        Blob blob = socket.readBfile(handle());
        Clob clob = socket.readCfile(handle());
        PreparedStatement older = insertOn(UConnection.PROTOCOL_V12);
        PreparedStatement newer = insertOn(UConnection.PROTOCOL_V13);

        older.setBlob(1, blob);
        older.setClob(1, clob);
        SQLException forBlob = assertThrows(SQLException.class, () -> newer.setBlob(1, blob));
        SQLException forClob = assertThrows(SQLException.class, () -> newer.setClob(1, clob));

        assertEquals(CUBRIDJDBCErrorCode.invalid_value, forBlob.getErrorCode());
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, forClob.getErrorCode());
    }

    @Test
    public void aLobOfANewerServerBindsOnlyToOne() throws Exception {
        connect(UConnection.PROTOCOL_V13);
        Blob blob = socket.readBfile(handle());
        Clob clob = socket.readCfile(handle());
        PreparedStatement older = insertOn(UConnection.PROTOCOL_V12);
        PreparedStatement newer = insertOn(UConnection.PROTOCOL_V13);

        newer.setBlob(1, blob);
        newer.setClob(1, clob);
        SQLException forBlob = assertThrows(SQLException.class, () -> older.setBlob(1, blob));
        SQLException forClob = assertThrows(SQLException.class, () -> older.setClob(1, clob));

        assertEquals(CUBRIDJDBCErrorCode.invalid_value, forBlob.getErrorCode());
        assertEquals(CUBRIDJDBCErrorCode.invalid_value, forClob.getErrorCode());
    }

    private static PreparedStatement insertOn(int protocolVersion) throws Exception {
        StreamSocket server = new StreamSocket(protocolVersion, 0);
        CUBRIDConnection conn = new CUBRIDConnection(server, "jdbc:cubrid:stream", "dba");
        server.replyNext(preparedInsertWithOneParameter());
        return conn.prepareStatement("INSERT INTO t VALUES (?)");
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

    /**
     * What the CAS sends for the column: the DB type, which only the CAS reads, the size of the
     * content and its file.
     */
    private static byte[] handle() {
        byte[] file = {'f', 0};
        return ByteBuffer.allocate(Integer.BYTES + Long.BYTES + Integer.BYTES + file.length)
                .putInt(0)
                .putLong(CONTENT.length)
                .putInt(file.length)
                .put(file)
                .array();
    }

    private final class WriteLeg extends FakePhysicalConnection {
        @Override
        protected Object dispatch(String name, Object[] args) {
            if ("getUConnection".equals(name)) {
                return socket;
            }
            if ("lobRead".equals(name)) {
                System.arraycopy(CONTENT, 0, args[2], (int) args[3], CONTENT.length);
                return CONTENT.length;
            }
            return null;
        }
    }
}
