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

/**
 * Title: CUBRID Java Client Interface
 *
 * <p>Description: CUBRID Java Client Interface
 *
 * <p>
 *
 * @version 2.0
 */
package cubrid.jdbc.jci;

import cubrid.jdbc.driver.CUBRIDBfile;
import cubrid.jdbc.driver.CUBRIDBinaryString;
import cubrid.jdbc.driver.CUBRIDBlob;
import cubrid.jdbc.driver.CUBRIDCfile;
import cubrid.jdbc.driver.CUBRIDClob;
import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDXid;
import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDOIDImpl;
import java.io.IOException;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;

class UInputBuffer {
    private UTimedDataInputStream input;
    private int position;
    private int capacity;
    private byte casinfo[];
    private byte buffer[];
    private int resCode;
    private static final int CAS_INFO_SIZE = 4;
    private UConnection uconn;
    /* per result column: reading one column's values does not bring another's */
    private final Map<Integer, UInternalLobBatch> lobBatches =
            new HashMap<Integer, UInternalLobBatch>();

    UInputBuffer(UTimedDataInputStream relatedI, UConnection con)
            throws IOException, UJciException {
        input = relatedI;
        position = 0;
        uconn = con;

        int readLen = 0;
        int totalReadLen = 0;
        byte[] headerData = new byte[8];

        while (totalReadLen < 8) {
            readLen = input.read(headerData, totalReadLen, 8 - totalReadLen, 0);
            if (readLen == -1) {
                throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
            }
            totalReadLen = totalReadLen + readLen;
        }

        capacity = UJCIUtil.bytes2int(headerData, 0);
        casinfo = new byte[CAS_INFO_SIZE];
        System.arraycopy(headerData, 4, casinfo, 0, 4);
        con.setCASInfo(casinfo);

        if (capacity <= 0) {
            resCode = 0;
            capacity = 0;
            return;
        }

        buffer = new byte[capacity];
        readData(input.getTimeout());

        resCode = readInt();

        if (resCode < 0) {
            int eCode = readInt();
            String msg;

            if (con.isRenewedSessionId()) {
                byte[] newSessionId = new byte[20];

                msg =
                        readString(
                                remainedCapacity() - newSessionId.length,
                                UJCIManager.sysCharsetName);
                readBytes(newSessionId);
                con.setNewSessionId(newSessionId);
            } else {
                msg = readString(remainedCapacity(), UJCIManager.sysCharsetName);
            }

            eCode = convertErrorByVersion(resCode, eCode);
            throw uconn.createJciException(UErrorCode.ER_DBMS, resCode, eCode, msg);
        }
    }

    UInputBuffer(UTimedDataInputStream relatedI, UConnection con, int timeout, int bodyTimeout)
            throws IOException, UJciException {
        input = relatedI;
        position = 0;
        uconn = con;

        int readLen = 0;
        int totalReadLen = 0;
        byte[] headerData = new byte[8];

        while (totalReadLen < 8) {
            readLen = input.read(headerData, totalReadLen, 8 - totalReadLen, timeout);
            if (readLen == -1) {
                throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
            }
            totalReadLen = totalReadLen + readLen;
        }

        capacity = UJCIUtil.bytes2int(headerData, 0);
        casinfo = new byte[CAS_INFO_SIZE];
        System.arraycopy(headerData, 4, casinfo, 0, 4);
        con.setCASInfo(casinfo);

        if (capacity <= 0) {
            resCode = 0;
            capacity = 0;
            return;
        }

        buffer = new byte[capacity];
        readData(bodyTimeout);

        resCode = readInt();

        if (resCode < 0) {
            int eCode = readInt();
            String msg;

            if (con.isRenewedSessionId()) {
                byte[] newSessionId = new byte[20];

                msg =
                        readString(
                                remainedCapacity() - newSessionId.length,
                                UJCIManager.sysCharsetName);
                readBytes(newSessionId);
                con.setNewSessionId(newSessionId);
            } else {
                msg = readString(remainedCapacity(), UJCIManager.sysCharsetName);
            }

            eCode = convertErrorByVersion(resCode, eCode);
            throw uconn.createJciException(UErrorCode.ER_DBMS, resCode, eCode, msg);
        }
    }

    int convertErrorByVersion(int indicator, int error) {
        if (!uconn.brokerInfoRenewedErrorCode()) {
            if (indicator == UErrorCode.CAS_ERROR_INDICATOR
                    || error == UErrorCode.CAS_ER_NOT_AUTHORIZED_CLIENT) {
                // old error converts to new error
                return error - 9000;
            }
        }

        return error;
    }

    byte[] getCasInfo() {
        return casinfo;
    }

    int getResCode() {
        return resCode;
    }

    byte readByte() throws UJciException {
        if (position >= capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        return buffer[position++];
    }

    void readBytes(byte value[], int offset, int len) throws UJciException {
        if (value == null) return;

        if (position + len > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        System.arraycopy(buffer, position, value, offset, len);
        position += len;
    }

    void readBytes(byte value[]) throws UJciException {
        readBytes(value, 0, value.length);
    }

    byte[] readBytes(int size) throws UJciException {
        byte[] value = new byte[size];
        readBytes(value, 0, size);
        return value;
    }

    double readDouble() throws UJciException {
        return Double.longBitsToDouble(readLong());
    }

    float readFloat() throws UJciException {
        return Float.intBitsToFloat(readInt());
    }

    int readInt() throws UJciException {
        if (position + 4 > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        int data = UJCIUtil.bytes2int(buffer, position);
        position += 4;

        return data;
    }

    long readLong() throws UJciException {
        long data = 0;

        if (position + 8 > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        for (int i = 0; i < 8; i++) {
            data <<= 8;
            data |= (buffer[position++] & 0xff);
        }

        return data;
    }

    short readShort() throws UJciException {
        if (position + 2 > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        short data = UJCIUtil.bytes2short(buffer, position);
        position += 2;

        return data;
    }

    String readString(int size, String charsetName) throws UJciException {
        String stringData;

        if (size <= 0) return null;

        if (position + size > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        if (charsetName != null) {
            try {
                stringData = new String(buffer, position, size - 1, charsetName);
            } catch (java.io.UnsupportedEncodingException e) {
                stringData = new String(buffer, position, size - 1);
            }
        } else {
            stringData = new String(buffer, position, size - 1);
        }

        position += size;

        return stringData;
    }

    CUBRIDBinaryString readBinaryString(int size) throws UJciException {
        byte[] byteArray;

        if (size <= 0) return null;

        if (position + size > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        byteArray = java.util.Arrays.copyOfRange(buffer, position, position + size - 1);

        CUBRIDBinaryString stringData = new CUBRIDBinaryString(byteArray);

        position += size;

        return stringData;
    }

    UDateTimeFields readDate() throws UJciException {
        int year, month, day;
        year = readShort();
        month = readShort();
        day = readShort();

        if (year == 0 && month == 0 && day == 0) {
            if (uconn.getZeroDateTimeBehavior()
                    .equals(UConnection.ZERO_DATETIME_BEHAVIOR_EXCEPTION)) {
                throw new UJciException(UErrorCode.ER_ILLEGAL_TIMESTAMP);
            } else if (uconn.getZeroDateTimeBehavior()
                    .equals(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_NULL)) {
                return null;
            }
        }

        Calendar cal = Calendar.getInstance();
        if (year == 0 && month == 0 && day == 0) {
            cal.set(0, 0, 1, 0, 0, 0); /* round to 0001-01-01 00:00:00) */
        } else {
            cal.set(year, month - 1, day, 0, 0, 0);
        }
        cal.set(Calendar.MILLISECOND, 0);

        return UDateTimeFields.ofDate(cal.getTimeInMillis(), year, month, day, keepsZeroDate());
    }

    UDateTimeFields readTime() throws UJciException {
        int hour, minute, second;
        hour = readShort();
        minute = readShort();
        second = readShort();

        Calendar cal = Calendar.getInstance();
        cal.set(1970, 0, 1, hour, minute, second);
        cal.set(Calendar.MILLISECOND, 0);

        return UDateTimeFields.ofTime(cal.getTimeInMillis(), hour, minute, second);
    }

    UDateTimeFields readTimestamp(boolean is_tz) throws UJciException {
        int year, month, day, hour, minute, second;
        year = readShort();
        month = readShort();
        day = readShort();
        hour = readShort();
        minute = readShort();
        second = readShort();

        if (year == 0 && month == 0 && day == 0) {
            if (uconn.getZeroDateTimeBehavior()
                    .equals(UConnection.ZERO_DATETIME_BEHAVIOR_EXCEPTION)) {
                throw new UJciException(UErrorCode.ER_ILLEGAL_TIMESTAMP);
            } else if (uconn.getZeroDateTimeBehavior()
                    .equals(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_NULL)) {
                return null;
            }
        }

        Calendar cal = Calendar.getInstance();
        if (is_tz) {
            cal.setTimeZone(TimeZone.getTimeZone("UTC"));
        }
        if (year == 0 && month == 0 && day == 0) {
            cal.setTimeInMillis(0); /* round to 1970-01-01 00:00:00 UTC */
        } else {
            cal.set(year, month - 1, day, hour, minute, second);
        }
        cal.set(Calendar.MILLISECOND, 0);

        return UDateTimeFields.ofTimestamp(
                cal.getTimeInMillis(), year, month, day, hour, minute, second, keepsZeroDate());
    }

    /*
     * Whether a date read here keeps its zero date and shows it as it is (convertToString,
     * UDateTimeFields.toSqlValue): given to the factory, so the value never changes afterwards.
     */
    private boolean keepsZeroDate() {
        return uconn.getZeroDateTimeBehavior()
                .equals(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_STRING);
    }

    UDateTimeTzFields readTimestamptz(int size) throws UJciException {
        if (position + size > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        int start = position;
        UDateTimeFields fields = readTimestamp(true);
        String timezone = readTimezone(size, position - start);
        return fields == null ? null : fields.atTimezone(timezone);
    }

    UDateTimeFields readDatetime(boolean is_tz) throws UJciException {
        int year, month, day, hour, minute, second, millisecond;
        year = readShort();
        month = readShort();
        day = readShort();
        hour = readShort();
        minute = readShort();
        second = readShort();
        millisecond = readShort();

        if (year == 0 && month == 0 && day == 0) {
            if (uconn.getZeroDateTimeBehavior()
                    .equals(UConnection.ZERO_DATETIME_BEHAVIOR_EXCEPTION)) {
                throw new UJciException(UErrorCode.ER_ILLEGAL_TIMESTAMP);
            } else if (uconn.getZeroDateTimeBehavior()
                    .equals(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_NULL)) {
                return null;
            }
        }

        Calendar cal = Calendar.getInstance();
        if (is_tz) {
            cal.setTimeZone(TimeZone.getTimeZone("UTC"));
        }
        if (year == 0 && month == 0 && day == 0) {
            cal.set(0, 0, 1, 0, 0, 0); /* round to 0001-01-01 00:00:00) */
        } else {
            cal.set(year, month - 1, day, hour, minute, second);
        }
        cal.set(Calendar.MILLISECOND, millisecond);

        return UDateTimeFields.ofDatetime(
                cal.getTimeInMillis(),
                year,
                month,
                day,
                hour,
                minute,
                second,
                millisecond,
                keepsZeroDate());
    }

    UDateTimeTzFields readDatetimetz(int size) throws UJciException {
        if (position + size > capacity) {
            throw uconn.createJciException(UErrorCode.ER_ILLEGAL_DATA_SIZE);
        }

        int start = position;
        UDateTimeFields fields = readDatetime(true);
        String timezone = readTimezone(size, position - start);
        return fields == null ? null : fields.atTimezone(timezone);
    }

    /* The time zone text after the fields, which ends with a NUL. */
    private String readTimezone(int size, int fieldsSize) {
        String timezone = new String(buffer, position, size - fieldsSize - 1);
        position += size - fieldsSize;
        return timezone;
    }

    CUBRIDOID readOID(CUBRIDConnection con) throws UJciException {
        byte[] oid = readBytes(UConnection.OID_BYTE_SIZE);
        for (int i = 0; i < oid.length; i++) {
            if (oid[i] != (byte) 0) {
                return (new CUBRIDOIDImpl(con, oid));
            }
        }
        return null;
    }

    CUBRIDBfile readBfile(int packedLobHandleSize, CUBRIDConnection conn) throws UJciException {
        try {
            byte[] packedLobHandle = readBytes(packedLobHandleSize);
            return new CUBRIDBfile(conn, packedLobHandle, true, uconn.brokerSpeaksV13());
        } catch (Exception e) {
            throw uconn.createJciException(UErrorCode.ER_UNKNOWN, e);
        }
    }

    CUBRIDCfile readCfile(int packedLobHandleSize, CUBRIDConnection conn) throws UJciException {
        try {
            byte[] packedLobHandle = readBytes(packedLobHandleSize);
            return new CUBRIDCfile(
                    conn,
                    packedLobHandle,
                    conn.getUConnection().getCharset(),
                    true,
                    uconn.brokerSpeaksV13());
        } catch (Exception e) {
            throw uconn.createJciException(UErrorCode.ER_UNKNOWN, e);
        }
    }

    private UInternalLobBatch lobBatch(int column) {
        UInternalLobBatch batch = lobBatches.get(column);
        if (batch == null) {
            batch = new UInternalLobBatch();
            lobBatches.put(column, batch);
        }
        return batch;
    }

    /*
     * An internal LOB column carries a reference, not content: the value's byte length followed by the locator
     * that names it.  The bytes are pulled when they are read: those of small values together with the next ones of
     * their column this reply brought (UInternalLobBatch), those of a bigger one over STREAM_READ_*.
     */
    CUBRIDBlob readInternalBlob(int dataSize, CUBRIDConnection conn, int column)
            throws UJciException {
        try {
            byte wireKind = readByte();
            if (wireKind == UConnection.INTERNAL_LOB_WIRE_INLINE) {
                return new CUBRIDBlob(conn, readBytes(dataSize - 1));
            }
            if (wireKind != UConnection.INTERNAL_LOB_WIRE_REF || dataSize < 1 + 8) {
                throw uconn.createJciException(UErrorCode.ER_COMMUNICATION);
            }
            long byteLength = readLong();
            byte[] locator = readBytes(dataSize - 1 - 8);
            return new CUBRIDBlob(
                    conn, byteLength, locator, lobBatch(column).add(locator, byteLength));
        } catch (UJciException e) {
            throw e;
        } catch (Exception e) {
            throw uconn.createJciException(UErrorCode.ER_UNKNOWN, e);
        }
    }

    CUBRIDClob readInternalClob(int dataSize, CUBRIDConnection conn, int column)
            throws UJciException {
        try {
            String charset = conn.getUConnection().getCharset();
            byte wireKind = readByte();
            if (wireKind == UConnection.INTERNAL_LOB_WIRE_INLINE) {
                return new CUBRIDClob(conn, readBytes(dataSize - 1), charset);
            }
            if (wireKind != UConnection.INTERNAL_LOB_WIRE_REF || dataSize < 1 + 8) {
                throw uconn.createJciException(UErrorCode.ER_COMMUNICATION);
            }
            long byteLength = readLong();
            byte[] locator = readBytes(dataSize - 1 - 8);
            return new CUBRIDClob(
                    conn, byteLength, locator, charset, lobBatch(column).add(locator, byteLength));
        } catch (UJciException e) {
            throw e;
        } catch (Exception e) {
            throw uconn.createJciException(UErrorCode.ER_UNKNOWN, e);
        }
    }

    int remainedCapacity() {
        return capacity - position;
    }

    CUBRIDXid readXid() throws UJciException {
        readInt(); // msg_size
        int formatId = readInt();
        int gid_size = readInt();
        int bid_size = readInt();
        byte[] gid = readBytes(gid_size);
        byte[] bid = readBytes(bid_size);

        return (new CUBRIDXid(formatId, gid, bid));
    }

    private void readData(int timeout) throws IOException, UJciException {
        int realRead = 0, tempRead = 0;
        while (realRead < capacity) {
            tempRead = input.read(buffer, realRead, capacity - realRead, timeout);
            if (tempRead < 0) {
                capacity = realRead;
                break;
            }
            realRead += tempRead;
        }
    }
}
