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

package cubrid.jdbc.lb.sql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.lb.LbTestReflection;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

/**
 * What LB runs by itself is the closed list of spec 15.2.3 ({@link ReplayList}). A replay added to
 * the driver fails here until the list, and the spec, say so.
 */
public class ReplayListTest {

    @Test
    public void theDriverReplaysTheParametersOfTheList() {
        assertEquals(
                ReplayList.PARAMS,
                LbTestReflection.staticField(SessionSetStatement.class, "REPLAYED_PARAMS"));
    }

    @Test
    public void theDriverReplaysUnderTheKeysOfTheList() throws Exception {
        final Set<Object> keys = new HashSet<Object>();
        for (Field f : SessionSetStatement.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getName().endsWith("_KEY")) {
                f.setAccessible(true);
                keys.add(f.get(null));
            }
        }
        assertEquals(ReplayList.KEYS, keys);
    }

    @Test
    public void theListNamesOnlySessionSettingsAndALogin() {
        assertTrue(ReplayList.allows("SET NAMES utf8"));
        assertTrue(ReplayList.allows("set time zone '+09:00'"));
        assertTrue(ReplayList.allows("SET TRANSACTION LOCK TIMEOUT ? [5]"));
        assertTrue(ReplayList.allows("SET SYSTEM PARAMETERS 'default_week_format=1;timezone=UTC'"));
        assertTrue(ReplayList.allows("CALL login('u', 'pw') ON CLASS db_user"));

        assertFalse(ReplayList.allows("SET @collect_exec_stats = 1"));
        assertFalse(ReplayList.allows("SET @v = 1"));
        assertFalse(ReplayList.allows("SET SYSTEM PARAMETERS 'default_week_format=1 no_such=1'"));
        assertFalse(ReplayList.allows("SET OPTIMIZATION COST seq_page 1"));
        assertFalse(ReplayList.allows("CALL login('alice')"));
        assertFalse(ReplayList.allows("CALL p()"));
        assertFalse(ReplayList.allows("UPDATE t SET a = 1"));
    }

    /** r6 n2: a login is read by its tokens, not by the words it contains. */
    @Test
    public void aLoginIsLoginCalledOnTheClassDbUser() {
        assertTrue(ReplayList.allows("CALL login('u', 'pw') ON CLASS /* c */ db_user"));
        assertTrue(ReplayList.allows("call \"login\"('u', 'pw') on class [db_user]"));
        assertTrue(ReplayList.allows("CALL dba.login('u', 'a)b') ON CLASS db_user"));
        assertTrue(ReplayList.allows("CALL login(CLASS db_user, 'u', 'pw')"));
        assertTrue(ReplayList.allows("CALL login(?, ?) ON CLASS db_user [u, pw]"));

        assertFalse(ReplayList.allows("CALL add_user('login_bot', 'x') ON CLASS db_user"));
        assertFalse(ReplayList.allows("CALL login_audit('u') ON CLASS db_user"));
        assertFalse(ReplayList.allows("CALL login('u', 'pw') ON CLASS db_user_log"));
        assertFalse(ReplayList.allows("CALL p('login') /* ON CLASS db_user */"));
    }
}
