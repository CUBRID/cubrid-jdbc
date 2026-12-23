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

package cubrid.jdbc.lb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.lb.config.Endpoint;
import cubrid.jdbc.lb.config.EndpointTopology;
import cubrid.jdbc.lb.config.LoadBalanceSettings;
import cubrid.jdbc.lb.connection.ConnectionTestAccess;
import cubrid.jdbc.lb.state.SharedSelectorState;
import cubrid.jdbc.lb.statement.FakePhysicalPreparedStatement;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.Before;
import org.junit.Test;

/** A stream set as a LOB parameter is copied to a LOB that the write leg makes, and that binds. */
public final class LobStreamParameterTest {

    private final ByteArrayOutputStream blobContent = new ByteArrayOutputStream();

    private final StringWriter clobContent = new StringWriter();

    private final Blob blob = lob(Blob.class, "setBinaryStream", blobContent);

    private final Clob clob = lob(Clob.class, "setCharacterStream", clobContent);

    private final Map<Object, Object> executed = new HashMap<>();

    private int freed;

    private PreparedStatement statement;

    @Before
    public void prepare() throws SQLException {
        EndpointTopology topology =
                new EndpointTopology(
                        new Endpoint("rw", 33000),
                        Collections.singletonList(new Endpoint("ro", 33001)),
                        Collections.emptyList());
        LoadBalanceSettings settings = LbTestSettings.forTopology(topology);
        LoadBalanceConnection connection = new LoadBalanceConnection(settings);
        connection.setConnectionManager(
                ConnectionTestAccess.newSessionPhysicalConnManager(
                        "jdbc:cubrid:loadbalance://rw:33000/testdb",
                        new Properties(),
                        settings,
                        (url, info) ->
                                url.contains("rw:33000")
                                        ? new WriteLeg()
                                        : new FakePhysicalConnection()));
        connection.setSharedSelectorState(new SharedSelectorState());
        connection.initSessionBindings(topology);
        statement = connection.prepareStatement("INSERT INTO t VALUES (?, ?)");
    }

    @Test
    public void theWholeStreamIsBound() throws Exception {
        statement.setBlob(1, new ByteArrayInputStream(new byte[] {1, 2, 3}));
        statement.setClob(2, new StringReader("abc"));
        statement.executeUpdate();

        assertArrayEquals(new byte[] {1, 2, 3}, blobContent.toByteArray());
        assertEquals("abc", clobContent.toString());
        assertSame(blob, executed.get(1));
        assertSame(clob, executed.get(2));
    }

    @Test
    public void aStreamIsReadUpToItsLength() throws Exception {
        InputStream bytes = new ByteArrayInputStream(new byte[] {1, 2, 3, 4});
        Reader chars = new StringReader("abcd");

        statement.setBlob(1, bytes, 3);
        statement.setClob(2, chars, 3);

        assertArrayEquals(new byte[] {1, 2, 3}, blobContent.toByteArray());
        assertEquals("abc", clobContent.toString());
        assertEquals(4, bytes.read());
        assertEquals('d', chars.read());
    }

    @Test
    public void aNullStreamBindsNull() throws Exception {
        statement.setBlob(1, (InputStream) null);
        statement.setClob(2, (Reader) null);
        statement.executeUpdate();

        assertTrue(executed.containsKey(1));
        assertTrue(executed.containsKey(2));
        assertNull(executed.get(1));
        assertNull(executed.get(2));
    }

    @Test
    public void aNegativeLengthIsRefused() {
        InputStream bytes = new ByteArrayInputStream(new byte[] {1});
        Reader chars = new StringReader("a");

        assertThrows(SQLException.class, () -> statement.setBlob(1, bytes, -1));
        assertThrows(SQLException.class, () -> statement.setClob(2, chars, -1));
    }

    @Test
    public void aStreamThatFailsIsTheCause() {
        IOException failure = new IOException("the disk broke");
        InputStream bytes =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw failure;
                    }
                };
        Reader chars =
                new Reader() {
                    @Override
                    public int read(char[] buffer, int offset, int length) throws IOException {
                        throw failure;
                    }

                    @Override
                    public void close() {}
                };

        SQLException forBlob = assertThrows(SQLException.class, () -> statement.setBlob(1, bytes));
        SQLException forClob = assertThrows(SQLException.class, () -> statement.setClob(2, chars));

        assertSame(failure, forBlob.getCause());
        assertSame(failure, forClob.getCause());
        assertEquals(2, freed);
    }

    /** A LOB of this type whose stream, which this method opens, writes to {@code content}. */
    private <T> T lob(Class<T> type, String openStream, Object content) {
        return type.cast(
                Proxy.newProxyInstance(
                        type.getClassLoader(),
                        new Class<?>[] {type},
                        (proxy, method, args) -> {
                            if (openStream.equals(method.getName())) {
                                return content;
                            }
                            if ("free".equals(method.getName())) {
                                freed++;
                            }
                            return null;
                        }));
    }

    /** Makes the two LOBs, and records the parameters that its statement runs with. */
    private final class WriteLeg extends FakePhysicalConnection {
        @Override
        protected Object dispatch(String name, Object[] args) {
            if ("createBlob".equals(name)) {
                return blob;
            }
            if ("createClob".equals(name)) {
                return clob;
            }
            if ("prepareStatement".equals(name)) {
                return new RecordingStatement();
            }
            return null;
        }
    }

    private final class RecordingStatement extends FakePhysicalPreparedStatement {
        private final Map<Object, Object> parameters = new HashMap<>();

        @Override
        protected Object dispatch(String name, Object[] args) {
            if ("setBlob".equals(name) || "setClob".equals(name)) {
                parameters.put(args[0], args[1]);
            }
            if ("clearParameters".equals(name)) {
                parameters.clear();
            }
            if ("executeUpdate".equals(name)) {
                executed.putAll(parameters);
            }
            return null;
        }
    }
}
