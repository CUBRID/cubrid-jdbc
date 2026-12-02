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
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.TimeZone;
import org.junit.Test;

/**
 * zeroDateTimeBehavior=convertToString (APIS-1143): a zero date shows as it is. getObject and
 * getString give "0000-00-00" or "0000-00-00 hh:mm:ss.f", and getDate, getTime and getTimestamp
 * keep ER_ILLEGAL_TIMESTAMP because no java.sql value can hold it, nor any java.time value. A DATE
 * or TIMESTAMP collection with a zero date is an Object[] that holds the dates and the text.
 */
public class ZeroDateTimeStringTest {
    private static final TimeZone SEOUL = TimeZone.getTimeZone("Asia/Seoul");

    private static UDateTimeFields kept(UDateTimeFields f) {
        f.keepZeroDate();
        return f;
    }

    @Test
    public void zeroDateShowsAsText() {
        assertEquals("0000-00-00", kept(UDateTimeFields.ofDate(0, 0, 0, 0)).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0",
                kept(UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0)).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0",
                kept(UDateTimeFields.ofDatetime(0, 0, 0, 0, 0, 0, 0, 0)).toSqlValue());
        assertEquals(
                "0000-00-00 12:34:56.12",
                kept(UDateTimeFields.ofDatetime(0, 0, 0, 0, 12, 34, 56, 120)).toSqlValue());
        assertEquals(
                "0000-00-00 00:00:00.0",
                kept(UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0)).toSqlValue(SEOUL));
    }

    @Test
    public void zeroDateWithTimezoneShowsAsText() {
        assertEquals(
                "0000-00-00 00:00:00.0 Asia/Seoul KST",
                kept(UDateTimeFields.ofDatetime(0, 0, 0, 0, 0, 0, 0, 0))
                        .atTimezone("Asia/Seoul KST")
                        .toSqlValue());
    }

    @Test
    public void otherValuesAreUnchanged() {
        Object rounded = UDateTimeFields.ofDate(0, 0, 0, 0).toSqlValue();
        assertTrue("without convertToString a zero date rounds", rounded instanceof Date);

        Object value = kept(UDateTimeFields.ofDate(86400000L, 1970, 1, 2)).toSqlValue();
        assertTrue("a date that is not zero stays a java.sql.Date", value instanceof Date);

        assertNull(kept(UDateTimeFields.ofTime(0, 0, 0, 0)).zeroDateText());
    }

    @Test
    public void typedGettersRefuseTheZeroDate() throws UJciException {
        expectIllegalTimestamp(() -> UGetTypeConvertedValue.getDate("0000-00-00"));
        expectIllegalTimestamp(() -> UGetTypeConvertedValue.getTimestamp("0000-00-00 00:00:00.0"));
        expectIllegalTimestamp(() -> UGetTypeConvertedValue.getTime("0000-00-00 00:00:00.0"));
        expectIllegalTimestamp(
                () -> UGetTypeConvertedValue.getTimestamp("0000-00-00 00:00:00.0", SEOUL));
        expectIllegalTimestamp(
                () -> UGetTypeConvertedValue.getTimestamp("0000-00-00 00:00:00.0 Asia/Seoul KST"));

        assertEquals("2020-01-02", UGetTypeConvertedValue.getDate("2020-01-02").toString());
        assertEquals("0000-00-00", UGetTypeConvertedValue.getString("0000-00-00"));
    }

    @Test
    public void javaTimeRefusesTheZeroDate() throws UJciException {
        UDateTimeFields date = kept(UDateTimeFields.ofDate(0, 0, 0, 0));
        UDateTimeFields datetime = kept(UDateTimeFields.ofDatetime(0, 0, 0, 0, 12, 34, 56, 0));
        UDateTimeFields timestamp = kept(UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0));

        expectIllegalTimestamp(date::toLocalDate);
        expectIllegalTimestamp(datetime::toLocalDate);
        expectIllegalTimestamp(datetime::toLocalTime);
        expectIllegalTimestamp(datetime::toLocalDateTime);
        expectIllegalTimestamp(timestamp::toLocalDateTime);
        expectIllegalTimestamp(datetime.atTimezone("Asia/Seoul KST")::toOffsetDateTime);

        /* without convertToString the zero date still rounds, and other values convert */
        assertEquals("0001-01-01", UDateTimeFields.ofDate(0, 0, 0, 0).toLocalDate().toString());
        assertEquals(
                "1970-01-01T00:00",
                UDateTimeFields.ofTimestamp(0, 0, 0, 0, 0, 0, 0).toLocalDateTime().toString());
        assertEquals(
                "2020-01-02", kept(UDateTimeFields.ofDate(0, 2020, 1, 2)).toLocalDate().toString());
        assertEquals(
                "12:34:56", kept(UDateTimeFields.ofTime(0, 12, 34, 56)).toLocalTime().toString());
    }

    @Test
    public void dateCollectionHoldsTheZeroDate() throws UJciException {
        Date date = new Date(86400000L);
        Timestamp ts = new Timestamp(0L);

        CUBRIDArray dates = new CUBRIDArray(UUType.U_TYPE_DATE, 3);
        dates.setElement(0, date);
        dates.setElement(1, kept(UDateTimeFields.ofDate(0, 0, 0, 0)).toSqlValue());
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

    private interface Getter {
        Object get() throws UJciException;
    }

    private static void expectIllegalTimestamp(Getter getter) {
        try {
            getter.get();
            fail("expected ER_ILLEGAL_TIMESTAMP");
        } catch (UJciException e) {
            assertEquals(UErrorCode.ER_ILLEGAL_TIMESTAMP, e.getJciError());
        }
    }
}
