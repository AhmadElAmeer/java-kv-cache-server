package kv.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads requests in the text protocol described in PROTOCOL.md:
 *
 * <pre>
 * line    = verb *(SP arg) CRLF          (at most 1024 bytes before CRLF)
 * SET key ttl_ms bytes CRLF data CRLF
 * CAS key version ttl_ms bytes CRLF data CRLF
 * GET key | DEL key | TTL key | EXPIRE key ttl_ms | INCR key delta | PING | STATS | QUIT
 * </pre>
 *
 * Keys are 1 to 250 printable ASCII characters without spaces.
 */
public final class RequestReader {
    public static final int MAX_LINE = 1024;
    public static final int MAX_KEY = 250;

    private final InputStream in;
    private final int maxValue;
    private final byte[] line = new byte[MAX_LINE + 2];

    public RequestReader(InputStream in, int maxValueBytes) {
        this.in = in;
        this.maxValue = maxValueBytes;
    }

    /** The next request, or null at a clean end of stream (between requests). */
    public Request next() throws IOException, ProtocolException {
        int len = readLine();
        if (len < 0) return null;
        String text = new String(line, 0, len, StandardCharsets.ISO_8859_1);
        String[] t = text.split(" ", -1);
        Request.Command cmd;
        try {
            cmd = Request.Command.valueOf(t[0].toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ProtocolException("unknown command", false);
        }
        return switch (cmd) {
            case PING, STATS, QUIT -> {
                args(t, 0, false);
                yield Request.of(cmd);
            }
            case GET, DEL, TTL -> {
                args(t, 1, false);
                yield new Request(cmd, key(t[1], false), 0, 0, 0, null);
            }
            case EXPIRE -> {
                args(t, 2, false);
                yield new Request(cmd, key(t[1], false), number(t[2], false), 0, 0, null);
            }
            case INCR -> {
                args(t, 2, false);
                yield new Request(cmd, key(t[1], false), 0, 0, signed(t[2]), null);
            }
            case SET -> {
                // From here on a mistake in the header means we can't find the next request.
                args(t, 3, true);
                long ttl = number(t[2], true);
                byte[] data = data(number(t[3], true));
                yield new Request(cmd, key(t[1], false), ttl, 0, 0, data);   // data consumed: a bad key is recoverable
            }
            case CAS -> {
                args(t, 4, true);
                long version = number(t[2], true);
                long ttl = number(t[3], true);
                byte[] data = data(number(t[4], true));
                yield new Request(cmd, key(t[1], false), ttl, version, 0, data);
            }
        };
    }

    private static void args(String[] t, int n, boolean fatal) throws ProtocolException {
        if (t.length != n + 1) throw new ProtocolException("wrong number of arguments", fatal);
    }

    private static String key(String k, boolean fatal) throws ProtocolException {
        if (k.isEmpty() || k.length() > MAX_KEY) throw new ProtocolException("bad key length", fatal);
        for (int i = 0; i < k.length(); i++) {
            char c = k.charAt(i);
            if (c < 0x21 || c > 0x7e) throw new ProtocolException("bad key character", fatal);
        }
        return k;
    }

    /** A non-negative decimal of at most 18 digits (so it can't overflow a long). */
    private static long number(String s, boolean fatal) throws ProtocolException {
        if (s.isEmpty() || s.length() > 18) throw new ProtocolException("bad number", fatal);
        long v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') throw new ProtocolException("bad number", fatal);
            v = v * 10 + (c - '0');
        }
        return v;
    }

    private static long signed(String s) throws ProtocolException {
        return s.startsWith("-") ? -number(s.substring(1), false) : number(s, false);
    }

    private byte[] data(long n) throws IOException, ProtocolException {
        if (n > maxValue) throw new ProtocolException("value too large", true);
        byte[] b = in.readNBytes((int) n);
        if (b.length < n) throw new EOFException("connection closed inside a value");
        int cr = in.read(), lf = cr < 0 ? -1 : in.read();
        if (lf < 0) throw new EOFException("connection closed inside a value");
        if (cr != '\r' || lf != '\n') throw new ProtocolException("value not followed by CRLF", true);
        return b;
    }

    /** Reads up to CRLF into {@code line}; returns its length without CRLF, or -1 at clean EOF. */
    private int readLine() throws IOException, ProtocolException {
        int n = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (n == 0) return -1;
                throw new EOFException("connection closed inside a request line");
            }
            if (b == '\n') {
                if (n == 0 || line[n - 1] != '\r') throw new ProtocolException("line must end with CRLF", true);
                return n - 1;
            }
            if (n == MAX_LINE + 1) throw new ProtocolException("line too long", true);
            line[n++] = (byte) b;
        }
    }
}
