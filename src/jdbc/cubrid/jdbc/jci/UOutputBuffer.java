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
import cubrid.jdbc.driver.CUBRIDCfile;
import cubrid.jdbc.driver.CUBRIDLobHandle;
import cubrid.jdbc.util.ByteArrayBuffer;
import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDTimestamptz;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import javax.transaction.xa.Xid;

class UOutputBuffer {
    private static final int NANOS_PER_MILLI = 1000000;
    private static final DateTimeFormatter OFFSET_TEXT =
            DateTimeFormatter.ofPattern("xxxxx", Locale.ROOT);

    private UConnection u_con;
    private OutputStream output;
    private ByteArrayBuffer dataBuffer;

    UOutputBuffer(UConnection ucon) throws IOException {
        this.u_con = ucon;
        output = u_con.getOutputStream();
        dataBuffer = new ByteArrayBuffer();
    }

    private void initBuffer() throws IOException {
        dataBuffer.reset();
    }

    void sendData() throws IOException {
        dataBuffer.writeToStream(u_con.getCASInfo(), output);
        initBuffer();
    }

    void newRequest(OutputStream out, UFunctionCode func_code) throws IOException {
        if (u_con != null) {
            u_con.noteRequest(func_code);
        }
        output = out;
        initBuffer();
        dataBuffer.writeByte(func_code.getCode());
    }

    void newRequest(UFunctionCode func_code) throws IOException {
        u_con.noteRequest(func_code);
        output = u_con.getOutputStream();
        initBuffer();
        dataBuffer.writeByte(func_code.getCode());
    }

    int addInt(int intValue) throws IOException {
        dataBuffer.writeInt(4);
        dataBuffer.writeInt(intValue);
        return 8;
    }

    int addLong(long longValue) throws IOException {
        dataBuffer.writeInt(8);
        dataBuffer.writeLong(longValue);
        return 12;
    }

    int addByte(byte bValue) throws IOException {
        dataBuffer.writeInt(1);
        dataBuffer.writeByte(bValue);
        return 5;
    }

    /* a type code, in the broker's numbering */
    int addType(byte type) throws IOException {
        return addByte(u_con.typeForBroker(type));
    }

    int addBytes(byte[] value) throws IOException {
        return addBytes(value, 0, value.length);
    }

    int addBytes(byte[] value, int offset, int len) throws IOException {
        dataBuffer.writeInt(len);
        dataBuffer.write(value, offset, len);
        return len + 4;
    }

    /*
     * The NULL of a BIT or BIT VARYING sent with size 0 would be stored as an empty bit string,
     * and an older broker breaks the connection on -1.
     */
    int addNull() throws IOException {
        dataBuffer.writeInt(u_con.brokerSpeaksV13() ? -1 : 0);
        return 4;
    }

    int addOmitted() throws IOException {
        dataBuffer.writeInt(0);
        return 4;
    }

    int addStringWithNull(String str) throws IOException {
        byte[] b;

        try {
            b = str.getBytes(u_con.getCharset());
        } catch (java.io.UnsupportedEncodingException e) {
            b = str.getBytes();
        }

        dataBuffer.writeInt(b.length + 1);
        dataBuffer.write(b, 0, b.length);
        dataBuffer.writeByte((byte) 0);
        return b.length + 5;
    }

    int addBinaryString(CUBRIDBinaryString binary_string) {
        dataBuffer.writeInt(binary_string.length + 1);
        dataBuffer.write(binary_string.getBytes(), 0, binary_string.length);
        dataBuffer.writeByte((byte) 0);
        return binary_string.length + 5;
    }

    int addDouble(double value) throws IOException {
        dataBuffer.writeInt(8);
        dataBuffer.writeDouble(value);
        return 12;
    }

    int addShort(short value) throws IOException {
        dataBuffer.writeInt(2);
        dataBuffer.writeShort(value);
        return 6;
    }

    int addFloat(float value) throws IOException {
        dataBuffer.writeInt(4);
        dataBuffer.writeFloat(value);
        return 8;
    }

    int addDate(Date value) throws IOException {
        dataBuffer.writeInt(14);
        writeDate(value);
        return 18;
    }

    private Calendar c = Calendar.getInstance();

    private void writeDate(Date date) throws IOException {
        c.setTime(date);
        dataBuffer.writeShort(c.get(Calendar.YEAR));
        dataBuffer.writeShort(c.get(Calendar.MONTH) + 1);
        dataBuffer.writeShort(c.get(Calendar.DAY_OF_MONTH));
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
    }

    int addDate(LocalDate value) throws IOException {
        dataBuffer.writeInt(14);
        dataBuffer.writeShort(value.getYear());
        dataBuffer.writeShort(value.getMonthValue());
        dataBuffer.writeShort(value.getDayOfMonth());
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        return 18;
    }

    int addTimestamp(LocalDateTime value) throws IOException {
        dataBuffer.writeInt(14);
        dataBuffer.writeShort(value.getYear());
        dataBuffer.writeShort(value.getMonthValue());
        dataBuffer.writeShort(value.getDayOfMonth());
        dataBuffer.writeShort(value.getHour());
        dataBuffer.writeShort(value.getMinute());
        dataBuffer.writeShort(value.getSecond());
        dataBuffer.writeShort((short) 0);
        return 18;
    }

    int addTime(LocalTime value) throws IOException {
        dataBuffer.writeInt(14);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort(value.getHour());
        dataBuffer.writeShort(value.getMinute());
        dataBuffer.writeShort(value.getSecond());
        dataBuffer.writeShort((short) 0);
        return 18;
    }

    int addDatetime(LocalDateTime value) throws IOException {
        dataBuffer.writeInt(14);
        dataBuffer.writeShort(value.getYear());
        dataBuffer.writeShort(value.getMonthValue());
        dataBuffer.writeShort(value.getDayOfMonth());
        dataBuffer.writeShort(value.getHour());
        dataBuffer.writeShort(value.getMinute());
        dataBuffer.writeShort(value.getSecond());
        dataBuffer.writeShort(value.getNano() / NANOS_PER_MILLI);
        return 18;
    }

    int addTime(Time value) throws IOException {
        dataBuffer.writeInt(14);
        writeTime(value);
        return 18;
    }

    private void writeTime(Time date) throws IOException {
        c.setTime(date);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort((short) 0);
        dataBuffer.writeShort(c.get(Calendar.HOUR_OF_DAY));
        dataBuffer.writeShort(c.get(Calendar.MINUTE));
        dataBuffer.writeShort(c.get(Calendar.SECOND));
        dataBuffer.writeShort((short) 0);
    }

    int addTimestamp(Timestamp value) throws IOException {
        dataBuffer.writeInt(14);
        writeTimestamp(value, false, false);
        return 18;
    }

    int addTimestamptz(CUBRIDTimestamptz value) throws IOException {
        int timezone_len;
        String timezone_str;

        timezone_str = value.getTimezone();
        timezone_len = timezone_str.length();

        dataBuffer.writeInt(14 + timezone_len);
        writeTimestamp(value, false, true);
        dataBuffer.write(timezone_str.getBytes(), 0, timezone_len);

        return 4 + 14 + timezone_len;
    }

    private void writeTimestamp(Timestamp date, boolean withMili, boolean isUTC)
            throws IOException {
        TimeZone oldtimezone;

        oldtimezone = c.getTimeZone();
        if (isUTC) {
            c.setTimeZone(TimeZone.getTimeZone("UTC"));
        }

        c.setTime(date);
        dataBuffer.writeShort(c.get(Calendar.YEAR));
        dataBuffer.writeShort(c.get(Calendar.MONTH) + 1);
        dataBuffer.writeShort(c.get(Calendar.DAY_OF_MONTH));
        dataBuffer.writeShort(c.get(Calendar.HOUR_OF_DAY));
        dataBuffer.writeShort(c.get(Calendar.MINUTE));
        dataBuffer.writeShort(c.get(Calendar.SECOND));
        if (withMili) {
            dataBuffer.writeShort(c.get(Calendar.MILLISECOND));
        } else {
            dataBuffer.writeShort((short) 0);
        }

        if (isUTC) {
            c.setTimeZone(oldtimezone);
        }
    }

    int addDatetime(Timestamp value) throws IOException {
        dataBuffer.writeInt(14);
        writeTimestamp(value, true, false);
        return 18;
    }

    int addFields(UDateTimeFields value) throws IOException {
        dataBuffer.writeInt(14);
        for (int field : value.wireFields()) {
            dataBuffer.writeShort(field);
        }
        return 18;
    }

    int addDatetimetz(CUBRIDTimestamptz value) throws IOException {
        int timezone_len;
        String timezone_str;

        timezone_str = value.getTimezone();
        timezone_len = timezone_str.length();

        dataBuffer.writeInt(14 + timezone_len);
        writeTimestamp(value, true, true);
        dataBuffer.write(timezone_str.getBytes(), 0, timezone_len);

        return 4 + 14 + timezone_len;
    }

    int addDatetimetz(OffsetDateTime value) throws IOException {
        /* xxxxx writes an offset of 0 as +00:00; CUBRID does not accept Z. */
        String timezone = OFFSET_TEXT.format(value);

        dataBuffer.writeInt(14 + timezone.length());
        dataBuffer.writeShort(value.getYear());
        dataBuffer.writeShort(value.getMonthValue());
        dataBuffer.writeShort(value.getDayOfMonth());
        dataBuffer.writeShort(value.getHour());
        dataBuffer.writeShort(value.getMinute());
        dataBuffer.writeShort(value.getSecond());
        dataBuffer.writeShort(value.getNano() / NANOS_PER_MILLI);
        dataBuffer.write(timezone.getBytes(), 0, timezone.length());

        return 4 + 14 + timezone.length();
    }

    int addOID(CUBRIDOID value) throws IOException {
        byte[] b = value.getOID();

        if (b == null || b.length != UConnection.OID_BYTE_SIZE) {
            b = new byte[UConnection.OID_BYTE_SIZE];
        }

        dataBuffer.writeInt(UConnection.OID_BYTE_SIZE);
        dataBuffer.write(b, 0, b.length);
        return UConnection.OID_BYTE_SIZE + 4;
    }

    int addXid(Xid xid) throws IOException {
        byte[] gid = xid.getGlobalTransactionId();
        byte[] bid = xid.getBranchQualifier();
        int msgSize = 12 + gid.length + bid.length;
        dataBuffer.writeInt(msgSize);
        dataBuffer.writeInt(xid.getFormatId());
        dataBuffer.writeInt(gid.length);
        dataBuffer.writeInt(bid.length);
        dataBuffer.write(gid, 0, gid.length);
        dataBuffer.write(bid, 0, bid.length);
        return msgSize + 4;
    }

    int addCacheTime(UStatementCacheData cache_data) throws IOException {
        int sec, usec;
        if (cache_data == null) {
            sec = usec = 0;
        } else {
            sec = (int) (cache_data.srvCacheTime >>> 32);
            usec = (int) (cache_data.srvCacheTime);
        }
        dataBuffer.writeInt(8);
        dataBuffer.writeInt(sec);
        dataBuffer.writeInt(usec);
        return 12;
    }

    int addBfile(CUBRIDBfile value) throws IOException {
        return addLob(value.getLobHandle());
    }

    int addCfile(CUBRIDCfile value) throws IOException {
        return addLob(value.getLobHandle());
    }

    private int addLob(CUBRIDLobHandle lobHandle) throws IOException {
        byte[] packedLobHandle = lobHandle.getPackedLobHandle();

        dataBuffer.writeInt(packedLobHandle.length);
        dataBuffer.write(packedLobHandle, 0, packedLobHandle.length);
        return packedLobHandle.length + 4;
    }

    int writeParameter(byte type, Object value, boolean setDefaultValue)
            throws UJciException, IOException {
        String stringData;

        if (setDefaultValue == false && value == null) {
            return addNull();
        }

        switch (type) {
            case UUType.U_TYPE_NULL:
                return addNull();
            case UUType.U_TYPE_JSON:
            case UUType.U_TYPE_CHAR:
            case UUType.U_TYPE_NCHAR:
            case UUType.U_TYPE_STRING:
            case UUType.U_TYPE_VARNCHAR:
            case UUType.U_TYPE_ENUM:
                if (value instanceof CUBRIDBinaryString) {
                    return addBinaryString((CUBRIDBinaryString) value);
                } else {
                    if (value == null) {
                        stringData = "";
                    } else {
                        stringData = UGetTypeConvertedValue.getString(value);
                    }
                    return addStringWithNull(stringData);
                }
            case UUType.U_TYPE_NUMERIC:
                if (value == null) {
                    stringData = "";
                } else {
                    stringData = UGetTypeConvertedValue.getString(value);
                }
                return addStringWithNull(stringData);
            case UUType.U_TYPE_BIT:
            case UUType.U_TYPE_VARBIT:
                if (value == null) {
                    return addByte((byte) 0);
                } else {
                    if (value instanceof byte[]) {
                        return addBytes(UGetTypeConvertedValue.getBytes(value));
                    } else {
                        return addByte(UGetTypeConvertedValue.getByte(value));
                    }
                }
            case UUType.U_TYPE_MONETARY:
            case UUType.U_TYPE_DOUBLE:
                if (value == null) {
                    return addDouble(0);
                } else {
                    return addDouble(UGetTypeConvertedValue.getDouble(value));
                }
            case UUType.U_TYPE_DATE:
                if (value == null) {
                    return addDate(UGetTypeConvertedValue.getDate(new Timestamp(0)));
                } else if (value instanceof UDateTimeFields) {
                    return addFields((UDateTimeFields) value);
                } else if (value instanceof LocalDate) {
                    return addDate((LocalDate) value);
                } else if (value instanceof LocalDateTime) {
                    return addDate(((LocalDateTime) value).toLocalDate());
                } else {
                    return addDate(UGetTypeConvertedValue.getDate(value));
                }
            case UUType.U_TYPE_TIME:
                if (value == null) {
                    return addTime(UGetTypeConvertedValue.getTime(new Timestamp(0)));
                } else if (value instanceof UDateTimeFields) {
                    return addFields((UDateTimeFields) value);
                } else if (value instanceof LocalTime) {
                    return addTime((LocalTime) value);
                } else if (value instanceof LocalDateTime) {
                    return addTime(((LocalDateTime) value).toLocalTime());
                } else {
                    return addTime(UGetTypeConvertedValue.getTime(value));
                }

            case UUType.U_TYPE_TIMESTAMP:
                if (value == null) {
                    return addTimestamp(UGetTypeConvertedValue.getTimestamp(new Timestamp(0)));
                } else if (value instanceof UDateTimeFields) {
                    return addFields((UDateTimeFields) value);
                } else if (value instanceof LocalDateTime) {
                    return addTimestamp((LocalDateTime) value);
                } else if (value instanceof LocalDate) {
                    return addTimestamp(((LocalDate) value).atStartOfDay());
                } else if (value instanceof LocalTime) {
                    return addTimestamp(((LocalTime) value).atDate(UDateTimeFields.TIME_BASE_DATE));
                } else {
                    return addTimestamp(UGetTypeConvertedValue.getTimestamp(value));
                }

            case UUType.U_TYPE_TIMESTAMPTZ:
            case UUType.U_TYPE_TIMESTAMPLTZ:
                if (value == null) {
                    return addTimestamptz(UGetTypeConvertedValue.getTimestamptz(new Timestamp(0)));
                } else {
                    return addTimestamptz(UGetTypeConvertedValue.getTimestamptz(value));
                }

            case UUType.U_TYPE_DATETIME:
                if (value == null) {
                    return addDatetime(UGetTypeConvertedValue.getTimestamp(new Timestamp(0)));
                } else if (value instanceof UDateTimeFields) {
                    return addFields((UDateTimeFields) value);
                } else if (value instanceof LocalDateTime) {
                    return addDatetime((LocalDateTime) value);
                } else if (value instanceof LocalDate) {
                    return addDatetime(((LocalDate) value).atStartOfDay());
                } else if (value instanceof LocalTime) {
                    return addDatetime(((LocalTime) value).atDate(UDateTimeFields.TIME_BASE_DATE));
                } else {
                    return addDatetime(UGetTypeConvertedValue.getTimestamp(value));
                }

            case UUType.U_TYPE_DATETIMETZ:
            case UUType.U_TYPE_DATETIMELTZ:
                if (value == null) {
                    return addDatetimetz(UGetTypeConvertedValue.getTimestamptz(new Timestamp(0)));
                } else if (value instanceof OffsetDateTime) {
                    return addDatetimetz((OffsetDateTime) value);
                } else {
                    return addDatetimetz(UGetTypeConvertedValue.getTimestamptz(value));
                }

            case UUType.U_TYPE_FLOAT:
                if (value == null) {
                    return addFloat(UGetTypeConvertedValue.getFloat(0));
                } else {
                    return addFloat(UGetTypeConvertedValue.getFloat(value));
                }
            case UUType.U_TYPE_SHORT:
            case UUType.U_TYPE_USHORT:
                if (value == null) {
                    return addShort(UGetTypeConvertedValue.getShort(0));
                } else {
                    return addShort(UGetTypeConvertedValue.getShort(value));
                }
            case UUType.U_TYPE_INT:
            case UUType.U_TYPE_UINT:
                if (value == null) {
                    return addInt(UGetTypeConvertedValue.getInt(0));
                } else {
                    return addInt(UGetTypeConvertedValue.getInt(value));
                }
            case UUType.U_TYPE_BIGINT:
            case UUType.U_TYPE_UBIGINT:
                if (value == null) {
                    return addLong(UGetTypeConvertedValue.getLong(0));
                } else {
                    return addLong(UGetTypeConvertedValue.getLong(value));
                }
            case UUType.U_TYPE_SET:
            case UUType.U_TYPE_MULTISET:
            case UUType.U_TYPE_SEQUENCE:
                if (value == null) {
                    return addNull();
                } else {
                    if (!(value instanceof CUBRIDArray)) {
                        throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
                    }
                    return writeCollection((CUBRIDArray) value, setDefaultValue);
                }
            case UUType.U_TYPE_OBJECT:
                if (value == null) {
                    return addNull();
                } else {
                    if (!(value instanceof CUBRIDOID)) {
                        throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
                    }
                    return addOID((CUBRIDOID) value);
                }
            case UUType.U_TYPE_BLOB:
            case UUType.U_TYPE_CLOB:
                if (!(value instanceof UStatement.InternalLobContent)) {
                    throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
                }
                /* a counted NUL after it, as after a string: no bytes at all would be a NULL */
                byte[] content = ((UStatement.InternalLobContent) value).bytes;
                return addBytes(Arrays.copyOf(content, content.length + 1));
            case UUType.U_TYPE_INTERNAL_BLOB_UPLOAD:
            case UUType.U_TYPE_INTERNAL_CLOB_UPLOAD:
                if (!(value instanceof byte[])) {
                    throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
                }
                return addBytes((byte[]) value);
            case UUType.U_TYPE_BFILE:
                if (value == null) {
                    return addNull();
                } else {
                    if (!(value instanceof CUBRIDBfile)) {
                        throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
                    }
                    return addBfile((CUBRIDBfile) value);
                }
            case UUType.U_TYPE_CFILE:
                if (value == null) {
                    return addNull();
                } else {
                    if (!(value instanceof CUBRIDCfile)) {
                        throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
                    }
                    return addCfile((CUBRIDCfile) value);
                }
            case UUType.U_TYPE_RESULTSET:
                return addNull();
            default:
                throw u_con.createJciException(UErrorCode.ER_TYPE_CONVERSION);
        }
    }

    private int writeCollection(CUBRIDArray data, boolean setDefaultValue)
            throws UJciException, IOException {
        Object[] values = (Object[]) data.getArray();
        if (values == null) {
            dataBuffer.writeInt(1);
            dataBuffer.writeByte(u_con.typeForBroker((byte) data.getBaseType()));
            return 5;
        }

        int collection_size = 1;
        ByteArrayBuffer saveBuffer = dataBuffer;
        try {
            dataBuffer = new ByteArrayBuffer(false);
            dataBuffer.writeByte(u_con.typeForBroker((byte) data.getBaseType()));

            switch (data.getBaseType()) {
                case UUType.U_TYPE_BIT:
                case UUType.U_TYPE_VARBIT:
                    byte[][] byteValues = null;
                    if (values instanceof byte[][]) {
                        byteValues = (byte[][]) values;
                    } else if (values instanceof Boolean[]) {
                        byteValues = new byte[values.length][];
                        for (int i = 0; i < byteValues.length; i++) {
                            if (((Boolean[]) values)[i] != null) {
                                byteValues[i] = new byte[1];
                                byteValues[i][0] =
                                        (((Boolean[]) values)[i].booleanValue() == true)
                                                ? (byte) 1
                                                : (byte) 0;
                            } else {
                                byteValues[i] = null;
                            }
                        }
                    }

                    for (int i = 0; byteValues != null && i < byteValues.length; i++) {
                        if (byteValues[i] == null) {
                            collection_size += addNull();
                        } else {
                            collection_size += addBytes(byteValues[i]);
                        }
                    }
                    break;
                case UUType.U_TYPE_NUMERIC:
                    for (int i = 0; i < values.length; i++) {
                        if (values[i] == null) {
                            collection_size += addNull();
                        } else {
                            collection_size +=
                                    addStringWithNull(UGetTypeConvertedValue.getString(values[i]));
                        }
                    }
                    break;
                case UUType.U_TYPE_SHORT:
                case UUType.U_TYPE_USHORT:
                case UUType.U_TYPE_INT:
                case UUType.U_TYPE_UINT:
                case UUType.U_TYPE_BIGINT:
                case UUType.U_TYPE_UBIGINT:
                case UUType.U_TYPE_FLOAT:
                case UUType.U_TYPE_DOUBLE:
                case UUType.U_TYPE_MONETARY:
                case UUType.U_TYPE_DATE:
                case UUType.U_TYPE_TIME:
                case UUType.U_TYPE_TIMETZ:
                case UUType.U_TYPE_TIMESTAMP:
                case UUType.U_TYPE_TIMESTAMPTZ:
                case UUType.U_TYPE_TIMESTAMPLTZ:
                case UUType.U_TYPE_DATETIME:
                case UUType.U_TYPE_DATETIMETZ:
                case UUType.U_TYPE_DATETIMELTZ:
                case UUType.U_TYPE_OBJECT:
                case UUType.U_TYPE_BFILE:
                case UUType.U_TYPE_CFILE:
                case UUType.U_TYPE_BLOB:
                case UUType.U_TYPE_CLOB:
                case UUType.U_TYPE_CHAR:
                case UUType.U_TYPE_NCHAR:
                case UUType.U_TYPE_STRING:
                case UUType.U_TYPE_VARNCHAR:
                case UUType.U_TYPE_ENUM:
                case UUType.U_TYPE_JSON:
                    for (int i = 0; i < values.length; i++) {
                        if (values[i] == null) {
                            collection_size += addNull();
                        } else {
                            collection_size +=
                                    writeParameter(
                                            (byte) data.getBaseType(), values[i], setDefaultValue);
                        }
                    }
                    break;
                case UUType.U_TYPE_NULL:
                default:
                    for (int i = 0; i < values.length; i++) {
                        collection_size += addNull();
                    }
            }

            saveBuffer.merge(collection_size, dataBuffer);
        } finally {
            dataBuffer = saveBuffer;
        }
        return collection_size + 4;
    }
}
