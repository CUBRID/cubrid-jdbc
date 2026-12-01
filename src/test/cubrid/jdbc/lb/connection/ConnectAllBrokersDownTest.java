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
import static org.junit.Assert.fail;

import cubrid.jdbc.driver.CUBRIDDataSource;
import cubrid.jdbc.jci.UUnreachableHostList;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * r7 (m13 follow-up): a connect whose every write broker fails reports what core reports when every
 * host of its altHosts fails. Core tries each host and then raises -21013 with the last host's
 * connection info, whatever each host failed with; LB threw the first host's own failure, so the
 * host differed, and the code too when that host hung (-21024). One host is core's single-host
 * connect: its own failure.
 */
public class ConnectAllBrokersDownTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private ServerSocket silent; // accepts and never answers, as a hung broker host
    private final List<Socket> held = new ArrayList<Socket>();
    private final List<String> hosts = new ArrayList<String>();

    @Before
    public void setUp() throws IOException {
        silent = new ServerSocket(0, 16, LOOPBACK);
        final Thread acceptor =
                new Thread(
                        new Runnable() {
                            public void run() {
                                try {
                                    while (true) {
                                        held.add(silent.accept());
                                    }
                                } catch (IOException closed) {
                                    // the test is over
                                }
                            }
                        });
        acceptor.setDaemon(true);
        acceptor.start();
    }

    @After
    public void tearDown() throws IOException {
        silent.close();
        for (Socket each : held) {
            each.close();
        }
        unlist();
    }

    @Test
    public void bothRefuse() throws Exception {
        assertSameAsCore(refused(), refused());
    }

    @Test
    public void theFirstHangsAndTheSecondRefuses() throws Exception {
        assertSameAsCore(silent(), refused());
    }

    @Test
    public void theFirstRefusesAndTheSecondHangs() throws Exception {
        assertSameAsCore(refused(), silent());
    }

    @Test
    public void aSingleHostThatHangsFailsWithItsOwnError() throws Exception {
        final SQLException core = connect("jdbc:cubrid:" + silent() + ":db:u:p:?connectTimeout=1");
        unlist();
        final SQLException lb =
                connect(
                        "jdbc:cubrid:loadbalance://"
                                + silent()
                                + ":"
                                + port(refused())
                                + "/db:u:p:?connectTimeout=1");

        assertEquals(lb.toString(), core.getErrorCode(), lb.getErrorCode());
        assertEquals(lb.toString(), casInfo(core), casInfo(lb));
    }

    private void assertSameAsCore(final String first, final String second) throws Exception {
        final SQLException core =
                connect("jdbc:cubrid:" + first + ":db:u:p:?connectTimeout=1&altHosts=" + second);
        unlist();
        final SQLException lb =
                connect(
                        "jdbc:cubrid:loadbalance://"
                                + first
                                + ":"
                                + port(refused())
                                + ","
                                + second
                                + ":"
                                + port(refused())
                                + "/db:u:p:?connectTimeout=1");

        assertEquals(lb.toString(), core.getErrorCode(), lb.getErrorCode());
        assertEquals(lb.toString(), casInfo(core), casInfo(lb));
    }

    private static SQLException connect(final String url) {
        final CUBRIDDataSource ds = new CUBRIDDataSource();
        ds.setURL(url);
        try {
            ds.getConnection().close();
        } catch (SQLException expected) {
            return expected;
        }
        fail("nothing serves " + url);
        return null;
    }

    /** The host in the message: {@code [CAS INFO-host:port,...]}. */
    private static String casInfo(final SQLException e) {
        final String m = e.getMessage();
        final int at = m.indexOf("[CAS INFO-");
        return at < 0 ? m : m.substring(at, m.indexOf(',', at));
    }

    private String silent() {
        return host(silent.getLocalPort());
    }

    /** A port nothing listens on: opened and closed again. */
    private String refused() throws IOException {
        final ServerSocket s = new ServerSocket(0, 1, LOOPBACK);
        final int port = s.getLocalPort();
        s.close();
        return host(port);
    }

    private String host(final int port) {
        final String host = LOOPBACK.getHostAddress() + ":" + port;
        hosts.add(host);
        return host;
    }

    private static String port(final String host) {
        return host.substring(host.indexOf(':') + 1);
    }

    private void unlist() {
        for (String each : hosts) {
            UUnreachableHostList.getInstance().remove(each);
        }
    }
}
