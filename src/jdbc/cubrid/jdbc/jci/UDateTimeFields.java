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

package cubrid.jdbc.jci;

import cubrid.sql.CUBRIDTimestamp;
import java.sql.Date;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * A date or time value as the server sent it, or as a bound value will be sent, holding both the
 * calendar fields and an epoch.
 *
 * <p>The wire carries year, month, day, hour, minute and second with no time zone. Rebuilding those
 * fields from an epoch applies the JVM default time zone a second time, which shifts values that do
 * not exist in that zone, so the fields are kept as they arrived and the java.time getters read
 * them directly. The epoch is kept as well because the java.sql getters answer with it and have to
 * keep their old behaviour.
 */
final class UDateTimeFields implements UDateTimeValue {
    private static final int NANOS_PER_MILLI = 1000000;
    static final LocalDate TIME_BASE_DATE = LocalDate.of(1970, 1, 1);
    private static final LocalDateTime ROUNDED_DATETIME = LocalDateTime.of(1, 1, 1, 0, 0, 0);
    private static final LocalDateTime ROUNDED_TIMESTAMP = LocalDateTime.of(1970, 1, 1, 0, 0, 0);
    private static final String ZERO_DATE_TEXT = "0000-00-00";

    private final byte type;
    private final long epoch;
    private final int year;
    private final int month;
    private final int day;
    private final int hour;
    private final int minute;
    private final int second;
    private final int millisecond;
    /* zeroDateTimeBehavior=convertToString: a zero date shows as it is, not as the rounded value */
    private final boolean keepsZeroDate;

    private UDateTimeFields(
            byte type,
            long epoch,
            int year,
            int month,
            int day,
            int hour,
            int minute,
            int second,
            int millisecond,
            boolean keepsZeroDate) {
        this.type = type;
        this.epoch = epoch;
        this.year = year;
        this.month = month;
        this.day = day;
        this.hour = hour;
        this.minute = minute;
        this.second = second;
        this.millisecond = millisecond;
        this.keepsZeroDate = keepsZeroDate;
    }

    static UDateTimeFields ofDate(long epoch, int year, int month, int day, boolean keepsZeroDate) {
        return new UDateTimeFields(
                UUType.U_TYPE_DATE, epoch, year, month, day, 0, 0, 0, 0, keepsZeroDate);
    }

    static UDateTimeFields ofTime(long epoch, int hour, int minute, int second) {
        return new UDateTimeFields(
                UUType.U_TYPE_TIME, epoch, 0, 0, 0, hour, minute, second, 0, false);
    }

    static UDateTimeFields ofTimestamp(
            long epoch,
            int year,
            int month,
            int day,
            int hour,
            int minute,
            int second,
            boolean keepsZeroDate) {
        return new UDateTimeFields(
                UUType.U_TYPE_TIMESTAMP,
                epoch,
                year,
                month,
                day,
                hour,
                minute,
                second,
                0,
                keepsZeroDate);
    }

    static UDateTimeFields ofDatetime(
            long epoch,
            int year,
            int month,
            int day,
            int hour,
            int minute,
            int second,
            int millisecond,
            boolean keepsZeroDate) {
        return new UDateTimeFields(
                UUType.U_TYPE_DATETIME,
                epoch,
                year,
                month,
                day,
                hour,
                minute,
                second,
                millisecond,
                keepsZeroDate);
    }

    /*
     * The factories as they were before the zero date flag: a value that does not keep its zero
     * date, as every value but one read on a convertToString connection. The JDBC tests of
     * cubrid-testcases-private call them from this package, so they stay.
     */
    static UDateTimeFields ofDate(long epoch, int year, int month, int day) {
        return ofDate(epoch, year, month, day, false);
    }

    static UDateTimeFields ofTimestamp(
            long epoch, int year, int month, int day, int hour, int minute, int second) {
        return ofTimestamp(epoch, year, month, day, hour, minute, second, false);
    }

    static UDateTimeFields ofDatetime(
            long epoch,
            int year,
            int month,
            int day,
            int hour,
            int minute,
            int second,
            int millisecond) {
        return ofDatetime(epoch, year, month, day, hour, minute, second, millisecond, false);
    }

    static UDateTimeFields of(java.util.Date value, byte type, TimeZone zone) {
        Calendar c = new GregorianCalendar(zone);
        c.setTime(value);
        long epoch = value.getTime();
        int year = c.get(Calendar.YEAR);
        int month = c.get(Calendar.MONTH) + 1;
        int day = c.get(Calendar.DAY_OF_MONTH);
        int hour = c.get(Calendar.HOUR_OF_DAY);
        int minute = c.get(Calendar.MINUTE);
        int second = c.get(Calendar.SECOND);
        switch (type) {
            case UUType.U_TYPE_DATE:
                return ofDate(epoch, year, month, day, false);
            case UUType.U_TYPE_TIME:
                return ofTime(epoch, hour, minute, second);
            case UUType.U_TYPE_TIMESTAMP:
                return ofTimestamp(epoch, year, month, day, hour, minute, second, false);
            default:
                return ofDatetime(
                        epoch,
                        year,
                        month,
                        day,
                        hour,
                        minute,
                        second,
                        c.get(Calendar.MILLISECOND),
                        false);
        }
    }

    UDateTimeTzFields atTimezone(String timezone) {
        return new UDateTimeTzFields(this, timezone);
    }

    private boolean hasDate() {
        return type != UUType.U_TYPE_TIME;
    }

    private boolean hasTime() {
        return type != UUType.U_TYPE_DATE;
    }

    private boolean isZeroDate() {
        return hasDate() && year == 0 && month == 0 && day == 0;
    }

    /*
     * The zero date as text, in the form Timestamp.toString() and Date.toString() give a value:
     * "0000-00-00" for a DATE, "0000-00-00 hh:mm:ss.f" for a TIMESTAMP or a DATETIME (a value with
     * a time zone adds " " and the zone, UDateTimeTzFields). Null when this is no zero date kept by
     * convertToString.
     */
    @Override
    public String zeroDateText() {
        if (!keepsZeroDate || !isZeroDate()) {
            return null;
        }
        if (type == UUType.U_TYPE_DATE) {
            return ZERO_DATE_TEXT;
        }
        String fraction = "0";
        if (millisecond != 0) {
            fraction = String.format(Locale.ROOT, "%03d", millisecond).replaceAll("0+$", "");
        }
        return String.format(
                Locale.ROOT,
                "%s %02d:%02d:%02d.%s",
                ZERO_DATE_TEXT,
                hour,
                minute,
                second,
                fraction);
    }

    @Override
    public Object toSqlValue() {
        String zero = zeroDateText();
        if (zero != null) {
            return zero;
        }
        switch (type) {
            case UUType.U_TYPE_DATE:
                return new Date(epoch);
            case UUType.U_TYPE_TIME:
                return new Time(epoch);
            case UUType.U_TYPE_TIMESTAMP:
                return new CUBRIDTimestamp(epoch, CUBRIDTimestamp.TIMESTAMP);
            default:
                return new CUBRIDTimestamp(epoch, CUBRIDTimestamp.DATETIME);
        }
    }

    @Override
    public Object toSqlValue(TimeZone zone) {
        String zero = zeroDateText();
        if (zero != null) {
            return zero;
        }
        return new UDateTimeFields(
                        type,
                        epochIn(zone),
                        year,
                        month,
                        day,
                        hour,
                        minute,
                        second,
                        millisecond,
                        false)
                .toSqlValue();
    }

    /* The epoch UInputBuffer computes from the fields, but in zone. */
    private long epochIn(TimeZone zone) {
        if (type == UUType.U_TYPE_TIMESTAMP && isZeroDate()) {
            return 0;
        }
        Calendar c = new GregorianCalendar(zone);
        if (isZeroDate()) {
            c.set(0, 0, 1, 0, 0, 0);
        } else if (hasDate()) {
            c.set(year, month - 1, day, hour, minute, second);
        } else {
            c.set(1970, 0, 1, hour, minute, second);
        }
        c.set(Calendar.MILLISECOND, millisecond);
        return c.getTimeInMillis();
    }

    int[] wireFields() {
        return new int[] {year, month, day, hour, minute, second, millisecond};
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof UDateTimeFields)) {
            return false;
        }
        UDateTimeFields other = (UDateTimeFields) o;
        return type == other.type && Arrays.equals(wireFields(), other.wireFields());
    }

    @Override
    public int hashCode() {
        return 31 * type + Arrays.hashCode(wireFields());
    }

    @Override
    public String toString() {
        switch (type) {
            case UUType.U_TYPE_DATE:
                return String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day);
            case UUType.U_TYPE_TIME:
                return String.format(Locale.ROOT, "%02d:%02d:%02d", hour, minute, second);
            case UUType.U_TYPE_TIMESTAMP:
                return String.format(
                        Locale.ROOT,
                        "%04d-%02d-%02d %02d:%02d:%02d",
                        year,
                        month,
                        day,
                        hour,
                        minute,
                        second);
            default:
                return String.format(
                        Locale.ROOT,
                        "%04d-%02d-%02d %02d:%02d:%02d.%03d",
                        year,
                        month,
                        day,
                        hour,
                        minute,
                        second,
                        millisecond);
        }
    }

    private LocalDateTime roundedZeroDate() {
        return type == UUType.U_TYPE_TIMESTAMP ? ROUNDED_TIMESTAMP : ROUNDED_DATETIME;
    }

    /*
     * A zero date kept by convertToString has no java.time value either: it is refused, as getDate,
     * getTime and getTimestamp refuse it, instead of giving the rounded value of a stored date that
     * the application asked not to round.
     */
    private void refuseKeptZeroDate() throws UJciException {
        if (keepsZeroDate && isZeroDate()) {
            throw new UJciException(UErrorCode.ER_ILLEGAL_TIMESTAMP);
        }
    }

    LocalDate toLocalDate() throws UJciException {
        if (!hasDate()) {
            throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
        }
        refuseKeptZeroDate();
        return isZeroDate() ? roundedZeroDate().toLocalDate() : LocalDate.of(year, month, day);
    }

    LocalTime toLocalTime() throws UJciException {
        if (!hasTime()) {
            throw new UJciException(UErrorCode.ER_TYPE_CONVERSION);
        }
        refuseKeptZeroDate();
        return isZeroDate()
                ? roundedZeroDate().toLocalTime()
                : LocalTime.of(hour, minute, second, millisecond * NANOS_PER_MILLI);
    }

    LocalDateTime toLocalDateTime() throws UJciException {
        if (!hasDate()) {
            return LocalDateTime.of(TIME_BASE_DATE, toLocalTime());
        }
        refuseKeptZeroDate();
        if (isZeroDate()) {
            return roundedZeroDate();
        }
        return LocalDateTime.of(
                year, month, day, hour, minute, second, millisecond * NANOS_PER_MILLI);
    }
}
