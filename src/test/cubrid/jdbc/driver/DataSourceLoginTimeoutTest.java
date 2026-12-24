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
import cubrid.jdbc.jci.UTimedDataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The login timeout of a data source limits the wait for a broker. The broker of these tests takes
 * a connection and never answers it. A driver without a short limit gives up on such a broker when
 * a PING goes unanswered too, so only a wait shorter than that PING shows the login timeout.
 */
public final class DataSourceLoginTimeoutTest {

    private ServerSocket broker;

    @Before
    public void listen() throws IOException {
        broker = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
    }

    @After
    public void stopListening() throws IOException {
        broker.close();
    }

    @After
    public void clearTheLoginTimeoutOfDriverManager() {
        DriverManager.setLoginTimeout(0);
    }

    @Test(timeout = 20000)
    public void limitsTheConnectOfADataSourceWithAUrl() throws Exception {
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setUrl("jdbc:cubrid:127.0.0.1:" + broker.getLocalPort() + ":demodb:dba::");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void limitsTheConnectOfADataSourceWithAServerName() throws Exception {
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setServerName("127.0.0.1");
        dataSource.setPortNumber(broker.getLocalPort());
        dataSource.setDatabaseName("demodb");
        dataSource.setUser("dba");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void limitsTheConnectOfAPoolDataSourceWithAUrl() throws Exception {
        CUBRIDConnectionPoolDataSource dataSource = new CUBRIDConnectionPoolDataSource();
        dataSource.setUrl("jdbc:cubrid:127.0.0.1:" + broker.getLocalPort() + ":demodb:dba::");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getPooledConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void limitsTheConnectOfAPoolDataSourceWithAServerName() throws Exception {
        CUBRIDConnectionPoolDataSource dataSource = new CUBRIDConnectionPoolDataSource();
        dataSource.setServerName("127.0.0.1");
        dataSource.setPortNumber(broker.getLocalPort());
        dataSource.setDatabaseName("demodb");
        dataSource.setUser("dba");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getPooledConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void limitsTheConnectOfAnXaDataSource() throws Exception {
        CUBRIDXADataSource dataSource = new CUBRIDXADataSource();
        dataSource.setServerName("127.0.0.1");
        dataSource.setPortNumber(broker.getLocalPort());
        dataSource.setDatabaseName("demodb");
        dataSource.setUser("dba");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        SQLException e =
                assertThrows(
                        SQLException.class,
                        () ->
                                dataSource
                                        .getXAConnection()
                                        .getConnection()
                                        .createStatement()
                                        .execute("SELECT 1"));

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void limitsTheConnectToANodeOfALoadBalanceUrl() throws Exception {
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setUrl(
                "jdbc:cubrid:loadbalance://127.0.0.1:" + broker.getLocalPort() + "/demodb:dba::");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void comesBeforeTheLoginTimeoutOfDriverManager() throws Exception {
        DriverManager.setLoginTimeout(30);
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setUrl("jdbc:cubrid:127.0.0.1:" + broker.getLocalPort() + ":demodb:dba::");
        dataSource.setLoginTimeout(1);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void givesWayToTheConnectTimeoutOfTheUrl() throws Exception {
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setUrl(
                "jdbc:cubrid:127.0.0.1:"
                        + broker.getLocalPort()
                        + ":demodb:dba::?connectTimeout=1");
        dataSource.setLoginTimeout(30);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }

    @Test(timeout = 20000)
    public void leavesTheLoginTimeoutOfDriverManagerInPlaceWhenZero() throws Exception {
        DriverManager.setLoginTimeout(1);
        CUBRIDDataSource dataSource = new CUBRIDDataSource();
        dataSource.setUrl("jdbc:cubrid:127.0.0.1:" + broker.getLocalPort() + ":demodb:dba::");
        dataSource.setLoginTimeout(0);

        long begin = System.currentTimeMillis();
        SQLException e = assertThrows(SQLException.class, () -> dataSource.getConnection());

        assertEquals(UErrorCode.ER_TIMEOUT, e.getErrorCode());
        assertTrue(System.currentTimeMillis() - begin < UTimedDataInputStream.PING_TIMEOUT);
    }
}
