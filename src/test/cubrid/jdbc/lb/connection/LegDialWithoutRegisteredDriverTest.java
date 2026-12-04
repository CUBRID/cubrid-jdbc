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

package cubrid.jdbc.lb.connection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDDataSource;
import cubrid.jdbc.driver.CUBRIDDriver;
import cubrid.jdbc.jci.UUnreachableHostList;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import org.junit.Test;

/**
 * r7 m8: another web application that deregisters the JVM's drivers at undeploy, as Tomcat's leak
 * prevention does, leaves core's DataSource connecting with its own driver instance. LB dials its
 * legs with the driver's own instance as well, not one looked up in DriverManager, which failed
 * every connect, failover and failback with "No suitable driver".
 */
public class LegDialWithoutRegisteredDriverTest {
    // Nothing listens on these ports: the connect fails at the broker, as core reports it.
    private static final String CORE_URL = "jdbc:cubrid:127.0.0.1:1:db:u:p:?connectTimeout=1";
    private static final String LB_URL =
            "jdbc:cubrid:loadbalance://127.0.0.1:1:2/db:u:p:?connectTimeout=1";

    @Test
    public void aLegIsDialledWithoutARegisteredDriver() throws Exception {
        final List<Driver> deregistered = deregisterCubridDrivers();
        try {
            final SQLException core = connectFails(CORE_URL);
            final SQLException lb = connectFails(LB_URL);

            assertFalse(lb.toString(), lb.getMessage().contains("No suitable driver"));
            assertEquals(lb.toString(), core.getErrorCode(), lb.getErrorCode());
        } finally {
            for (Driver each : deregistered) {
                DriverManager.registerDriver(each);
            }
            UUnreachableHostList.getInstance().remove("127.0.0.1:1");
            UUnreachableHostList.getInstance().remove("127.0.0.1:2");
        }
    }

    private static List<Driver> deregisterCubridDrivers() throws SQLException {
        final List<Driver> out = new ArrayList<Driver>();
        for (Enumeration<Driver> e = DriverManager.getDrivers(); e.hasMoreElements(); ) {
            final Driver each = e.nextElement();
            if (each instanceof CUBRIDDriver) {
                DriverManager.deregisterDriver(each);
                out.add(each);
            }
        }
        return out;
    }

    private static SQLException connectFails(final String url) {
        final CUBRIDDataSource ds = new CUBRIDDataSource();
        ds.setURL(url);
        try {
            ds.getConnection().close();
        } catch (SQLException expected) {
            return expected;
        }
        fail("nothing listens there: " + url);
        return null;
    }
}
