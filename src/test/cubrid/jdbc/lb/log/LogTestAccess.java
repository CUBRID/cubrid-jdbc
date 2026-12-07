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
package cubrid.jdbc.lb.log;

import cubrid.jdbc.lb.LbTestReflection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/** Test-side access to the state of {@code cubrid.jdbc.lb.log}. It lives in the test tree. */
public final class LogTestAccess {
    private LogTestAccess() {}

    /** Forgets every suppression window, so that a test starts from a clean state. */
    public static void resetDedup() {
        synchronized (LbLogDedup.class) {
            ((Map<?, ?>) LbTestReflection.staticField(LbLogDedup.class, "STATE")).clear();
        }
    }

    /** The keys whose suppression window is held now. */
    public static Set<Object> dedupKeys() {
        synchronized (LbLogDedup.class) {
            return new HashSet<Object>(
                    ((Map<?, ?>) LbTestReflection.staticField(LbLogDedup.class, "STATE")).keySet());
        }
    }

    /** {@code LbLogDedup.warn} with a window of {@code windowMs}, for a test of another package. */
    public static void warn(
            final Logger logger,
            final String ctx,
            final String key,
            final String message,
            final long windowMs) {
        LbLogDedup.warn(logger, ctx, key, message, windowMs);
    }
}
