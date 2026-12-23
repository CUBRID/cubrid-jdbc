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

package cubrid.jdbc.jci;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;

import cubrid.jdbc.driver.CUBRIDConnection;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import org.junit.Test;

public final class NullValueSizeTest {

    private static final int REQUEST_LENGTH = 4;
    private static final int CAS_INFO = 4;
    private static final int FUNCTION_CODE = 1;
    private static final int ARGUMENTS = REQUEST_LENGTH + CAS_INFO + FUNCTION_CODE;

    @Test
    public void aBoundNullIsMinusOneAndAnEmptyArrayIsZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedInsertWithTwoParameters());
        PreparedStatement stmt = conn.prepareStatement("INSERT INTO t VALUES (?, ?)");

        stmt.setNull(1, Types.VARBINARY);
        stmt.setBytes(2, new byte[0]);
        socket.refuseNextRequest(-1, "any refusal");
        assertThrows(SQLException.class, stmt::executeUpdate);

        byte[] values =
                ByteBuffer.allocate(18)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(-1)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(
                values, Arrays.copyOfRange(sent, sent.length - values.length, sent.length));
    }

    @Test
    public void anOlderBrokerGetsABoundNullAsZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V12, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedInsertWithTwoParameters());
        PreparedStatement stmt = conn.prepareStatement("INSERT INTO t VALUES (?, ?)");

        stmt.setNull(1, Types.VARBINARY);
        stmt.setBytes(2, new byte[0]);
        socket.refuseNextRequest(-1, "any refusal");
        assertThrows(SQLException.class, stmt::executeUpdate);

        byte[] values =
                ByteBuffer.allocate(18)
                        .putInt(1)
                        .put(UUType.U_TYPE_NULL)
                        .putInt(0)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(
                values, Arrays.copyOfRange(sent, sent.length - values.length, sent.length));
    }

    @Test
    public void aNullElementOfACollectionIsMinusOne() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDArray elements = new CUBRIDArray(new byte[][] {{7}, null, {}});

        socket.outBuffer.newRequest(UFunctionCode.EXECUTE);
        socket.outBuffer.writeParameter(UUType.U_TYPE_SEQUENCE, elements, false);
        socket.outBuffer.sendData();

        byte[] collection =
                ByteBuffer.allocate(18)
                        .putInt(14)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(1)
                        .put((byte) 7)
                        .putInt(-1)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(collection, Arrays.copyOfRange(sent, ARGUMENTS, sent.length));
    }

    @Test
    public void anOlderBrokerGetsANullElementAsZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V12, 0);
        CUBRIDArray elements = new CUBRIDArray(new byte[][] {{7}, null, {}});

        socket.outBuffer.newRequest(UFunctionCode.EXECUTE);
        socket.outBuffer.writeParameter(UUType.U_TYPE_SEQUENCE, elements, false);
        socket.outBuffer.sendData();

        byte[] collection =
                ByteBuffer.allocate(18)
                        .putInt(14)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(1)
                        .put((byte) 7)
                        .putInt(0)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(collection, Arrays.copyOfRange(sent, ARGUMENTS, sent.length));
    }

    @Test
    public void updateRowSendsANullAsMinusOneWithTheColumnType() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        UColumnInfo[] columns = {
            new UColumnInfo(UUType.U_TYPE_VARBIT, (short) 0, 8, "a", (byte) 0, null),
            new UColumnInfo(UUType.U_TYPE_VARBIT, (short) 0, 8, "b", (byte) 0, null)
        };
        UUpdateParameter row =
                new UUpdateParameter(columns, new int[] {0, 1}, new Object[] {null, new byte[0]});

        socket.outBuffer.newRequest(UFunctionCode.CURSOR_UPDATE);
        row.writeParameter(socket.outBuffer);
        socket.outBuffer.sendData();

        byte[] values =
                ByteBuffer.allocate(34)
                        .putInt(4)
                        .putInt(1)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(-1)
                        .putInt(4)
                        .putInt(2)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(values, Arrays.copyOfRange(sent, ARGUMENTS, sent.length));
    }

    @Test
    public void anOlderBrokerGetsANullOfUpdateRowAsZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V12, 0);
        UColumnInfo[] columns = {
            new UColumnInfo(UUType.U_TYPE_VARBIT, (short) 0, 8, "a", (byte) 0, null)
        };
        UUpdateParameter row = new UUpdateParameter(columns, new int[] {0}, new Object[] {null});

        socket.outBuffer.newRequest(UFunctionCode.CURSOR_UPDATE);
        row.writeParameter(socket.outBuffer);
        socket.outBuffer.sendData();

        byte[] values =
                ByteBuffer.allocate(17)
                        .putInt(4)
                        .putInt(1)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(values, Arrays.copyOfRange(sent, ARGUMENTS, sent.length));
    }

    @Test
    public void aNullAttributeValueIsMinusOneAndAMissingAttributeNameIsZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        UPutByOIDParameter attributes =
                new UPutByOIDParameter(new String[] {"b", null}, new Object[] {null, new byte[0]});

        socket.outBuffer.newRequest(UFunctionCode.PUT_BY_OID);
        attributes.writeParameter(socket.outBuffer);
        socket.outBuffer.sendData();

        byte[] values =
                ByteBuffer.allocate(28)
                        .putInt(2)
                        .put(new byte[] {'b', 0})
                        .putInt(1)
                        .put(UUType.U_TYPE_NULL)
                        .putInt(-1)
                        .putInt(0)
                        .putInt(1)
                        .put(UUType.U_TYPE_VARBIT)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(values, Arrays.copyOfRange(sent, ARGUMENTS, sent.length));
    }

    @Test
    public void anOlderBrokerGetsANullAttributeValueAsZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V12, 0);
        UPutByOIDParameter attributes =
                new UPutByOIDParameter(new String[] {"b"}, new Object[] {null});

        socket.outBuffer.newRequest(UFunctionCode.PUT_BY_OID);
        attributes.writeParameter(socket.outBuffer);
        socket.outBuffer.sendData();

        byte[] values =
                ByteBuffer.allocate(15)
                        .putInt(2)
                        .put(new byte[] {'b', 0})
                        .putInt(1)
                        .put(UUType.U_TYPE_NULL)
                        .putInt(0)
                        .array();
        byte[] sent = socket.sent();
        assertArrayEquals(values, Arrays.copyOfRange(sent, ARGUMENTS, sent.length));
    }

    @Test
    public void theParameterModesLeftOutOfAnExecuteAreZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedInsertWithTwoParameters());
        PreparedStatement stmt = conn.prepareStatement("INSERT INTO t VALUES (?, ?)");
        int execute = socket.sent().length;

        stmt.setNull(1, Types.VARBINARY);
        stmt.setNull(2, Types.VARBINARY);
        socket.refuseNextRequest(-1, "any refusal");
        assertThrows(SQLException.class, stmt::executeUpdate);

        int handle = 4 + 4;
        int flag = 4 + 1;
        int fieldLimit = 4 + 4;
        int rowLimit = 4 + 4;
        int modes = execute + ARGUMENTS + handle + flag + fieldLimit + rowLimit;
        assertArrayEquals(new byte[4], Arrays.copyOfRange(socket.sent(), modes, modes + 4));
    }

    @Test
    public void theSchemaConditionsLeftOutAreZero() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        socket.refuseNextRequest(-1, "any refusal");

        socket.getSchemaInfo(USchType.SCH_CLASS, null, null, (byte) 0, 0);

        int type = 4 + 4;
        int conditions = ARGUMENTS + type;
        assertArrayEquals(
                new byte[8], Arrays.copyOfRange(socket.sent(), conditions, conditions + 8));
    }

    private static byte[] preparedInsertWithTwoParameters() {
        int noResultCache = -1;
        byte notUpdatable = 0;
        int noColumns = 0;
        return ByteBuffer.allocate(14)
                .putInt(noResultCache)
                .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                .putInt(2)
                .put(notUpdatable)
                .putInt(noColumns)
                .array();
    }
}
