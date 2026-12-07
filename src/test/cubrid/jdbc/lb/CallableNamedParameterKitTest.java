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

package cubrid.jdbc.lb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDJDBCErrorCode;
import cubrid.jdbc.driver.KitServer;
import java.io.ByteArrayInputStream;
import java.sql.CallableStatement;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Test;

/**
 * Values a CallableStatement is given by parameter name, on the kit cluster. Core resolves a name
 * on its one statement; LB keeps the value by name and binds it by name on the statement it
 * prepares again when a failover or a failback replaces the write leg.
 */
public class CallableNamedParameterKitTest {
    private static final String CALL = "CALL p(?, ?)";
    private static final Time T1 = Time.valueOf("10:00:00");
    private static final Time T2 = Time.valueOf("11:30:00");

    private final LbKit kit = new LbKit(2);
    private LoadBalanceConnection conn;

    @After
    public void tearDown() {
        kit.close();
    }

    private CallableStatement prepare() throws SQLException {
        conn = kit.open("readWeight=slave:1");
        return conn.prepareCall(CALL);
    }

    /** The write broker of node 1 goes down; a write moves the write leg to node 2. */
    private void moveWriteLeg() throws SQLException {
        final Statement st = conn.createStatement();
        kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
        try {
            st.executeUpdate("UPDATE t SET a = 1");
        } catch (SQLException moved) {
            // the write leg moves to node 2
        }
        st.executeUpdate("UPDATE t SET a = 1");
        assertEquals(kit.rw(2), conn.getCurrentRwEndpoint().getId());
    }

    /** The requests of the CALL on {@code endpoint}: PREPARE, NAMES and runs, in order. */
    private List<String> callRequests(final String endpoint) {
        final List<String> out = new ArrayList<String>();
        for (KitServer.Request r : kit.server.requests()) {
            if (r.endpoint.equals(endpoint)
                    && (r.what.equals("NAMES")
                            || r.what.endsWith(CALL)
                            || r.what.contains(CALL + " "))) {
                out.add(r.what);
            }
        }
        return out;
    }

    private static String run(final Object... values) {
        return "CALL " + CALL + " " + Arrays.asList(values);
    }

    @Test
    public void aValueSetByNameIsBoundAgainOnTheNewWriteLeg() throws Exception {
        final CallableStatement cs = prepare();
        cs.setTime("p1", T1);
        cs.registerOutParameter("p2", Types.INTEGER);
        cs.execute();
        moveWriteLeg();
        cs.execute();

        assertEquals(Arrays.asList("PREPARE " + CALL, "NAMES", run(T1)), callRequests(kit.rw(1)));
        assertEquals(
                "prepared again, the names asked once there",
                Arrays.asList("PREPARE " + CALL, "NAMES", run(T1)),
                callRequests(kit.rw(2)));
        assertEquals(20, cs.getInt("p2"));
    }

    @Test
    public void theLastValueSetWinsWhetherByNameOrByPosition() throws Exception {
        final CallableStatement cs = prepare();
        cs.setInt("p1", 7);
        cs.setInt(1, 9);
        cs.setInt("P1", 3);
        cs.registerOutParameter(2, Types.INTEGER);
        moveWriteLeg();
        cs.execute();

        assertEquals(run(3), last(callRequests(kit.rw(2))));
    }

    @Test
    public void theSqlTypeNamedFormsAreKeptAsTheIntForms() throws Exception {
        final CallableStatement cs = prepare();
        cs.setObject("p1", 7, JDBCType.INTEGER);
        cs.registerOutParameter("p2", JDBCType.INTEGER);
        cs.execute();
        moveWriteLeg();
        cs.execute();

        assertEquals(run(7), last(callRequests(kit.rw(1))));
        assertEquals(run(7), last(callRequests(kit.rw(2))));
    }

    @Test
    public void aNameSetAfterTheLegMovedIsCheckedOnTheNewLegAtOnce() throws Exception {
        final CallableStatement cs = prepare();
        cs.setTime("p1", T1);
        cs.registerOutParameter("p2", Types.INTEGER);
        cs.execute();
        moveWriteLeg();

        cs.setTime("p1", T2);
        assertEquals(
                "core asks the server for a name in the setter",
                Arrays.asList("PREPARE " + CALL, "NAMES"),
                callRequests(kit.rw(2)));
        cs.execute();
        assertEquals(run(T2), last(callRequests(kit.rw(2))));
    }

    @Test
    public void anUnknownNameFailsInTheSetterAndKeepsNothing() throws Exception {
        final CallableStatement cs = prepare();
        try {
            cs.setInt("zz", 1);
            fail("an unknown name is refused");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.invalid_parameter_name, expected.getErrorCode());
        }
        cs.setInt("p1", 1);
        cs.registerOutParameter("p2", Types.INTEGER);
        moveWriteLeg();
        cs.execute();

        assertEquals(run(1), last(callRequests(kit.rw(2))));
    }

    @Test
    public void aBlobMadeFromAStreamByNameIsMadeAgainOnTheNewLeg() throws Exception {
        final CallableStatement cs = prepare();
        final ByteArrayInputStream stream = new ByteArrayInputStream("hello".getBytes("UTF-8"));
        cs.setBlob("p1", stream);
        assertTrue("read in the setter, as core reads it", stream.available() == 0);
        cs.registerOutParameter("p2", Types.INTEGER);
        cs.execute();
        moveWriteLeg();
        cs.execute();

        assertEquals(run("blob:hello"), last(callRequests(kit.rw(1))));
        assertEquals(run("blob:hello"), last(callRequests(kit.rw(2))));
    }

    private static String last(final List<String> requests) {
        assertTrue("no request", !requests.isEmpty());
        return requests.get(requests.size() - 1);
    }
}
