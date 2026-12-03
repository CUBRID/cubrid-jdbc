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

import cubrid.jdbc.driver.CUBRIDBinaryString;
import cubrid.jdbc.driver.CUBRIDBlob;
import cubrid.jdbc.driver.CUBRIDClob;
import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.CUBRIDException;
import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDTimestamp;
import cubrid.sql.CUBRIDTimestamptz;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.TimeZone;

public abstract class UGetTypeConvertedValue {
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT);
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private static final DateTimeFormatter DATETIME_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS", Locale.ROOT);

    public static BigDecimal getBigDecimal(Object data) throws UJciException {
        if (data == null) return null;
        else if (data instanceof BigDecimal) return (BigDecimal) data;
        else if (data instanceof String) {
            try {
                return new BigDecimal((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Long) {
            return new BigDecimal(((Long) data).longValue());
        } else if (data instanceof Number) {
            return new BigDecimal(((Number) data).doubleValue());
        } else if (data instanceof Boolean)
            return new BigDecimal(
                    (((Boolean) data).booleanValue() == true) ? (double) 1 : (double) 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static CUBRIDBlob getBlob(Object data, CUBRIDConnection conn) throws UJciException {
        if (data == null) return null;
        else if (data instanceof CUBRIDBlob) return (CUBRIDBlob) data;
        else if (data instanceof byte[]) {
            try {
                return new CUBRIDBlob(conn, (byte[]) data, false);
            } catch (Exception e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        }
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static boolean getBoolean(Object data) throws UJciException {
        if (data == null) return false;
        else if (data instanceof Boolean) return ((Boolean) data).booleanValue();
        else if (data instanceof String)
            return (((((String) data).trim()).compareTo("0") == 0) ? false : true);
        else if (data instanceof Number)
            return ((((Number) data).doubleValue() == (double) 0) ? false : true);
        else if (data instanceof byte[]) return ((((byte[]) data)[0] == 0) ? false : true);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static byte getByte(Object data) throws UJciException {
        if (data == null) return (byte) 0;
        else if (data instanceof Number) return ((Number) data).byteValue();
        else if (data instanceof byte[]) {
            if (((byte[]) data).length != 1) throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            return ((byte[]) data)[0];
        } else if (data instanceof String) {
            try {
                return Byte.parseByte((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Boolean)
            return ((((Boolean) data).booleanValue() == true) ? (byte) -128 : (byte) 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static byte[] getBytes(Object data) throws UJciException {
        if (data == null) return null;

        if (data instanceof byte[]) return (byte[]) ((byte[]) data).clone();

        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static CUBRIDClob getClob(Object data, CUBRIDConnection conn) throws UJciException {
        if (data == null) return null;
        else if (data instanceof CUBRIDClob) return (CUBRIDClob) data;
        else if (data instanceof String) {
            try {
                return new CUBRIDClob(
                        conn,
                        ((String) data).getBytes(),
                        conn.getUConnection().getCharset(),
                        false);
            } catch (Exception e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        }
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static Date getDate(Object data) throws UJciException {
        refuseKeptZeroDate(data);
        data = UDateTimeValue.sqlValueOf(data);
        if (data == null) return null;
        else if (data instanceof Date) return new Date(((Date) data).getTime());
        else if (data instanceof Timestamp) return new Date(((Timestamp) data).getTime());
        else if (data instanceof String) {
            try {
                return Date.valueOf((String) data);
            } catch (IllegalArgumentException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        }

        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static double getDouble(Object data) throws UJciException {
        if (data == null) return (double) 0;
        else if (data instanceof Number) return ((Number) data).doubleValue();
        else if (data instanceof String) {
            try {
                return Double.parseDouble((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Boolean)
            return ((((Boolean) data).booleanValue() == true) ? (double) 1 : (double) 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static float getFloat(Object data) throws UJciException {
        if (data == null) return (float) 0;
        else if (data instanceof Number) return ((Number) data).floatValue();
        else if (data instanceof String) {
            try {
                return Float.parseFloat((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Boolean)
            return ((((Boolean) data).booleanValue() == true) ? (float) 1 : (float) 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static int getInt(Object data) throws UJciException {
        if (data == null) return 0;
        else if (data instanceof Number) return ((Number) data).intValue();
        else if (data instanceof String) {
            try {
                return Integer.parseInt((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Boolean)
            return ((((Boolean) data).booleanValue() == true) ? 1 : 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static long getLong(Object data) throws UJciException {
        if (data == null) return (long) 0;
        else if (data instanceof String) {
            try {
                return Long.parseLong((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Number) return ((Number) data).longValue();
        else if (data instanceof Boolean)
            return ((((Boolean) data).booleanValue() == true) ? (long) 1 : (long) 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static short getShort(Object data) throws UJciException {
        if (data == null) return (short) 0;
        else if (data instanceof Number) return ((Number) data).shortValue();
        else if (data instanceof String) {
            try {
                return Short.parseShort((String) data);
            } catch (NumberFormatException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Boolean)
            return ((((Boolean) data).booleanValue() == true) ? (short) 1 : (short) 0);
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static String getString(Object data) throws UJciException {
        if (data == null) {
            return null;
        } else if (data instanceof String) {
            return ((String) data);
        } else if (data instanceof BigDecimal) {
            return ((BigDecimal) data).toPlainString();
        } else if ((data instanceof Number)
                || (data instanceof Boolean)
                || (data instanceof Date)
                || (data instanceof Time)
                || (data instanceof CUBRIDTimestamptz)) {
            return data.toString();
        } else if (data instanceof Timestamp) {
            String form;

            if (CUBRIDTimestamp.isTimestampType((Timestamp) data)) {
                form = "yyyy-MM-dd HH:mm:ss";
            } else {
                form = "yyyy-MM-dd HH:mm:ss.SSS";
            }

            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(form);

            return f.format(data);
        } else if (data instanceof LocalDate) {
            return DATE_FORMAT.format((LocalDate) data);
        } else if (data instanceof LocalTime) {
            return TIME_FORMAT.format((LocalTime) data);
        } else if (data instanceof LocalDateTime) {
            return DATETIME_FORMAT.format((LocalDateTime) data);
        } else if (data instanceof CUBRIDOID) {
            try {
                return ((CUBRIDOID) data).getOidString();
            } catch (Exception e) {
                return "";
            }
        } else if (data instanceof byte[]) {
            return UGetTypeConvertedValue.getHexaDecimalString((byte[]) data);
        } else if ((data instanceof Blob) || (data instanceof Clob)) {
            return data.toString();
        } else if (data instanceof CUBRIDBinaryString) {
            return (((CUBRIDBinaryString) data).toString());
        }
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static Time getTime(Object data) throws UJciException {
        refuseKeptZeroDate(data);
        data = UDateTimeValue.sqlValueOf(data);
        if (data == null) return null;
        else if (data instanceof Time) return new Time(((Time) data).getTime());
        else if (data instanceof String) {
            try {
                return Time.valueOf((String) data);
            } catch (IllegalArgumentException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Timestamp) return new Time(((Timestamp) data).getTime());
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static Timestamp getTimestamp(Object data) throws UJciException {
        refuseKeptZeroDate(data);
        data = UDateTimeValue.sqlValueOf(data);
        if (data == null) return null;
        else if (data instanceof Timestamp) return new Timestamp(((Timestamp) data).getTime());
        else if (data instanceof String) {
            try {
                return Timestamp.valueOf((String) data);
            } catch (IllegalArgumentException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Date) return new Timestamp(((Date) data).getTime());
        else if (data instanceof Time) return new Timestamp(((Time) data).getTime());
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    public static Date getDate(Object data, TimeZone zone) throws UJciException {
        refuseKeptZeroDate(data);
        if (data instanceof String) {
            return dateIn((String) data, zone);
        }
        return getDate(inZone(data, zone));
    }

    public static Time getTime(Object data, TimeZone zone) throws UJciException {
        refuseKeptZeroDate(data);
        if (data instanceof String) {
            return timeIn((String) data, zone);
        }
        return getTime(inZone(data, zone));
    }

    public static Timestamp getTimestamp(Object data, TimeZone zone) throws UJciException {
        refuseKeptZeroDate(data);
        if (data instanceof String) {
            return timestampIn((String) data, zone);
        }
        return getTimestamp(inZone(data, zone));
    }

    /*
     * A zero date kept by zeroDateTimeBehavior=convertToString, which getObject and getString show as
     * text, cannot be a java.sql date either: getDate, getTime and getTimestamp give
     * ER_ILLEGAL_TIMESTAMP for it, as the default behavior does for a zero date. It is told by the
     * value as the server sent it, not by the text, so a string value of a CHAR or VARCHAR is
     * converted as before (ER_TYPE_CONVERSION when it is no date, "0000-00-00" too).
     */
    private static void refuseKeptZeroDate(Object data) throws UJciException {
        if (data instanceof UDateTimeValue && ((UDateTimeValue) data).zeroDateText() != null) {
            throw new UJciException(UErrorCode.ER_ILLEGAL_TIMESTAMP);
        }
    }

    private static Object inZone(Object data, TimeZone zone) {
        return data instanceof UDateTimeValue ? ((UDateTimeValue) data).toSqlValue(zone) : data;
    }

    /*
     * valueOf only checks the format: its value is made in the JVM default time zone, which shifts
     * a local time that does not exist there, so the fields are taken from the string.
     */
    private static Date dateIn(String s, TimeZone zone) throws UJciException {
        try {
            Date.valueOf(s);
        } catch (IllegalArgumentException e) {
            throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
        }
        String[] d = s.split("-");
        Calendar c = new GregorianCalendar(zone);
        c.set(Integer.parseInt(d[0]), Integer.parseInt(d[1]) - 1, Integer.parseInt(d[2]), 0, 0, 0);
        c.set(Calendar.MILLISECOND, 0);
        return new Date(c.getTimeInMillis());
    }

    private static Time timeIn(String s, TimeZone zone) throws UJciException {
        try {
            Time.valueOf(s);
        } catch (IllegalArgumentException e) {
            throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
        }
        String[] t = s.split(":");
        Calendar c = new GregorianCalendar(zone);
        c.set(1970, 0, 1, Integer.parseInt(t[0]), Integer.parseInt(t[1]), Integer.parseInt(t[2]));
        c.set(Calendar.MILLISECOND, 0);
        return new Time(c.getTimeInMillis());
    }

    private static Timestamp timestampIn(String s, TimeZone zone) throws UJciException {
        Timestamp parsed;
        try {
            parsed = Timestamp.valueOf(s);
        } catch (IllegalArgumentException e) {
            throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
        }
        String text = s.trim();
        int space = text.indexOf(' ');
        String[] d = text.substring(0, space).split("-");
        String[] t = text.substring(space + 1).split(":");
        int dot = t[2].indexOf('.');
        String second = dot < 0 ? t[2] : t[2].substring(0, dot);
        Calendar c = new GregorianCalendar(zone);
        c.set(
                Integer.parseInt(d[0]),
                Integer.parseInt(d[1]) - 1,
                Integer.parseInt(d[2]),
                Integer.parseInt(t[0]),
                Integer.parseInt(t[1]),
                Integer.parseInt(second));
        c.set(Calendar.MILLISECOND, 0);
        Timestamp result = new Timestamp(c.getTimeInMillis());
        result.setNanos(parsed.getNanos());
        return result;
    }

    public static CUBRIDTimestamptz getTimestamptz(Object data) throws UJciException {
        if (data == null) return null;
        else if (data instanceof CUBRIDTimestamptz)
            return new CUBRIDTimestamptz(
                    ((CUBRIDTimestamptz) data).getTime(),
                    !CUBRIDTimestamp.isTimestampType((CUBRIDTimestamp) data),
                    ((CUBRIDTimestamptz) data).getTimezone());
        else if (data instanceof String) {
            try {
                return new CUBRIDTimestamptz((String) data);
            } catch (CUBRIDException e) {
                throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
            }
        } else if (data instanceof Time)
            return new CUBRIDTimestamptz(((Time) data).getTime(), false, "");
        else if (data instanceof Timestamp)
            return new CUBRIDTimestamptz(((Timestamp) data).getTime(), false, "");
        throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
    }

    private static String getHexaDecimalString(byte[] data) {
        String stringData = "", aByteString;
        int temp = 0, halfByte;
        final short aByteSize = 256;

        for (int i = 0; i < data.length; i++) {
            if (data[i] < 0) temp = (short) data[i] + aByteSize;
            else temp = (short) data[i];
            aByteString = "";
            for (int j = 0; j < 2; j++) {
                halfByte = temp % 16;
                aByteString =
                        ((halfByte < 10)
                                        ? String.valueOf(halfByte)
                                        : ((halfByte == 10)
                                                ? "a"
                                                : ((halfByte == 11)
                                                        ? "b"
                                                        : ((halfByte == 12)
                                                                ? "c"
                                                                : ((halfByte == 13)
                                                                        ? "d"
                                                                        : ((halfByte == 14)
                                                                                ? "e"
                                                                                : "f"))))))
                                + aByteString;
                temp /= 16;
            }
            stringData += aByteString;
        }
        return stringData;
    }

    /*
     * static private String getBinaryDecimalString(int precision, byte[] data)
     * { String stringData="", aByteString=""; final short aByteSize = 256; int
     * temp;
     *
     * for(int i=0 ; i< data.length ; i++){ if (data[i] < 0) temp = (short)
     * data[i] + aByteSize; else temp = (short) data[i]; aByteString=""; for(int
     * j=0 ; j<8 ; j++){ aByteString = String.valueOf(temp%2) + aByteString;
     * temp /= 2; } stringData += aByteString; } return stringData.substring(0,
     * precision); }
     */
}
