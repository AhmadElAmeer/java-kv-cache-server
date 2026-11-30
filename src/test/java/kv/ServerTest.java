package kv;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Random;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import kv.client.KvClient;
import kv.client.KvException;
import kv.server.KvServer;

public class ServerTest {
    /** A server that stops replying should fail a test, not hang the build. */
    @Rule
    public final Timeout timeout = Timeout.seconds(20);

    final ManualClock clock = new ManualClock();
    KvServer server;
    int port;

    int start(KvServer.Config c) throws IOException {
        server = new KvServer(c, clock);
        port = server.start();
        return port;
    }

    int start() throws IOException {
        return start(KvServer.Config.defaults().withPort(0).withCapacity(1 << 20).withSegments(4));
    }

    @After
    public void stop() throws IOException {
        if (server != null) server.close();
    }

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Reads everything the server sends until it closes the connection. */
    static String readToClose(InputStream in) throws IOException {
        return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    @Test
    public void everyCommandOverTheNetwork() throws Exception {
        start();
        try (var c = new KvClient("127.0.0.1", port)) {
            assertEquals("PONG", c.ping());
            assertNull(c.get("a"));
            long v = c.set("a", "hello");
            KvClient.Versioned got = c.get("a");
            assertEquals("hello", got.text());
            assertEquals(v, got.version());
            assertEquals(-1, c.cas("a", v + 1000, b("x"), 0));
            long v2 = c.cas("a", v, b("world"), 0);
            assertTrue(v2 > v);
            assertEquals(-2, c.cas("zz", 1, b("x"), 0));
            assertEquals(-1, c.ttl("a"));
            assertTrue(c.expire("a", 500));
            assertEquals(500, c.ttl("a"));
            clock.advance(500);
            assertNull(c.get("a"));
            assertEquals(-2, c.ttl("a"));
            assertEquals(7, c.incr("n", 7));
            assertEquals(4, c.incr("n", -3));
            c.set("s", "text");
            KvException e = assertThrows(KvException.class, () -> c.incr("s", 1));
            assertEquals("value is not an integer", e.getMessage());
            assertTrue(c.delete("n"));
            assertTrue(!c.delete("n"));
            var stats = c.stats();
            assertEquals(1L, (long) stats.get("connections"));
            assertTrue(stats.get("commands") >= 18);
            assertEquals(1L, (long) stats.get("expirations"));
        }
    }

    @Test
    public void binaryValuesSurviveIntact() throws Exception {
        start();
        byte[] v = new byte[100_000];
        new Random(1).nextBytes(v);
        v[10] = '\r';
        v[11] = '\n';
        try (var c = new KvClient("127.0.0.1", port)) {
            c.set("bin", v, 0);
            assertArrayEquals(v, c.get("bin").value());
            c.set("empty", new byte[0], 0);
            assertEquals(0, c.get("empty").value().length);
        }
    }

    @Test
    public void pipelinedRequestsAreAnsweredInOrder() throws Exception {
        start();
        var req = new ByteArrayOutputStream();
        var want = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            req.writeBytes(b("INCR p 1\r\n"));
            want.append("INT ").append(i + 1).append("\r\n");
        }
        req.writeBytes(b("QUIT\r\n"));
        want.append("BYE\r\n");
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.getOutputStream().write(req.toByteArray());   // all 2001 requests in one write
            assertEquals(want.toString(), readToClose(s.getInputStream()));
        }
    }

    @Test
    public void recoverableErrorsKeepTheConnectionFatalOnesCloseIt() throws Exception {
        start();
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.getOutputStream().write(b("BOGUS\r\nGET\r\nPING\r\nSET a 0 x\r\nPING\r\n"));
            assertEquals("ERR unknown command\r\nERR wrong number of arguments\r\nPONG\r\nERR bad number\r\n",
                    readToClose(s.getInputStream()));      // the last PING is never read
        }
        try (var c = new KvClient("127.0.0.1", port)) {     // the server is fine
            assertEquals("PONG", c.ping());
        }
    }

    @Test
    public void oversizeValuesAreRejected() throws Exception {
        start(KvServer.Config.defaults().withPort(0).withCapacity(4096).withSegments(1).withLimits(10_000, 16, 60_000));
        try (var c = new KvClient("127.0.0.1", port)) {
            // Fits the protocol limit but not the cache: recoverable.
            KvException e = assertThrows(KvException.class, () -> c.set("big", new byte[5000], 0));
            assertEquals("entry larger than the cache", e.getMessage());
            assertEquals("PONG", c.ping());
        }
        try (Socket s = new Socket("127.0.0.1", port)) {      // beyond the protocol limit: fatal
            s.getOutputStream().write(b("SET big 0 20000\r\n"));
            assertEquals("ERR value too large\r\n", readToClose(s.getInputStream()));
        }
    }

    @Test
    public void connectionLimitAndIdleTimeout() throws Exception {
        start(KvServer.Config.defaults().withPort(0).withCapacity(1 << 20).withSegments(1).withLimits(1 << 20, 2, 300));
        try (var a = new KvClient("127.0.0.1", port); var b = new KvClient("127.0.0.1", port)) {
            assertEquals("PONG", a.ping());
            assertEquals("PONG", b.ping());
            try (Socket third = new Socket("127.0.0.1", port)) {
                assertEquals("ERR server busy\r\n", readToClose(third.getInputStream()));
            }
            Thread.sleep(700);                                    // both idle past the timeout
            assertThrows(Exception.class, () -> a.ping());
        }
        Thread.sleep(100);
        try (var c = new KvClient("127.0.0.1", port)) {          // slots were released
            assertEquals("PONG", c.ping());
            assertEquals(1L, (long) c.stats().get("rejected"));
        }
    }

    @Test
    public void backgroundSweeperReclaimsExpiredKeys() throws Exception {
        start();
        try (var c = new KvClient("127.0.0.1", port)) {
            for (int i = 0; i < 100; i++) c.set("t" + i, b("v"), 50);
            c.set("keep", "v");
            assertEquals(101L, (long) c.stats().get("items"));
            clock.advance(50);
            long deadline = System.currentTimeMillis() + 5000;
            while (c.stats().get("items") != 1 && System.currentTimeMillis() < deadline) Thread.sleep(20);
            var s = c.stats();
            assertEquals(1L, (long) s.get("items"));
            assertEquals(100L, (long) s.get("expirations"));
        }
    }

    @Test
    public void manyClientsIncrementingConcurrently() throws Exception {
        start();
        var threads = new ArrayList<Thread>();
        var errors = new java.util.concurrent.atomic.AtomicInteger();
        for (int t = 0; t < 16; t++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try (var c = new KvClient("127.0.0.1", port)) {
                    for (int i = 0; i < 500; i++) c.incr("shared", 1);
                } catch (Exception e) {
                    errors.incrementAndGet();
                }
            }));
        }
        for (Thread t : threads) t.join();
        assertEquals(0, errors.get());
        try (var c = new KvClient("127.0.0.1", port)) {
            assertEquals("8000", c.getText("shared"));
        }
    }

    @Test
    public void closingTheServerDisconnectsClients() throws Exception {
        start();
        var c = new KvClient("127.0.0.1", port);
        assertEquals("PONG", c.ping());
        server.close();
        assertThrows(Exception.class, () -> c.ping());
        assertThrows(IOException.class, () -> new Socket("127.0.0.1", port).close());
        c.close();
        server = null;
    }
}
