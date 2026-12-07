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

package cubrid.jdbc.driver;

import cubrid.jdbc.jci.KitUConnection;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.Map;
import java.util.TreeMap;

/**
 * A core {@link CUBRIDCallableStatement} prepared on the kit server. It keeps what the real one
 * answers by itself: identity ({@code getConnection} after {@code setReportedConnection}), closing,
 * holdability (never held over commit) and the refusal of batches. Running the CALL, SQL given to
 * it, binding, OUT values and results go to the kit.
 *
 * <p>A kit routine names its parameters p1, p2, … in order. A named form asks the server for them
 * once ({@code NAMES}) and uses the index form, as core's findParameter does.
 */
public class KitCallableStatement extends CUBRIDCallableStatement {
    private final KitExec exec;
    private final String sql;
    private final Map<Integer, Object> binds = new TreeMap<Integer, Object>();
    private int parameterCount = -1;
    private boolean wasNull;

    KitCallableStatement(final KitConnection c, final String sql) throws SQLException {
        super(c);
        this.sql = sql;
        this.exec = new KitExec(c, this);
        final int code = c.kitU().sendAsCoreRetries("PREPARE " + sql);
        if (code != 0) {
            throw new CUBRIDException(KitUConnection.error(code));
        }
    }

    private String bound() {
        return binds.isEmpty() ? sql : sql + " " + binds.values();
    }

    @Override
    public boolean execute() throws SQLException {
        getMaxRows();
        return exec.run(bound(), true);
    }

    @Override
    public ResultSet executeQuery() throws SQLException {
        execute();
        exec.rowsFor(sql);
        return exec.resultSet();
    }

    @Override
    public int executeUpdate() throws SQLException {
        execute();
        return exec.updateCount();
    }

    @Override
    public boolean execute(final String other) throws SQLException {
        getMaxRows();
        return exec.run(other, false);
    }

    @Override
    public ResultSet executeQuery(final String other) throws SQLException {
        execute(other);
        return exec.resultSet();
    }

    @Override
    public int executeUpdate(final String other) throws SQLException {
        execute(other);
        return exec.updateCount();
    }

    @Override
    public void setInt(final int index, final int x) throws SQLException {
        bind(index, Integer.valueOf(x));
    }

    @Override
    public void setString(final int index, final String x) throws SQLException {
        bind(index, x);
    }

    @Override
    public void setObject(final int index, final Object x) throws SQLException {
        bind(index, x);
    }

    @Override
    public void setNull(final int index, final int sqlType) throws SQLException {
        bind(index, null);
    }

    @Override
    public void setObject(final int index, final Object x, final int targetSqlType)
            throws SQLException {
        bind(index, x);
    }

    @Override
    public void setTime(final int index, final Time x) throws SQLException {
        bind(index, x);
    }

    @Override
    public void setTimestamp(final int index, final Timestamp x) throws SQLException {
        bind(index, x);
    }

    /** Core makes a LOB of what it reads from the stream; the kit binds what it read. */
    @Override
    public void setBlob(final int index, final InputStream in) throws SQLException {
        getMaxRows();
        final ByteArrayOutputStream read = new ByteArrayOutputStream();
        final byte[] buf = new byte[4];
        try {
            for (int n = in.read(buf); n > 0; n = in.read(buf)) {
                read.write(buf, 0, n);
            }
        } catch (IOException e) {
            throw new SQLException(e);
        }
        bind(index, "blob:" + new String(read.toByteArray()));
    }

    /** Core's findParameter: the names come from the server once, then match without case. */
    private int position(final String name) throws SQLException {
        getMaxRows(); // core's closed check
        if (parameterCount < 0) {
            final int code = exec.conn.kitU().send("NAMES");
            if (code != 0) {
                throw new CUBRIDException(KitUConnection.error(code));
            }
            parameterCount = sql.length() - sql.replace("?", "").length();
        }
        for (int i = 1; i <= parameterCount; i++) {
            if (("p" + i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_parameter_name, name, null);
    }

    @Override
    public void setInt(final String name, final int x) throws SQLException {
        setInt(position(name), x);
    }

    @Override
    public void setString(final String name, final String x) throws SQLException {
        setString(position(name), x);
    }

    @Override
    public void setNull(final String name, final int sqlType) throws SQLException {
        setNull(position(name), sqlType);
    }

    @Override
    public void setTimestamp(final String name, final Timestamp x) throws SQLException {
        setTimestamp(position(name), x);
    }

    @Override
    public void setTime(final String name, final Time x) throws SQLException {
        setTime(position(name), x);
    }

    @Override
    public void setObject(final String name, final Object x, final int targetSqlType)
            throws SQLException {
        setObject(position(name), x, targetSqlType);
    }

    @Override
    public void setBlob(final String name, final InputStream in) throws SQLException {
        setBlob(position(name), in);
    }

    @Override
    public void registerOutParameter(final String name, final int sqlType) throws SQLException {
        registerOutParameter(position(name), sqlType);
    }

    @Override
    public int getInt(final String name) throws SQLException {
        return getInt(position(name));
    }

    private void bind(final int index, final Object x) throws SQLException {
        getMaxRows();
        binds.put(Integer.valueOf(index), x);
    }

    @Override
    public void clearParameters() throws SQLException {
        getMaxRows();
        binds.clear();
    }

    @Override
    public void registerOutParameter(final int index, final int sqlType) throws SQLException {
        getMaxRows();
    }

    /**
     * An OUT value derived from its position, the same on every node; NULL for a routine whose name
     * holds "nulls". As core's getters, a read records whether it was NULL for wasNull().
     */
    @Override
    public int getInt(final int index) throws SQLException {
        getMaxRows();
        wasNull = sql.contains("nulls");
        return wasNull ? 0 : index * 10;
    }

    @Override
    public String getString(final int index) throws SQLException {
        final int value = getInt(index);
        return wasNull ? null : String.valueOf(value);
    }

    @Override
    public Object getObject(final int index) throws SQLException {
        final int value = getInt(index);
        return wasNull ? null : Integer.valueOf(value);
    }

    @Override
    public boolean wasNull() throws SQLException {
        getMaxRows();
        return wasNull;
    }

    @Override
    public ResultSet getResultSet() throws SQLException {
        getMaxRows();
        return exec.resultSet();
    }

    @Override
    public int getUpdateCount() throws SQLException {
        getMaxRows();
        return exec.updateCount();
    }

    @Override
    public boolean getMoreResults() throws SQLException {
        getMaxRows();
        return exec.moreResults();
    }

    @Override
    public void cancel() throws SQLException {
        getMaxRows();
        exec.conn.kitU().send("CANCEL");
    }

    @Override
    public String getQueryplan() throws SQLException {
        getMaxRows();
        return "plan";
    }

    @Override
    void complete() throws SQLException {
        exec.complete();
        super.complete();
    }
}
