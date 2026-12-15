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

import cubrid.jdbc.jci.UError;
import java.sql.ClientInfoStatus;
import java.sql.JDBCType;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public class CUBRIDException extends SQLException {
    private static final long serialVersionUID = -1902040094322313271L;

    protected CUBRIDException(String msg, int errCode) {
        super(msg, null, errCode);
    }

    public CUBRIDException(UError error) {
        this(error.getErrorMsg(true), error.getJdbcErrorCode());
        error.changeStackTrace(this);
        Throwable cause = error.getCause();
        if (cause != null) {
            initCause(cause);
        }
    }

    /**
     * The error recorded in {@code error}, with the cause recorded there.
     *
     * @param error the recorded error
     * @param t the failure that gives this exception its stack trace, or null
     */
    public CUBRIDException(UError error, Throwable t) {
        this(error);
        if (t != null) {
            setStackTrace(t.getStackTrace());
        }
    }

    /**
     * A driver error caused by {@code t}, which is kept as the cause.
     *
     * @param errCode the {@link CUBRIDJDBCErrorCode} driver error
     * @param t the failure behind the error, or null
     */
    public CUBRIDException(int errCode, Throwable t) {
        this(CUBRIDJDBCErrorCode.getMessage(errCode), errCode);
        if (t != null) {
            initCause(t);
        }
    }

    public CUBRIDException(int errCode) {
        this(CUBRIDJDBCErrorCode.getMessage(errCode), errCode);
    }

    /**
     * A driver error whose message is completed by {@code msg}. The failure is not kept as the
     * cause, so the message is all the application gets of it.
     *
     * @param errCode the {@link CUBRIDJDBCErrorCode} driver error
     * @param msg appended to the message for {@code errCode}
     * @param t the failure, whose stack trace is kept, or null
     */
    public CUBRIDException(int errCode, String msg, Throwable t) {
        this(CUBRIDJDBCErrorCode.getMessage(errCode) + msg, errCode);
        if (t != null) {
            setStackTrace(t.getStackTrace());
        }
    }

    /*
     * Builds the standard exception for a JDBC method that this driver does not support.
     * Uses the JDBC 4.0 standard type (SQLFeatureNotSupportedException) while carrying
     * the driver's own reason message and error code (not_supported).
     */
    static SQLFeatureNotSupportedException notSupported() {
        return notSupported("");
    }

    /* As notSupported(), with a reason saying what in particular was refused. */
    static SQLFeatureNotSupportedException notSupported(String reason) {
        return new SQLFeatureNotSupportedException(
                CUBRIDJDBCErrorCode.getMessage(CUBRIDJDBCErrorCode.not_supported) + reason,
                null,
                CUBRIDJDBCErrorCode.not_supported);
    }

    /* As notSupported(cannotStoreMessage(type)), for a caller outside this package. */
    public static SQLFeatureNotSupportedException cannotStore(Class<?> type) {
        return notSupported(type == null ? "" : cannotStoreMessage(type));
    }

    static SQLClientInfoException clientInfoFailed(SQLException cause, Set<String> names) {
        Map<String, ClientInfoStatus> failed = new HashMap<>();
        names.forEach(name -> failed.put(name, ClientInfoStatus.REASON_UNKNOWN));
        return new SQLClientInfoException(
                cause.getMessage(), cause.getSQLState(), cause.getErrorCode(), failed, cause);
    }

    /*
     * Reason messages. The caller supplies the error code, so the pairing lives here:
     * cannotStoreMessage and noParameterNamesMessage go with not_supported, cannotStoreAsMessage
     * with not_supported or invalid_value, and the others with invalid_value.
     */
    static String cannotStoreMessage(Class<?> type) {
        return " - cannot store " + type.getName();
    }

    static String cannotStoreAsMessage(Class<?> type, int targetSqlType) {
        return " - cannot store " + type.getName() + " as " + typeName(targetSqlType);
    }

    private static String typeName(int sqlType) {
        try {
            return JDBCType.valueOf(sqlType).getName();
        } catch (IllegalArgumentException e) {
            return String.valueOf(sqlType);
        }
    }

    static String noParameterNamesMessage() {
        return " - parameter names need a direct connection to a protocol V13 or later broker";
    }

    static String cannotUnwrapMessage(Class<?> iface) {
        return " - cannot unwrap to " + iface.getName();
    }

    static String cannotConvertMessage(Class<?> type) {
        return " - cannot convert to " + type.getName();
    }

    static String nullTypeMessage() {
        return " - type is null";
    }
}
