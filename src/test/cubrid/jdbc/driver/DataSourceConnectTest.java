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

package cubrid.jdbc.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.UErrorCode;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.SQLException;
import org.junit.Test;

/**
 * A data source configured with a server name and a port connects before it returns a connection,
 * so a broker that cannot be reached is reported there and not by the first request.
 */
public final class DataSourceConnectTest {

    @Test
    public void getConnectionFailsWhenNoBrokerListens() throws Exception {
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setServerName("127.0.0.1");
        dataSource.setPortNumber(closedPort());
        dataSource.setDatabaseName("demodb");
        dataSource.setUser("dba");

        SQLException e = assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertEquals(UErrorCode.ER_CONNECTION, e.getErrorCode());
        assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof ConnectException);
    }

    @Test
    public void getPooledConnectionFailsWhenNoBrokerListens() throws Exception {
        CUBRIDConnectionPoolDataSource dataSource = new CUBRIDConnectionPoolDataSource();
        dataSource.setServerName("127.0.0.1");
        dataSource.setPortNumber(closedPort());
        dataSource.setDatabaseName("demodb");
        dataSource.setUser("dba");

        SQLException e = assertThrows(SQLException.class, () -> dataSource.getPooledConnection());

        assertEquals(UErrorCode.ER_CONNECTION, e.getErrorCode());
        assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof ConnectException);
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
