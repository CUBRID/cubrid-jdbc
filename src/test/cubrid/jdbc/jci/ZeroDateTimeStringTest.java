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
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.ConnectionProperties;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.TimeZone;
import org.junit.Test;

/**
 * zeroDateTimeBehavior=convertToString (APIS-1143): a zero date shows as it is. getObject and
 * getString give "0000-00-00" or "0000-00-00 hh:mm:ss.f", and getDate, getTime and getTimestamp
 * keep ER_ILLEGAL_TIMESTAMP because no java.sql value can hold it, nor any java.time value. The
 * zero date is told by the value as the server sent it, so a string "0000-00-00" converts as before
 * (ER_TYPE_CONVERSION). A date collection with a zero date is an Object[] that holds the dates and
 * the text. The flag is given to the factory (ofDate, ofTimestamp, ofDatetime), so a value never
 * changes after it is made: UInputBuffer gives it for a value read on a convertToString connection.
 */
public class ZeroDateTimeStringTest {
    private static final TimeZone SEOUL = TimeZone.getTimeZone("Asia/Seoul");

    @Test
    public void zeroDateShowsAsText() {
        assertEquals("0000-00-00", UDateTimeFields.ofDate(0, 0, 0, 0, true).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0",
                UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, true).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0",
                UDateTimeFields.ofDatetime(0, 0, 0, 0, 0, 0, 0, 0, true).toSqlValue());
        assertEquals(
                "0000-00-00 12:34:56.12",
                UDateTimeFields.ofDatetime(0, 0, 0, 0, 12, 34, 56, 120, true).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0",
                UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, true).toSqlValue(SEOUL));
    }

    @Test
    public void zeroDateWithTimezoneShowsAsText() {
        assertEquals(
                "0000-00-00 00:00:00.0 Asia/Seoul KST",
                UDateTimeFields.ofDatetime(0, 0, 0, 0, 0, 0, 0, 0, true)
                        .atTimezone("Asia/Seoul KST")
                        .toSqlValue());
    }

    @Test
    public void otherValuesAreUnchanged() {
        Object rounded = UDateTimeFields.ofDate(0, 0, 0, 0, false).toSqlValue();
        assertTrue("without convertToString a zero date rounds", rounded instanceof Date);
        rounded = UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, false).toSqlValue(SEOUL);
        assertTrue("in a time zone too", rounded instanceof Timestamp);

        Object value = UDateTimeFields.ofDate(86400000L, 1970, 1, 2, true).toSqlValue();
        assertTrue("a date that is not zero stays a java.sql.Date", value instanceof Date);

        assertNull(UDateTimeFields.ofTime(0, 0, 0, 0).zeroDateText());
    }

    @Test
    public void typedGettersRefuseTheZeroDate() throws UJciException {
        UDateTimeFields date = UDateTimeFields.ofDate(0, 0, 0, 0, true);
        UDateTimeFields timestamp = UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, true);
        UDateTimeFields datetime = UDateTimeFields.ofDatetime(0, 0, 0, 0, 12, 34, 56, 0, true);
        Object[] kept = {
            date,
            timestamp,
            datetime,
            timestamp.atTimezone("Asia/Seoul KST"),
            datetime.atTimezone("UTC")
        };

        /* each of getDate, getTime and getTimestamp, with and without a time zone, each value */
        for (Object value : kept) {
            Getter[] getters = typedGetters(value);
            for (int i = 0; i < getters.length; i++) {
                expectIllegalTimestamp(value + ", getter " + i, getters[i]);
            }
        }

        /* a value that is not kept converts as before */
        assertEquals(
                "2020-01-02",
                UGetTypeConvertedValue.getDate(
                                UDateTimeFields.ofDate(
                                        Date.valueOf("2020-01-02").getTime(), 2020, 1, 2, true))
                        .toString());
        assertEquals("0000-00-00", UGetTypeConvertedValue.getString("0000-00-00"));
    }

    @Test
    public void aStringIsConvertedAsBefore() throws UJciException {
        /*
         * the zero date is told by the value, not by the text: a string converts as before, the text
         * convertToString gives too (a CHAR or VARCHAR value can hold it)
         */
        String[] texts = {
            "0000-00-00", "0000-00-00 00:00:00.0", "0000-00-00 12:34:56.5 Asia/Seoul KST"
        };
        for (String text : texts) {
            Getter[] getters = typedGetters(text);
            for (int i = 0; i < getters.length; i++) {
                expectTypeConversion(text + ", getter " + i, getters[i]);
            }
        }
        expectTypeConversion(() -> UGetTypeConvertedValue.getDate("2020-13-01"));
        assertEquals("2020-01-02", UGetTypeConvertedValue.getDate("2020-01-02").toString());

        /* the text of a value with a time zone */
        assertEquals(
                "0000-00-00 00:00:00.0 Asia/Seoul KST",
                UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, true)
                        .atTimezone("Asia/Seoul KST")
                        .zeroDateText());
        assertNull(UDateTimeFields.ofDate(0, 0, 0, 0, false).atTimezone("UTC").zeroDateText());
    }

    @Test
    public void javaTimeRefusesTheZeroDate() throws UJciException {
        UDateTimeFields date = UDateTimeFields.ofDate(0, 0, 0, 0, true);
        UDateTimeFields datetime = UDateTimeFields.ofDatetime(0, 0, 0, 0, 12, 34, 56, 0, true);
        UDateTimeFields timestamp = UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, true);

        expectIllegalTimestamp(date::toLocalDate);
        expectIllegalTimestamp(datetime::toLocalDate);
        expectIllegalTimestamp(datetime::toLocalTime);
        expectIllegalTimestamp(datetime::toLocalDateTime);
        expectIllegalTimestamp(timestamp::toLocalDateTime);
        expectIllegalTimestamp(datetime.atTimezone("Asia/Seoul KST")::toOffsetDateTime);

        /* without convertToString the zero date still rounds, and other values convert */
        assertEquals(
                "0001-01-01", UDateTimeFields.ofDate(0, 0, 0, 0, false).toLocalDate().toString());
        assertEquals(
                "1970-01-01T00:00",
                UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0, false)
                        .toLocalDateTime()
                        .toString());
        assertEquals(
                "2020-01-02", UDateTimeFields.ofDate(0, 2020, 1, 2, true).toLocalDate().toString());
        assertEquals("12:34:56", UDateTimeFields.ofTime(0, 12, 34, 56).toLocalTime().toString());
    }

    @Test
    public void dateCollectionHoldsTheZeroDate() throws UJciException {
        Date date = new Date(86400000L);
        Timestamp ts = new Timestamp(0L);

        CUBRIDArray dates = new CUBRIDArray(UUType.U_TYPE_DATE, 3);
        dates.setElement(0, date);
        dates.setElement(1, UDateTimeFields.ofDate(0, 0, 0, 0, true).toSqlValue());
        dates.setElement(2, null);
        Object[] read = (Object[]) dates.getArrayClone();
        assertArrayEquals(new Object[] {date, "0000-00-00", null}, read);
        assertNotSame("a date of the array is a copy", date, read[0]);

        CUBRIDArray timestamps = new CUBRIDArray(UUType.U_TYPE_DATETIME, 2);
        timestamps.setElement(0, "0000-00-00 00:00:00.0");
        timestamps.setElement(1, ts);
        assertArrayEquals(
                new Object[] {"0000-00-00 00:00:00.0", ts}, (Object[]) timestamps.getArrayClone());

        /* with no zero date the array keeps its type */
        CUBRIDArray plain = new CUBRIDArray(UUType.U_TYPE_DATE, 1);
        plain.setElement(0, date);
        assertTrue(plain.getArrayClone() instanceof Date[]);
    }

    @Test
    public void propertyAcceptsConvertToString() throws SQLException {
        ConnectionProperties props = new ConnectionProperties();
        props.setProperties("zeroDateTimeBehavior=convertToString");
        assertEquals(
                UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_STRING,
                props.getZeroDateTimeBehavior());
    }

    @Test
    public void aZeroDateFromTheServerIsKeptOnlyUnderConvertToString() throws Exception {
        final String keep = UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_STRING;

        /* UInputBuffer gives the flag of the connection to the factory */
        UDateTimeFields date = reply(keep, 0, 0, 0).readDate();
        assertEquals("0000-00-00", date.toSqlValue());
        expectIllegalTimestamp(() -> UGetTypeConvertedValue.getDate(date));
        assertEquals(
                "0000-00-00 00:00:00.0",
                reply(keep, 0, 0, 0, 0, 0, 0).readTimestamp(false).toSqlValue());
        assertEquals(
                "0000-00-00 12:34:56.5",
                reply(keep, 0, 0, 0, 12, 34, 56, 500).readDatetime(false).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0 Asia/Seoul KST",
                replyWithZone(keep, "Asia/Seoul KST", 0, 0, 0, 0, 0, 0)
                        .readTimestamptz(2 * 6 + "Asia/Seoul KST".length() + 1)
                        .toSqlValue());

        /* a date that is not zero, and a TIME, which has no date, are not kept */
        assertNull(reply(keep, 2020, 1, 2).readDate().zeroDateText());
        assertNull(reply(keep, 0, 0, 0).readTime().zeroDateText());

        /* the other behaviors read the zero date as before */
        UDateTimeFields rounded =
                reply(UConnection.ZERO_DATETIME_BEHAVIOR_ROUND, 0, 0, 0).readDate();
        assertNull(rounded.zeroDateText());
        assertTrue(rounded.toSqlValue() instanceof Date);
        assertNull(reply(UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_NULL, 0, 0, 0).readDate());
        UInputBuffer refused = reply(UConnection.ZERO_DATETIME_BEHAVIOR_EXCEPTION, 0, 0, 0);
        expectIllegalTimestamp(refused::readDate);
    }

    private interface Getter {
        Object get() throws UJciException;
    }

    /* getDate, getTime and getTimestamp of value, then the same with a time zone */
    private static Getter[] typedGetters(Object value) {
        return new Getter[] {
            () -> UGetTypeConvertedValue.getDate(value),
            () -> UGetTypeConvertedValue.getTime(value),
            () -> UGetTypeConvertedValue.getTimestamp(value),
            () -> UGetTypeConvertedValue.getDate(value, SEOUL),
            () -> UGetTypeConvertedValue.getTime(value, SEOUL),
            () -> UGetTypeConvertedValue.getTimestamp(value, SEOUL)
        };
    }

    private static void expectTypeConversion(Getter getter) {
        expectTypeConversion("", getter);
    }

    private static void expectTypeConversion(String what, Getter getter) {
        try {
            getter.get();
            fail(what + ": expected ER_TYPE_CONVERSION");
        } catch (UJciException e) {
            assertEquals(what, UErrorCode.ER_TYPE_CONVERSION, e.getJciError());
        }
    }

    private static void expectIllegalTimestamp(Getter getter) {
        expectIllegalTimestamp("", getter);
    }

    private static void expectIllegalTimestamp(String what, Getter getter) {
        try {
            getter.get();
            fail(what + ": expected ER_ILLEGAL_TIMESTAMP");
        } catch (UJciException e) {
            assertEquals(what, UErrorCode.ER_ILLEGAL_TIMESTAMP, e.getJciError());
        }
    }

    /* A reply of a connection with the zeroDateTimeBehavior given, whose body holds the shorts. */
    private static UInputBuffer reply(String behavior, int... shorts)
            throws IOException, UJciException, SQLException {
        return replyWithZone(behavior, null, shorts);
    }

    /* The same, with the time zone text and its NUL after the shorts, as a TZ value is sent. */
    private static UInputBuffer replyWithZone(String behavior, String zone, int... shorts)
            throws IOException, UJciException, SQLException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        out.writeInt(0); /* the result code */
        for (int s : shorts) {
            out.writeShort(s);
        }
        if (zone != null) {
            out.write(zone.getBytes(StandardCharsets.US_ASCII));
            out.writeByte(0);
        }

        ByteArrayOutputStream message = new ByteArrayOutputStream();
        DataOutputStream header = new DataOutputStream(message);
        header.writeInt(body.size());
        header.write(new byte[4]);
        header.write(body.toByteArray());

        UTimedDataInputStream input =
                new UTimedDataInputStream(
                        new ByteArrayInputStream(message.toByteArray()), "localhost", 0);
        return new UInputBuffer(input, new NoSocket(behavior));
    }

    /** A connection with nothing behind it: the reply is read from memory. */
    private static final class NoSocket extends UConnection {

        private NoSocket(String zeroDateTimeBehavior) throws SQLException {
            errorHandler = new UError(this);
            connectionProperties.setProperties("zeroDateTimeBehavior=" + zeroDateTimeBehavior);
        }

        @Override
        public int getPrepStmtCacheSize() {
            return 0;
        }

        public void endTransaction(final boolean type) {}

        protected void closeInternal() {}

        public void setAutoCommit(final boolean autoCommit) {}

        public boolean getAutoCommit() {
            return true;
        }
    }
}
