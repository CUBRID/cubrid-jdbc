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

package cubrid.sql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import java.sql.SQLException;
import org.junit.Test;

/** A string that is not a timestamp is refused with an SQLException. */
public final class TimestamptzStringTest {

    @Test
    public void malformedStringIsRefused() {
        String[] malformed = {
            "not a timestamp",
            "2026-13-01 10:20:30 +09:00",
            "2026-01-32 10:20:30 +09:00",
            "2026/01/02 10:20:30 +09:00",
            "26-01-02 10:20:30 +09:00"
        };

        for (String text : malformed) {
            SQLException e =
                    assertThrows(text, SQLException.class, () -> new CUBRIDTimestamptz(text));
            assertEquals(text, CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        }
    }
}
