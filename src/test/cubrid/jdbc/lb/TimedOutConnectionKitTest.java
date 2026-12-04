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

import cubrid.jdbc.driver.CUBRIDConnection;
import cubrid.jdbc.driver.KitServer;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Test;

/**
 * After core's network timeout closed the write leg, the calls that do not use the connection
 * answer as core's do on its timed-out connection: the two vendor setters and a DatabaseMetaData
 * taken earlier (review r9 m14). Core is the kit's own connection, run in the same order.
 */
public class TimedOutConnectionKitTest {
    private final LbKit kit = new LbKit(2);
    private final ExecutorService timeouts = Executors.newSingleThreadExecutor();

    @After
    public void tearDown() {
        kit.close();
        timeouts.shutdownNow();
    }

    interface Call {
        Object run(Connection conn, DatabaseMetaData md) throws Exception;
    }

    /** No metadata call before the timeout: the handle is the write leg's from when it bound. */
    @Test
    public void settersAndMetaDataAnswerAsCoresAfterAWriteTimedOut() throws Exception {
        assertSameAnswers("readWeight=slave:1", KitServer.Fault.DIAL_TIMEOUT, false);
    }

    @Test
    public void settersAndMetaDataAnswerAsCoresAfterAFetchOnTheWriteConnectionTimedOut()
            throws Exception {
        assertSameAnswers("readWeight=master:1", KitServer.Fault.NET_TIMEOUT_ON_FETCH, false);
    }

    /** The write leg failed over before it timed out: the handle is the new leg's. */
    @Test
    public void metaDataAnswersFromTheWriteLegAFailoverBound() throws Exception {
        assertSameAnswers("readWeight=slave:1", KitServer.Fault.DIAL_TIMEOUT, true);
    }

    /** close(): core's NPE, field write and closed metadata stay as they were. */
    @Test
    public void afterCloseTheyAnswerAsCoresClosedConnection() throws Exception {
        final Connection core = coreConnection();
        final Connection lb = kit.open("readWeight=slave:1");
        final DatabaseMetaData coreMd = core.getMetaData();
        final DatabaseMetaData lbMd = lb.getMetaData();
        core.close();
        lb.close();

        assertEquals(answers(core, coreMd), answers(lb, lbMd));
    }

    private void assertSameAnswers(
            final String options, final KitServer.Fault fault, final boolean failOverFirst)
            throws Exception {
        final Connection lb = kit.open(options);
        final DatabaseMetaData lbMd = lb.getMetaData();
        String timedOutNode = kit.rw(1);
        if (failOverFirst) {
            kit.server.fault(kit.rw(1), KitServer.Fault.REFUSE);
            try {
                lb.createStatement().executeUpdate("UPDATE t SET a = 1");
            } catch (SQLException moved) {
                // the write leg moves to node 2; the write is not replayed
            }
            timedOutNode = kit.rw(2);
        }
        final Connection core = coreConnection(timedOutNode);
        final DatabaseMetaData coreMd = core.getMetaData();
        core.setNetworkTimeout(timeouts, 1000);
        lb.setNetworkTimeout(timeouts, 1000);
        kit.server.fault(timedOutNode, fault);
        timeOut(core, fault);
        timeOut(lb, fault);

        assertEquals(answers(core, coreMd), answers(lb, lbMd));
    }

    private static void timeOut(final Connection conn, final KitServer.Fault fault) {
        try {
            if (fault == KitServer.Fault.DIAL_TIMEOUT) {
                conn.createStatement().executeUpdate("UPDATE t SET a = 2");
            } else {
                final ResultSet rs = conn.createStatement().executeQuery("SELECT a FROM t");
                rs.next();
                rs.next(); // the second row is a FETCH
            }
        } catch (SQLException timedOut) {
            return;
        }
        throw new AssertionError("no timeout");
    }

    private static List<String> answers(final Connection conn, final DatabaseMetaData md) {
        final List<String> out = new ArrayList<String>();
        out.add(answer(conn, md, (c, m) -> c.isClosed()));
        out.add(
                answer(
                        conn,
                        md,
                        (c, m) -> run(() -> ((CUBRIDConnection) c).setAutoGeneratedKeys(true))));
        out.add(answer(conn, md, (c, m) -> run(() -> ((CUBRIDConnection) c).setCharset("UTF-8"))));
        out.add(answer(conn, md, (c, m) -> m.getDatabaseProductName()));
        out.add(answer(conn, md, (c, m) -> m.getDriverName()));
        out.add(answer(conn, md, (c, m) -> m.supportsSavepoints()));
        out.add(answer(conn, md, (c, m) -> c.getMetaData() != null));
        return out;
    }

    interface Body {
        void run() throws Exception;
    }

    private static String run(final Body body) throws Exception {
        body.run();
        return "returned";
    }

    private static String answer(
            final Connection conn, final DatabaseMetaData md, final Call call) {
        try {
            return String.valueOf(call.run(conn, md));
        } catch (SQLException failed) {
            return "SQLException " + failed.getErrorCode();
        } catch (Throwable other) {
            return other.getClass().getSimpleName();
        }
    }

    private Connection coreConnection() throws SQLException {
        return coreConnection(kit.rw(1));
    }

    private Connection coreConnection(final String endpointId) throws SQLException {
        return kit.server.getConnection(
                "jdbc:cubrid:" + endpointId + ":kitdb:::", new Properties());
    }
}
