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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.net.SocketException;
import org.junit.Test;

/** A UError keeps a cause only for the error it was set with. */
public final class UErrorTest {

    private static final int ER_SYNTAX = -493;

    @Test
    public void aCopyKeepsTheCause() {
        UError error = new UError((UConnection) null);
        SocketException reset = new SocketException("Connection reset");
        error.setErrorCode(UErrorCode.ER_COMMUNICATION, reset);

        assertSame(reset, new UError(error).getCause());
    }

    @Test
    public void anUnknownErrorKeepsItsCause() {
        UError error = new UError((UConnection) null);
        IllegalStateException unexpected = new IllegalStateException();

        new UJciException(UErrorCode.ER_UNKNOWN, unexpected).toUError(error);

        assertEquals(UErrorCode.ER_UNKNOWN, error.getJdbcErrorCode());
        assertSame(unexpected, error.getCause());
    }

    /** A retry the server refuses does not report the first attempt's exception as its cause. */
    @Test
    public void aServerErrorSetAfterwardsHasNoCause() {
        UError error = new UError((UConnection) null);
        error.setErrorCode(UErrorCode.ER_COMMUNICATION, new SocketException("Connection reset"));

        new UJciException(UErrorCode.ER_DBMS, UErrorCode.DBMS_ERROR_INDICATOR, ER_SYNTAX, "Syntax")
                .toUError(error);

        assertEquals(ER_SYNTAX, error.getJdbcErrorCode());
        assertNull(error.getCause());
    }

    /** A retry that fails in the driver does not report the first attempt's exception either. */
    @Test
    public void aDriverErrorSetAfterwardsHasNoCause() {
        UError error = new UError((UConnection) null);
        error.setErrorCode(UErrorCode.ER_COMMUNICATION, new SocketException("Connection reset"));

        new UJciException(UErrorCode.ER_TIMEOUT).toUError(error);

        assertEquals(UErrorCode.ER_TIMEOUT, error.getJdbcErrorCode());
        assertNull(error.getCause());
    }
}
