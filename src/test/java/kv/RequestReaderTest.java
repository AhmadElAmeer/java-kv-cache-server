package kv;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.Test;

import kv.protocol.ProtocolException;
import kv.protocol.Request;
import kv.protocol.Request.Command;
import kv.protocol.RequestReader;

public class RequestReaderTest {
    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    static List<Request> readAll(InputStream in) throws Exception {
        var r = new RequestReader(in, 1 << 20);
        var out = new ArrayList<Request>();
        Request q;
        while ((q = r.next()) != null) out.add(q);
        return out;
    }

    /** An input stream that hands out at most one byte per read call. */
    static InputStream trickle(byte[] data) {
        return new InputStream() {
            int i;

            @Override
            public int read() {
                return i < data.length ? data[i++] & 0xff : -1;
            }

            @Override
            public int read(byte[] buf, int off, int len) {
                if (len == 0) return 0;
                int c = read();
                if (c < 0) return -1;
                buf[off] = (byte) c;
                return 1;
            }
        };
    }

    static final String ALL = "PING\r\nget a\r\nSET k 0 5\r\nhe\r\no\r\nCAS k 7 100 0\r\n\r\nDEL k\r\n"
            + "EXPIRE k 30\r\nTTL k\r\nINCR n -12\r\nSTATS\r\nQUIT\r\n";

    @Test
    public void parsesEveryCommand() throws Exception {
        List<Request> rs = readAll(new ByteArrayInputStream(b(ALL)));
        assertEquals(10, rs.size());
        assertEquals(Command.PING, rs.get(0).command());
        assertEquals(Command.GET, rs.get(1).command());
        assertEquals("a", rs.get(1).key());
        Request set = rs.get(2);
        assertArrayEquals(b("he\r\no"), set.data());   // CRLF inside a value is just data
        Request cas = rs.get(3);
        assertEquals(7, cas.version());
        assertEquals(100, cas.ttl());
        assertEquals(0, cas.data().length);
        assertEquals(30, rs.get(5).ttl());
        assertEquals(-12, rs.get(7).delta());
        assertEquals(Command.QUIT, rs.get(9).command());
    }

    @Test
    public void oneByteReadsGiveTheSameRequests() throws Exception {
        var a = readAll(new ByteArrayInputStream(b(ALL)));
        var t = readAll(trickle(b(ALL)));
        assertEquals(a.size(), t.size());
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i).command(), t.get(i).command());
            assertEquals(a.get(i).key(), t.get(i).key());
        }
    }

    @Test
    public void everyTruncationIsAnEofNotAGarbledRequest() throws Exception {
        byte[] all = b(ALL);
        int full = readAll(new ByteArrayInputStream(all)).size();
        for (int cut = 0; cut < all.length; cut++) {
            var r = new RequestReader(new ByteArrayInputStream(all, 0, cut), 1 << 20);
            int n = 0;
            try {
                while (r.next() != null) n++;
                // A clean end is only possible exactly between requests.
                assertTrue("cut " + cut, n < full);
                assertTrue("cut " + cut, cut == 0 || all[cut - 1] == '\n');
            } catch (EOFException expected) {
                // cut inside a request
            }
        }
    }

    static ProtocolException error(String input) throws IOException {
        try {
            new RequestReader(new ByteArrayInputStream(b(input)), 16).next();
        } catch (ProtocolException e) {
            return e;
        }
        fail("no error for " + input.replace("\r\n", "\\r\\n"));
        return null;
    }

    @Test
    public void recoverableErrors() throws Exception {
        String[] cases = {"FOO\r\n", "GET\r\n", "GET a b\r\n", "EXPIRE a -1\r\n", "EXPIRE a x\r\n",
                "INCR a 1.5\r\n", "GET " + "k".repeat(251) + "\r\n", "GET a\u0001\r\n", "SET bad\u0007key 0 1\r\nx\r\n",
                "PING extra\r\n", "INCR a 1234567890123456789\r\n", "GET \r\n"};
        for (String c : cases) assertTrue(c, !error(c).fatal());
    }

    @Test
    public void fatalErrorsAreTheOnesThatLoseFraming() throws Exception {
        String[] cases = {"SET a 0\r\n", "SET a 0 x\r\nabc\r\n", "SET a 0 3\r\nabcd\r\n", "SET a 0 3\r\nabc\rx",
                "SET a 0 17\r\n",
                "CAS a 1 0\r\n", "GET a\n", "X".repeat(2000) + "\r\n", "SET a -1 3\r\nabc\r\n"};
        for (String c : cases) assertTrue(c, error(c).fatal());
    }

    @Test
    public void aRecoverableErrorLeavesTheStreamAtTheNextRequest() throws Exception {
        var r = new RequestReader(new ByteArrayInputStream(b("NOPE\r\nSET bad\u0001 0 2\r\nhi\r\nGET a\r\n")), 1 << 20);
        for (int i = 0; i < 2; i++) {
            try {
                r.next();
                fail();
            } catch (ProtocolException e) {
                assertTrue(!e.fatal());
            }
        }
        assertEquals("a", r.next().key());
        assertNull(r.next());
    }

    @Test
    public void lineLengthLimitIsExact() throws Exception {
        String ok = "GET " + "k".repeat(RequestReader.MAX_LINE - 4);       // 1024 bytes before CRLF
        assertEquals(RequestReader.MAX_LINE, ok.length());
        ProtocolException e = error(ok + "\r\n");                          // key too long, but line fine
        assertTrue(!e.fatal());
        assertTrue(error(ok + "k\r\n").fatal());                           // 1025 bytes
    }

    @Test
    public void randomBytesNeverCrashTheReader() {
        Random rnd = new Random(42);
        String alphabet = "GETSETCASDELINCR 0123456789\r\n\r\nk-\u0000ÿ";
        for (int trial = 0; trial < 20_000; trial++) {
            byte[] data = new byte[rnd.nextInt(80)];
            for (int i = 0; i < data.length; i++)
                data[i] = rnd.nextInt(4) == 0 ? (byte) rnd.nextInt(256) : (byte) alphabet.charAt(rnd.nextInt(alphabet.length()));
            var r = new RequestReader(new ByteArrayInputStream(data), 64);
            int guard = 0;
            try {
                while (guard++ < 1000) {
                    try {
                        if (r.next() == null) break;
                    } catch (ProtocolException e) {
                        if (e.fatal()) break;
                    }
                }
            } catch (IOException e) {
                // EOF inside a request: fine
            } catch (RuntimeException e) {
                throw new AssertionError("trial " + trial + " crashed on " + java.util.Arrays.toString(data), e);
            }
            assertTrue("reader must always make progress", guard < 1000);
        }
    }
}
