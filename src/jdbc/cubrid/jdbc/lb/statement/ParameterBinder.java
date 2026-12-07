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

package cubrid.jdbc.lb.statement;

import cubrid.jdbc.driver.CUBRIDCallableStatement;
import cubrid.jdbc.driver.CUBRIDPreparedStatement;
import cubrid.jdbc.lb.LbExceptions;
import cubrid.jdbc.lb.LoadBalanceConnection;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.CharArrayReader;
import java.io.CharArrayWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.Locale;

/**
 * Stores parameter setter calls and replays them to a target {@link PreparedStatement}.
 *
 * <p>Common JDBC setters dispatch through {@link PreparedStatement}; the CUBRID-only setters cast
 * the target to {@link CUBRIDPreparedStatement}, which every physical statement is.
 *
 * <p>Replay is what lets one logical PreparedStatement move between physical connections: the
 * parameters bound before a route change or a failover rebind are re-applied to the new physical
 * statement.
 *
 * <p>A CallableStatement value set by parameter name is kept by that name and bound by name again:
 * core asks the server for the names and resolves them on each physical statement, so LB never
 * learns the position.
 */
final class ParameterBinder {
    /** Supplies the physical statement a new value is bound to before it is recorded. */
    interface BindCheck {
        PreparedStatement statement() throws SQLException;
    }

    private final OperationList operations = new OperationList();

    // null for a batch row snapshot, which is never set again.
    private final BindCheck bindCheck;

    // The statement's monitor, which its runs hold while they replay these values: a value set
    // meanwhile waits for the run, as core's setter does (r9 m13). This binder for a snapshot.
    private final Object statement;

    ParameterBinder() {
        this(null, null);
    }

    ParameterBinder(final BindCheck bindCheck, final Object statement) {
        this.bindCheck = bindCheck;
        this.statement = statement == null ? this : statement;
    }

    void recordSetNull(final int parameterIndex, final int sqlType) throws SQLException {
        add(new SetNullOp(parameterIndex, sqlType));
    }

    void recordSetNull(final String parameterName, final int sqlType) throws SQLException {
        add(new SetNullOp(0, sqlType).named(parameterName));
    }

    void recordSetNull(final int parameterIndex, final int sqlType, final String typeName)
            throws SQLException {
        add(new SetNullTypeNameOp(parameterIndex, sqlType, typeName));
    }

    void recordSetNull(final String parameterName, final int sqlType, final String typeName)
            throws SQLException {
        add(new SetNullTypeNameOp(0, sqlType, typeName).named(parameterName));
    }

    void recordSetString(final int parameterIndex, final String value) throws SQLException {
        add(new SetStringOp(parameterIndex, value));
    }

    void recordSetString(final String parameterName, final String value) throws SQLException {
        add(new SetStringOp(0, value).named(parameterName));
    }

    void recordSetInt(final int parameterIndex, final int value) throws SQLException {
        add(new SetIntOp(parameterIndex, value));
    }

    void recordSetInt(final String parameterName, final int value) throws SQLException {
        add(new SetIntOp(0, value).named(parameterName));
    }

    void recordSetLong(final int parameterIndex, final long value) throws SQLException {
        add(new SetLongOp(parameterIndex, value));
    }

    void recordSetLong(final String parameterName, final long value) throws SQLException {
        add(new SetLongOp(0, value).named(parameterName));
    }

    void recordSetByte(final int parameterIndex, final byte value) throws SQLException {
        add(new SetByteOp(parameterIndex, value));
    }

    void recordSetByte(final String parameterName, final byte value) throws SQLException {
        add(new SetByteOp(0, value).named(parameterName));
    }

    void recordSetShort(final int parameterIndex, final short value) throws SQLException {
        add(new SetShortOp(parameterIndex, value));
    }

    void recordSetShort(final String parameterName, final short value) throws SQLException {
        add(new SetShortOp(0, value).named(parameterName));
    }

    void recordSetDouble(final int parameterIndex, final double value) throws SQLException {
        add(new SetDoubleOp(parameterIndex, value));
    }

    void recordSetDouble(final String parameterName, final double value) throws SQLException {
        add(new SetDoubleOp(0, value).named(parameterName));
    }

    void recordSetFloat(final int parameterIndex, final float value) throws SQLException {
        add(new SetFloatOp(parameterIndex, value));
    }

    void recordSetFloat(final String parameterName, final float value) throws SQLException {
        add(new SetFloatOp(0, value).named(parameterName));
    }

    void recordSetBoolean(final int parameterIndex, final boolean value) throws SQLException {
        add(new SetBooleanOp(parameterIndex, value));
    }

    void recordSetBoolean(final String parameterName, final boolean value) throws SQLException {
        add(new SetBooleanOp(0, value).named(parameterName));
    }

    void recordSetDate(final int parameterIndex, final Date value) throws SQLException {
        add(new SetDateOp(parameterIndex, value));
    }

    void recordSetDate(final String parameterName, final Date value) throws SQLException {
        add(new SetDateOp(0, value).named(parameterName));
    }

    /**
     * Core converts the value in the calendar's zone when it is set (a plain setter keeps the
     * reference), so the calendar forms record copies of both.
     */
    void recordSetDate(final int parameterIndex, final Date value, final Calendar cal)
            throws SQLException {
        add(
                value == null || cal == null
                        ? new SetDateCalOp(parameterIndex, value, cal)
                        : new SetDateCalOp(
                                parameterIndex, (Date) value.clone(), (Calendar) cal.clone()));
    }

    void recordSetDate(final String parameterName, final Date value, final Calendar cal)
            throws SQLException {
        add(
                (value == null || cal == null
                                ? new SetDateCalOp(0, value, cal)
                                : new SetDateCalOp(0, (Date) value.clone(), (Calendar) cal.clone()))
                        .named(parameterName));
    }

    void recordSetTime(final int parameterIndex, final Time value) throws SQLException {
        add(new SetTimeOp(parameterIndex, value));
    }

    void recordSetTime(final String parameterName, final Time value) throws SQLException {
        add(new SetTimeOp(0, value).named(parameterName));
    }

    void recordSetTime(final int parameterIndex, final Time value, final Calendar cal)
            throws SQLException {
        add(
                value == null || cal == null
                        ? new SetTimeCalOp(parameterIndex, value, cal)
                        : new SetTimeCalOp(
                                parameterIndex, (Time) value.clone(), (Calendar) cal.clone()));
    }

    void recordSetTime(final String parameterName, final Time value, final Calendar cal)
            throws SQLException {
        add(
                (value == null || cal == null
                                ? new SetTimeCalOp(0, value, cal)
                                : new SetTimeCalOp(0, (Time) value.clone(), (Calendar) cal.clone()))
                        .named(parameterName));
    }

    void recordSetTimestamp(final int parameterIndex, final Timestamp value) throws SQLException {
        add(new SetTimestampOp(parameterIndex, value));
    }

    void recordSetTimestamp(final String parameterName, final Timestamp value) throws SQLException {
        add(new SetTimestampOp(0, value).named(parameterName));
    }

    /** Core binds a {@code CUBRIDTimestamptz} as it is, ignoring the calendar. */
    void recordSetTimestamp(final int parameterIndex, final Timestamp value, final Calendar cal)
            throws SQLException {
        add(
                value == null || cal == null || value instanceof cubrid.sql.CUBRIDTimestamptz
                        ? new SetTimestampCalOp(parameterIndex, value, cal)
                        : new SetTimestampCalOp(
                                parameterIndex, (Timestamp) value.clone(), (Calendar) cal.clone()));
    }

    void recordSetTimestamp(final String parameterName, final Timestamp value, final Calendar cal)
            throws SQLException {
        add(
                (value == null || cal == null || value instanceof cubrid.sql.CUBRIDTimestamptz
                                ? new SetTimestampCalOp(0, value, cal)
                                : new SetTimestampCalOp(
                                        0, (Timestamp) value.clone(), (Calendar) cal.clone()))
                        .named(parameterName));
    }

    void recordSetBigDecimal(final int parameterIndex, final BigDecimal value) throws SQLException {
        add(new SetBigDecimalOp(parameterIndex, value));
    }

    void recordSetBigDecimal(final String parameterName, final BigDecimal value)
            throws SQLException {
        add(new SetBigDecimalOp(0, value).named(parameterName));
    }

    void recordSetBytes(final int parameterIndex, final byte[] value) throws SQLException {
        add(new SetBytesOp(parameterIndex, snapshot(value)));
    }

    void recordSetBytes(final String parameterName, final byte[] value) throws SQLException {
        add(new SetBytesOp(0, snapshot(value)).named(parameterName));
    }

    void recordSetCharacterStream(final int parameterIndex, final Reader reader, final int length)
            throws SQLException {
        add(
                new SetCharacterStreamLenIntOp(
                        parameterIndex,
                        reader == null ? null : materialize(reader, length),
                        length));
    }

    void recordSetCharacterStream(final String parameterName, final Reader reader, final int length)
            throws SQLException {
        add(
                new SetCharacterStreamLenIntOp(
                                0, reader == null ? null : materialize(reader, length), length)
                        .named(parameterName));
    }

    void recordSetBinaryStream(
            final int parameterIndex, final InputStream inputStream, final int length)
            throws SQLException {
        add(
                new SetBinaryStreamLenIntOp(
                        parameterIndex,
                        inputStream == null ? null : materialize(inputStream, length),
                        length));
    }

    void recordSetBinaryStream(
            final String parameterName, final InputStream inputStream, final int length)
            throws SQLException {
        add(
                new SetBinaryStreamLenIntOp(
                                0,
                                inputStream == null ? null : materialize(inputStream, length),
                                length)
                        .named(parameterName));
    }

    void recordSetAsciiStream(
            final int parameterIndex, final InputStream inputStream, final int length)
            throws SQLException {
        add(
                new SetAsciiStreamLenIntOp(
                        parameterIndex,
                        inputStream == null ? null : materialize(inputStream, length),
                        length));
    }

    void recordSetAsciiStream(
            final String parameterName, final InputStream inputStream, final int length)
            throws SQLException {
        add(
                new SetAsciiStreamLenIntOp(
                                0,
                                inputStream == null ? null : materialize(inputStream, length),
                                length)
                        .named(parameterName));
    }

    void recordSetBlob(final int parameterIndex, final Blob value) throws SQLException {
        add(new SetBlobObjOp(parameterIndex, value));
    }

    void recordSetBlob(final String parameterName, final Blob value) throws SQLException {
        add(new SetBlobObjOp(0, value).named(parameterName));
    }

    /**
     * A LOB made from a stream and bound by name. Core reads the stream to its end, or to {@code
     * length}, into a LOB it makes on the connection, and binds that LOB by position; LB has no
     * position, so it keeps what core would read and gives core a stream of it on every statement
     * it binds, where core makes the LOB again. The whole value is held in memory.
     *
     * @param length the byte count to read, {@code null} for to the end
     */
    void recordSetBlob(final String parameterName, final InputStream inputStream, final Long length)
            throws SQLException {
        add(
                new SetBlobStreamOp(
                                inputStream == null ? null : readToLob(inputStream, length), length)
                        .named(parameterName));
    }

    void recordSetClob(final int parameterIndex, final Clob value) throws SQLException {
        add(new SetClobObjOp(parameterIndex, value));
    }

    void recordSetClob(final String parameterName, final Clob value) throws SQLException {
        add(new SetClobObjOp(0, value).named(parameterName));
    }

    /** The {@link #recordSetBlob(String, InputStream, Long)} counterpart for character data. */
    void recordSetClob(final String parameterName, final Reader reader, final Long length)
            throws SQLException {
        add(
                new SetClobReaderOp(reader == null ? null : readToLob(reader, length), length)
                        .named(parameterName));
    }

    /**
     * Core binds the caller's own array and changes it in place under {@code
     * oracleStyleEmptyString}, so the caller's value goes to the prepared statement; the copy kept
     * for replay is taken after. The same in every form below and in {@code setCollection}.
     */
    void recordSetObject(final int parameterIndex, final Object value) throws SQLException {
        synchronized (statement) {
            bindToCheck(new SetObjectOp(parameterIndex, value));
            operations.add(new SetObjectOp(parameterIndex, snapshot(value)));
        }
    }

    void recordSetObject(final String parameterName, final Object value) throws SQLException {
        synchronized (statement) {
            bindToCheck(new SetObjectOp(0, value).named(parameterName));
            operations.add(new SetObjectOp(0, snapshot(value)).named(parameterName));
        }
    }

    void recordSetObject(final int parameterIndex, final Object value, final int targetSqlType)
            throws SQLException {
        synchronized (statement) {
            bindToCheck(new SetObjectTypeOp(parameterIndex, value, targetSqlType));
            operations.add(new SetObjectTypeOp(parameterIndex, snapshot(value), targetSqlType));
        }
    }

    void recordSetObject(final String parameterName, final Object value, final int targetSqlType)
            throws SQLException {
        synchronized (statement) {
            bindToCheck(new SetObjectTypeOp(0, value, targetSqlType).named(parameterName));
            operations.add(
                    new SetObjectTypeOp(0, snapshot(value), targetSqlType).named(parameterName));
        }
    }

    void recordSetObject(
            final int parameterIndex,
            final Object value,
            final int targetSqlType,
            final int scaleOrLength)
            throws SQLException {
        synchronized (statement) {
            bindToCheck(
                    new SetObjectTypeScaleOp(parameterIndex, value, targetSqlType, scaleOrLength));
            final Object recorded =
                    value instanceof Number
                                    && (targetSqlType == Types.NUMERIC
                                            || targetSqlType == Types.DECIMAL)
                            ? new BigDecimal(value.toString())
                            : snapshot(value);
            operations.add(
                    new SetObjectTypeScaleOp(
                            parameterIndex, recorded, targetSqlType, scaleOrLength));
        }
    }

    void recordSetObject(
            final String parameterName,
            final Object value,
            final int targetSqlType,
            final int scaleOrLength)
            throws SQLException {
        synchronized (statement) {
            bindToCheck(
                    new SetObjectTypeScaleOp(0, value, targetSqlType, scaleOrLength)
                            .named(parameterName));
            final Object recorded =
                    value instanceof Number
                                    && (targetSqlType == Types.NUMERIC
                                            || targetSqlType == Types.DECIMAL)
                            ? new BigDecimal(value.toString())
                            : snapshot(value);
            operations.add(
                    new SetObjectTypeScaleOp(0, recorded, targetSqlType, scaleOrLength)
                            .named(parameterName));
        }
    }

    void recordSetOID(final int parameterIndex, final cubrid.sql.CUBRIDOID value)
            throws SQLException {
        add(new SetOidOp(parameterIndex, value));
    }

    void recordSetCollection(final int parameterIndex, final Object[] value) throws SQLException {
        synchronized (statement) {
            bindToCheck(new SetCollectionOp(parameterIndex, value));
            operations.add(new SetCollectionOp(parameterIndex, snapshot(value)));
        }
    }

    void recordSetTimestamptz(final int parameterIndex, final cubrid.sql.CUBRIDTimestamptz value)
            throws SQLException {
        add(new SetTimestamptzOp(parameterIndex, value));
    }

    void recordSetTimestamptz(final String parameterName, final cubrid.sql.CUBRIDTimestamptz value)
            throws SQLException {
        add(new SetTimestamptzOp(0, value).named(parameterName));
    }

    void recordSetTimestamptz(
            final int parameterIndex, final cubrid.sql.CUBRIDTimestamptz value, final Calendar cal)
            throws SQLException {
        add(new SetTimestamptzCalOp(parameterIndex, value, cal));
    }

    void recordSetTimestamptz(
            final String parameterName,
            final cubrid.sql.CUBRIDTimestamptz value,
            final Calendar cal)
            throws SQLException {
        add(new SetTimestamptzCalOp(0, value, cal).named(parameterName));
    }

    /**
     * A CallableStatement's OUT registration, made on the physical statement and kept as the values
     * are: a statement prepared again after its leg was replaced is registered again.
     */
    void recordRegisterOutParameter(final int parameterIndex, final int sqlType)
            throws SQLException {
        add(new RegisterOutOp(parameterIndex, sqlType, null, null));
    }

    void recordRegisterOutParameter(final int parameterIndex, final int sqlType, final int scale)
            throws SQLException {
        add(new RegisterOutOp(parameterIndex, sqlType, Integer.valueOf(scale), null));
    }

    void recordRegisterOutParameter(
            final int parameterIndex, final int sqlType, final String typeName)
            throws SQLException {
        add(new RegisterOutOp(parameterIndex, sqlType, null, typeName));
    }

    void recordRegisterOutParameter(final String parameterName, final int sqlType)
            throws SQLException {
        add(new RegisterOutOp(0, sqlType, null, null).named(parameterName));
    }

    void recordRegisterOutParameter(final String parameterName, final int sqlType, final int scale)
            throws SQLException {
        add(new RegisterOutOp(0, sqlType, Integer.valueOf(scale), null).named(parameterName));
    }

    void recordRegisterOutParameter(
            final String parameterName, final int sqlType, final String typeName)
            throws SQLException {
        add(new RegisterOutOp(0, sqlType, null, typeName).named(parameterName));
    }

    /**
     * Core binds inside the setter, so a value it cannot bind fails there and the previous value
     * stays. Binding to the prepared physical statement first gives that exception at that call;
     * without one, the value fails only when it is replayed.
     */
    private void add(final ParameterOperation operation) throws SQLException {
        synchronized (statement) {
            bindToCheck(operation);
            operations.add(operation);
        }
    }

    private void bindToCheck(final ParameterOperation operation) throws SQLException {
        final PreparedStatement target = bindCheck == null ? null : bindCheck.statement();
        if (target != null) {
            operation.apply(target);
        }
    }

    /* ===== snapshots: match what core captures at set time =====*/

    /**
     * Copies a mutable parameter value at set time, for the types core copies.
     *
     * <p>LB keeps each {@code setXxx} as an operation and replays it at execute time, which is what
     * lets a failed execution retry on another leg. Core binds into the socket statement inside
     * {@code setXxx}. The difference is observable only where core copies or converts the value at
     * set time:
     *
     * <ul>
     *   <li>{@code byte[]} - {@code UStatement.bind(int, byte[])} does {@code value.clone()}.
     *   <li>a collection array - {@code CUBRIDArray} shallow-clones the {@code Object[]} it is
     *       given.
     *   <li>the calendar forms of {@code setDate}/{@code setTime}/{@code setTimestamp} - converted
     *       in the calendar's zone.
     *   <li>a {@code Number} set as NUMERIC or DECIMAL - bound as a {@code BigDecimal} of its
     *       value.
     * </ul>
     *
     * <p>Everything else (a plain {@code Date}, {@code Time}, {@code Timestamp}, any object) core
     * stores by reference and serializes at execute time, so mutating one after the setter changes
     * what core sends too. Snapshotting those in LB would create a divergence rather than fix one.
     *
     * @param value the array the caller handed in, may be null
     * @return an independent copy, or null
     */
    private static byte[] snapshot(final byte[] value) {
        return value == null ? null : (byte[]) value.clone();
    }

    /**
     * Shallow, matching {@code CUBRIDArray}'s own clone: the caller can no longer swap elements
     * after the call, and an element that is itself mutable stays shared on both drivers alike.
     */
    private static Object[] snapshot(final Object[] value) {
        return value == null ? null : (Object[]) value.clone();
    }

    /**
     * {@code setObject} dispatches on the runtime type in core too, so a {@code byte[]} passed this
     * way reaches {@code bind(int, byte[])} and is copied there. Anything else keeps the caller's
     * reference, exactly as core does — an arbitrary object has no general copy, and core does not
     * attempt one either.
     */
    private static Object snapshot(final Object value) {
        if (value instanceof byte[]) {
            return snapshot((byte[]) value);
        }
        if (value instanceof Object[]) {
            return snapshot((Object[]) value);
        }

        return value;
    }

    /**
     * Reads the stream the way core's {@code setAsciiStream}/{@code setBinaryStream} reads it - one
     * {@code read} into a buffer of {@code length} - and keeps what that read answered. Replaying
     * it gives core's setter the same answer, so core makes the value, or the failure, it would
     * have.
     *
     * <p>Core consumes the stream inside the setter, and a stream can be read once. Keeping the
     * caller's reference instead leaves it unread until execute, so a second execute of the same
     * binding, a second batch row sharing it, and an application that closes the stream once the
     * setter returned (which JDBC permits) would each bind something other than what was set.
     *
     * @param stream the caller's stream, known to be non-null
     * @param length the byte count the caller declared
     * @return a stream answering core's one read as {@code stream} answered it
     * @throws SQLException if the stream cannot be read
     */
    private static InputStream materialize(final InputStream stream, final int length)
            throws SQLException {
        if (length < 0) {
            // Core's own guard; kept so the caller still meets it at set time.
            throw new IllegalArgumentException();
        }

        final byte[] buffer = new byte[length];
        try {
            return new RecordedBytes(buffer, stream.read(buffer));
        } catch (IOException e) {
            throw LbExceptions.streamReadFailed(e);
        }
    }

    /** The {@link #materialize(InputStream, int)} counterpart for character data. */
    private static Reader materialize(final Reader reader, final int length) throws SQLException {
        if (length < 0) {
            throw new IllegalArgumentException();
        }

        final char[] buffer = new char[length];
        try {
            return new RecordedChars(buffer, reader.read(buffer));
        } catch (IOException e) {
            throw LbExceptions.streamReadFailed(e);
        }
    }

    /**
     * Reads what core's LOB setter reads: chunks until a read answers nothing, or {@code length} is
     * reached ({@code null}: no limit).
     */
    private static byte[] readToLob(final InputStream stream, final Long length)
            throws SQLException {
        long left = length == null ? Long.MAX_VALUE : length.longValue();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[8192];
        try {
            while (left > 0) {
                final int read = stream.read(buf, 0, (int) Math.min(left, (long) buf.length));
                if (read <= 0) {
                    break;
                }
                out.write(buf, 0, read);
                left -= read;
            }
        } catch (IOException e) {
            throw LbExceptions.streamReadFailed(e);
        }
        return out.toByteArray();
    }

    /** The {@link #readToLob(InputStream, Long)} counterpart for character data. */
    private static char[] readToLob(final Reader reader, final Long length) throws SQLException {
        long left = length == null ? Long.MAX_VALUE : length.longValue();
        final CharArrayWriter out = new CharArrayWriter();
        final char[] buf = new char[8192];
        try {
            while (left > 0) {
                final int read = reader.read(buf, 0, (int) Math.min(left, (long) buf.length));
                if (read <= 0) {
                    break;
                }
                out.write(buf, 0, read);
                left -= read;
            }
        } catch (IOException e) {
            throw LbExceptions.streamReadFailed(e);
        }
        return out.toCharArray();
    }

    /** Answers every read with what the caller's stream answered core's one read: -1, 0 or more. */
    private static final class RecordedBytes extends InputStream {
        private final byte[] data;
        private final int count;

        RecordedBytes(final byte[] data, final int count) {
            this.data = data;
            this.count = count;
        }

        @Override
        public int read(final byte[] b, final int off, final int len) {
            if (count > 0) {
                System.arraycopy(data, 0, b, off, count);
            }
            return count;
        }

        @Override
        public int read() {
            throw new UnsupportedOperationException("core's setter reads into its buffer");
        }
    }

    private static final class RecordedChars extends Reader {
        private final char[] data;
        private final int count;

        RecordedChars(final char[] data, final int count) {
            this.data = data;
            this.count = count;
        }

        @Override
        public int read(final char[] cbuf, final int off, final int len) {
            if (count > 0) {
                System.arraycopy(data, 0, cbuf, off, count);
            }
            return count;
        }

        @Override
        public void close() {}
    }

    void clear() {
        synchronized (statement) {
            operations.clear();
        }
    }

    int size() {
        synchronized (statement) {
            return operations.size();
        }
    }

    ParameterBinder snapshot() {
        ParameterBinder result = new ParameterBinder();
        synchronized (statement) {
            result.operations.addAllFrom(operations);
        }

        return result;
    }

    void replay(final PreparedStatement target) throws SQLException {
        if (null == target) {
            throw LbExceptions.internalState("missing prepared statement");
        }
        synchronized (statement) {
            operations.replayTo(target);
        }
    }

    /**
     * {@code sql} run on another connection with the values recorded now. They are copied, so what
     * is set afterwards does not change the run.
     *
     * @param sql the statement these values are for
     * @param call whether it is prepared as a CallableStatement
     * @return what prepares, binds, runs and closes it on a connection
     */
    LoadBalanceConnection.BoundRun runOf(final String sql, final boolean call) {
        final ParameterBinder values = snapshot();
        return new LoadBalanceConnection.BoundRun() {
            public void on(final Connection physical) throws SQLException {
                final PreparedStatement statement =
                        call ? physical.prepareCall(sql) : physical.prepareStatement(sql);
                try {
                    values.replay(statement);
                    statement.execute();
                } finally {
                    statement.close();
                }
            }
        };
    }

    /* ===== operation base =====*/
    private abstract static class ParameterOperation {

        final int parameterIndex;
        // A CallableStatement parameter name, or null for a parameter set by position. Set once,
        // by named(), before the operation is recorded.
        String parameterName;

        ParameterOperation(final int parameterIndex) {
            this.parameterIndex = parameterIndex;
        }

        abstract void apply(PreparedStatement target) throws SQLException;

        /** This operation, bound by {@code name}: core resolves it on every statement. */
        final ParameterOperation named(final String name) {
            parameterName = name;
            return this;
        }

        /**
         * One operation is kept per key: a later one at the same key replaces it. Core matches
         * names without regard to case.
         */
        Object key() {
            return parameterName == null
                    ? (Object) Integer.valueOf(parameterIndex)
                    : "name:" + parameterName.toUpperCase(Locale.ROOT);
        }

        /** The statement a named operation binds on: only a CallableStatement has names. */
        static CallableStatement byName(final PreparedStatement target) throws SQLException {
            if (!(target instanceof CallableStatement)) {
                throw LbExceptions.physicalDelegateFailed("parameter:name", null);
            }
            return (CallableStatement) target;
        }
    }

    /* ===== typed operations =====*/ private static final class SetNullOp
            extends ParameterOperation {
        private final int sqlType;

        SetNullOp(final int parameterIndex, final int sqlType) {
            super(parameterIndex);
            this.sqlType = sqlType;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setNull(parameterIndex, sqlType);
            } else {
                byName(target).setNull(parameterName, sqlType);
            }
        }
    }

    private static final class SetNullTypeNameOp extends ParameterOperation {
        private final int sqlType;
        private final String typeName;

        SetNullTypeNameOp(final int parameterIndex, final int sqlType, final String typeName) {
            super(parameterIndex);
            this.sqlType = sqlType;
            this.typeName = typeName;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setNull(parameterIndex, sqlType, typeName);
            } else {
                byName(target).setNull(parameterName, sqlType, typeName);
            }
        }
    }

    private static final class SetStringOp extends ParameterOperation {
        private final String value;

        SetStringOp(final int parameterIndex, final String value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setString(parameterIndex, value);
            } else {
                byName(target).setString(parameterName, value);
            }
        }
    }

    private static final class SetIntOp extends ParameterOperation {
        private final int value;

        SetIntOp(final int parameterIndex, final int value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setInt(parameterIndex, value);
            } else {
                byName(target).setInt(parameterName, value);
            }
        }
    }

    private static final class SetLongOp extends ParameterOperation {
        private final long value;

        SetLongOp(final int parameterIndex, final long value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setLong(parameterIndex, value);
            } else {
                byName(target).setLong(parameterName, value);
            }
        }
    }

    private static final class SetByteOp extends ParameterOperation {
        private final byte value;

        SetByteOp(final int parameterIndex, final byte value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setByte(parameterIndex, value);
            } else {
                byName(target).setByte(parameterName, value);
            }
        }
    }

    private static final class SetShortOp extends ParameterOperation {
        private final short value;

        SetShortOp(final int parameterIndex, final short value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setShort(parameterIndex, value);
            } else {
                byName(target).setShort(parameterName, value);
            }
        }
    }

    private static final class SetDoubleOp extends ParameterOperation {
        private final double value;

        SetDoubleOp(final int parameterIndex, final double value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setDouble(parameterIndex, value);
            } else {
                byName(target).setDouble(parameterName, value);
            }
        }
    }

    private static final class SetFloatOp extends ParameterOperation {
        private final float value;

        SetFloatOp(final int parameterIndex, final float value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setFloat(parameterIndex, value);
            } else {
                byName(target).setFloat(parameterName, value);
            }
        }
    }

    private static final class SetBooleanOp extends ParameterOperation {
        private final boolean value;

        SetBooleanOp(final int parameterIndex, final boolean value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setBoolean(parameterIndex, value);
            } else {
                byName(target).setBoolean(parameterName, value);
            }
        }
    }

    private static final class SetDateOp extends ParameterOperation {
        private final Date value;

        SetDateOp(final int parameterIndex, final Date value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setDate(parameterIndex, value);
            } else {
                byName(target).setDate(parameterName, value);
            }
        }
    }

    private static final class SetDateCalOp extends ParameterOperation {
        private final Date value;
        private final Calendar cal;

        SetDateCalOp(final int parameterIndex, final Date value, final Calendar cal) {
            super(parameterIndex);
            this.value = value;
            this.cal = cal;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setDate(parameterIndex, value, cal);
            } else {
                byName(target).setDate(parameterName, value, cal);
            }
        }
    }

    private static final class SetTimeOp extends ParameterOperation {
        private final Time value;

        SetTimeOp(final int parameterIndex, final Time value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setTime(parameterIndex, value);
            } else {
                byName(target).setTime(parameterName, value);
            }
        }
    }

    private static final class SetTimeCalOp extends ParameterOperation {
        private final Time value;
        private final Calendar cal;

        SetTimeCalOp(final int parameterIndex, final Time value, final Calendar cal) {
            super(parameterIndex);
            this.value = value;
            this.cal = cal;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setTime(parameterIndex, value, cal);
            } else {
                byName(target).setTime(parameterName, value, cal);
            }
        }
    }

    private static final class SetTimestampOp extends ParameterOperation {
        private final Timestamp value;

        SetTimestampOp(final int parameterIndex, final Timestamp value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setTimestamp(parameterIndex, value);
            } else {
                byName(target).setTimestamp(parameterName, value);
            }
        }
    }

    private static final class SetTimestampCalOp extends ParameterOperation {
        private final Timestamp value;
        private final Calendar cal;

        SetTimestampCalOp(final int parameterIndex, final Timestamp value, final Calendar cal) {
            super(parameterIndex);
            this.value = value;
            this.cal = cal;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setTimestamp(parameterIndex, value, cal);
            } else {
                byName(target).setTimestamp(parameterName, value, cal);
            }
        }
    }

    private static final class SetBigDecimalOp extends ParameterOperation {
        private final BigDecimal value;

        SetBigDecimalOp(final int parameterIndex, final BigDecimal value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setBigDecimal(parameterIndex, value);
            } else {
                byName(target).setBigDecimal(parameterName, value);
            }
        }
    }

    private static final class SetBytesOp extends ParameterOperation {
        private final byte[] value;

        SetBytesOp(final int parameterIndex, final byte[] value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setBytes(parameterIndex, value);
            } else {
                byName(target).setBytes(parameterName, value);
            }
        }
    }

    private static final class SetCharacterStreamLenIntOp extends ParameterOperation {
        private final Reader recorded;
        private final int length;

        SetCharacterStreamLenIntOp(
                final int parameterIndex, final Reader recorded, final int length) {
            super(parameterIndex);
            this.recorded = recorded;
            this.length = length;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setCharacterStream(parameterIndex, recorded, length);
            } else {
                byName(target).setCharacterStream(parameterName, recorded, length);
            }
        }
    }

    private static final class SetBinaryStreamLenIntOp extends ParameterOperation {
        private final InputStream recorded;
        private final int length;

        SetBinaryStreamLenIntOp(
                final int parameterIndex, final InputStream recorded, final int length) {
            super(parameterIndex);
            this.recorded = recorded;
            this.length = length;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setBinaryStream(parameterIndex, recorded, length);
            } else {
                byName(target).setBinaryStream(parameterName, recorded, length);
            }
        }
    }

    private static final class SetAsciiStreamLenIntOp extends ParameterOperation {
        private final InputStream recorded;
        private final int length;

        SetAsciiStreamLenIntOp(
                final int parameterIndex, final InputStream recorded, final int length) {
            super(parameterIndex);
            this.recorded = recorded;
            this.length = length;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setAsciiStream(parameterIndex, recorded, length);
            } else {
                byName(target).setAsciiStream(parameterName, recorded, length);
            }
        }
    }

    private static final class SetBlobObjOp extends ParameterOperation {
        private final Blob value;

        SetBlobObjOp(final int parameterIndex, final Blob value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setBlob(parameterIndex, value);
            } else {
                byName(target).setBlob(parameterName, value);
            }
        }
    }

    private static final class SetClobObjOp extends ParameterOperation {
        private final Clob value;

        SetClobObjOp(final int parameterIndex, final Clob value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setClob(parameterIndex, value);
            } else {
                byName(target).setClob(parameterName, value);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static final class SetObjectOp extends ParameterOperation {
        private final Object value;

        SetObjectOp(final int parameterIndex, final Object value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setObject(parameterIndex, value);
            } else {
                byName(target).setObject(parameterName, value);
            }
        }
    }

    private static final class SetObjectTypeOp extends ParameterOperation {
        private final Object value;
        private final int targetSqlType;

        SetObjectTypeOp(final int parameterIndex, final Object value, final int targetSqlType) {
            super(parameterIndex);
            this.value = value;
            this.targetSqlType = targetSqlType;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setObject(parameterIndex, value, targetSqlType);
            } else {
                byName(target).setObject(parameterName, value, targetSqlType);
            }
        }
    }

    private static final class SetObjectTypeScaleOp extends ParameterOperation {
        private final Object value;
        private final int targetSqlType;
        private final int scaleOrLength;

        SetObjectTypeScaleOp(
                final int parameterIndex,
                final Object value,
                final int targetSqlType,
                final int scaleOrLength) {
            super(parameterIndex);
            this.value = value;
            this.targetSqlType = targetSqlType;
            this.scaleOrLength = scaleOrLength;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                target.setObject(parameterIndex, value, targetSqlType, scaleOrLength);
            } else {
                byName(target).setObject(parameterName, value, targetSqlType, scaleOrLength);
            }
        }
    }

    /* ===== vendor extensions =====*/ private static final class SetOidOp
            extends ParameterOperation {
        private final cubrid.sql.CUBRIDOID value;

        SetOidOp(final int parameterIndex, final cubrid.sql.CUBRIDOID value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            requireCubrid(target, "setOID").setOID(parameterIndex, value);
        }
    }

    private static final class SetCollectionOp extends ParameterOperation {
        private final Object[] value;

        SetCollectionOp(final int parameterIndex, final Object[] value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            requireCubrid(target, "setCollection").setCollection(parameterIndex, value);
        }
    }

    private static final class SetTimestamptzOp extends ParameterOperation {
        private final cubrid.sql.CUBRIDTimestamptz value;

        SetTimestamptzOp(final int parameterIndex, final cubrid.sql.CUBRIDTimestamptz value) {
            super(parameterIndex);
            this.value = value;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                requireCubrid(target, "setTimestamptz").setTimestamptz(parameterIndex, value);
            } else {
                requireCubridCall(target).setTimestamptz(parameterName, value);
            }
        }
    }

    private static final class SetTimestamptzCalOp extends ParameterOperation {
        private final cubrid.sql.CUBRIDTimestamptz value;
        private final Calendar cal;

        SetTimestamptzCalOp(
                final int parameterIndex,
                final cubrid.sql.CUBRIDTimestamptz value,
                final Calendar cal) {
            super(parameterIndex);
            this.value = value;
            this.cal = cal;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            if (parameterName == null) {
                requireCubrid(target, "setTimestamptz").setTimestamptz(parameterIndex, value, cal);
            } else {
                requireCubridCall(target).setTimestamptz(parameterName, value, cal);
            }
        }
    }

    /* ===== vendor-only parameter setters =====*/
    /**
     * A BLOB core makes from a stream, set by name; see recordSetBlob(String, InputStream, Long).
     */
    private static final class SetBlobStreamOp extends ParameterOperation {
        private final byte[] data;
        private final Long length;

        SetBlobStreamOp(final byte[] data, final Long length) {
            super(0);
            this.data = data;
            this.length = length;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            final InputStream stream = data == null ? null : new ByteArrayInputStream(data);
            if (length == null) {
                byName(target).setBlob(parameterName, stream);
            } else {
                byName(target).setBlob(parameterName, stream, length.longValue());
            }
        }
    }

    /** A CLOB core makes from a reader, set by name. */
    private static final class SetClobReaderOp extends ParameterOperation {
        private final char[] data;
        private final Long length;

        SetClobReaderOp(final char[] data, final Long length) {
            super(0);
            this.data = data;
            this.length = length;
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            final Reader reader = data == null ? null : new CharArrayReader(data);
            if (length == null) {
                byName(target).setClob(parameterName, reader);
            } else {
                byName(target).setClob(parameterName, reader, length.longValue());
            }
        }
    }

    private static CUBRIDCallableStatement requireCubridCall(final PreparedStatement target)
            throws SQLException {
        if (!(target instanceof CUBRIDCallableStatement)) {
            throw LbExceptions.physicalDelegateFailed("parameter:setTimestamptz", null);
        }

        return (CUBRIDCallableStatement) target;
    }

    /**
     * Narrows a physical prepared statement to the vendor type the CUBRID-only setters are declared
     * on. Every physical statement a session binds against is prepared by a CUBRID physical
     * connection, so this holds in production; the throw guards a delegate that is not one.
     *
     * @param target the physical prepared statement to narrow
     * @param methodName the setter being delegated, for the failure message
     * @return the same statement, typed for the vendor setter call
     * @throws SQLException if the delegate is not a CUBRID prepared statement
     */
    private static CUBRIDPreparedStatement requireCubrid(
            final PreparedStatement target, final String methodName) throws SQLException {
        if (!(target instanceof CUBRIDPreparedStatement)) {
            throw LbExceptions.physicalDelegateFailed("parameter:" + methodName, null);
        }

        return (CUBRIDPreparedStatement) target;
    }

    /* ===== ordering container =====*/
    /**
     * Records parameter operations keyed by parameter index or name, so re-binding a key replaces
     * the previous value and moves it to the end: replay applies the operations in the order they
     * were last made. Map-backed: dedup and add are O(1), {@code snapshot} is O(n).
     */
    /* ===== CallableStatement =====*/
    private static final class RegisterOutOp extends ParameterOperation {
        private final int sqlType;
        private final Integer scale;
        private final String typeName;

        RegisterOutOp(
                final int parameterIndex,
                final int sqlType,
                final Integer scale,
                final String typeName) {
            super(parameterIndex);
            this.sqlType = sqlType;
            this.scale = scale;
            this.typeName = typeName;
        }

        @Override
        Object key() {
            return "out:" + super.key();
        }

        @Override
        void apply(final PreparedStatement target) throws SQLException {
            final CallableStatement call = (CallableStatement) target;
            if (parameterName != null) {
                if (scale != null) {
                    call.registerOutParameter(parameterName, sqlType, scale.intValue());
                } else if (typeName != null) {
                    call.registerOutParameter(parameterName, sqlType, typeName);
                } else {
                    call.registerOutParameter(parameterName, sqlType);
                }
            } else if (scale != null) {
                call.registerOutParameter(parameterIndex, sqlType, scale.intValue());
            } else if (typeName != null) {
                call.registerOutParameter(parameterIndex, sqlType, typeName);
            } else {
                call.registerOutParameter(parameterIndex, sqlType);
            }
        }
    }

    private static final class OperationList {
        private final LinkedHashMap<Object, ParameterOperation> byIndex =
                new LinkedHashMap<Object, ParameterOperation>();

        void add(final ParameterOperation operation) {
            // The last operation made is replayed last. A name and a position can be one parameter,
            // which LB cannot tell, and core keeps the last value set to it either way.
            byIndex.remove(operation.key());
            byIndex.put(operation.key(), operation);
        }

        void addAllFrom(final OperationList other) {
            byIndex.putAll(other.byIndex);
        }

        void clear() {
            byIndex.clear();
        }

        int size() {
            return byIndex.size();
        }

        void replayTo(final PreparedStatement target) throws SQLException {
            for (ParameterOperation operation : byIndex.values()) {
                operation.apply(target);
            }
        }
    }
}
