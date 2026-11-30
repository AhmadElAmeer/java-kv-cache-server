package kv.client;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** A blocking client for one connection. Not thread-safe; use one per thread. */
public final class KvClient implements AutoCloseable {
    /** A value with the version needed for {@link #cas}. */
    public record Versioned(byte[] value, long version) {
        public String text() {
            return new String(value, StandardCharsets.UTF_8);
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    public KvClient(String host, int port) throws IOException {
        socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        in = new BufferedInputStream(socket.getInputStream());
        out = new BufferedOutputStream(socket.getOutputStream());
    }

    public String ping() {
        return call("PING");
    }

    public Versioned get(String key) {
        String r = call("GET " + key);
        if (r.equals("NOT_FOUND")) return null;
        String[] t = expect(r, "VALUE", 3);
        try {
            byte[] v = in.readNBytes(Integer.parseInt(t[1]));
            if (in.read() != '\r' || in.read() != '\n') throw new KvException("bad value terminator");
            return new Versioned(v, Long.parseLong(t[2]));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String getText(String key) {
        Versioned v = get(key);
        return v == null ? null : v.text();
    }

    public long set(String key, byte[] value, long ttlMs) {
        return Long.parseLong(expect(callWithData("SET " + key + " " + ttlMs + " " + value.length, value), "OK", 2)[1]);
    }

    public long set(String key, String value) {
        return set(key, value.getBytes(StandardCharsets.UTF_8), 0);
    }

    /** Returns the new version, or -1 on a version conflict, or -2 if the key is missing. */
    public long cas(String key, long version, byte[] value, long ttlMs) {
        String r = callWithData("CAS " + key + " " + version + " " + ttlMs + " " + value.length, value);
        if (r.equals("CONFLICT")) return -1;
        if (r.equals("NOT_FOUND")) return -2;
        return Long.parseLong(expect(r, "OK", 2)[1]);
    }

    public boolean delete(String key) {
        return check(call("DEL " + key), "DELETED");
    }

    public boolean expire(String key, long ttlMs) {
        return check(call("EXPIRE " + key + " " + ttlMs), "OK");
    }

    /** Remaining ms, -1 for no expiry, -2 if missing. */
    public long ttl(String key) {
        String r = call("TTL " + key);
        return r.equals("NOT_FOUND") ? -2 : Long.parseLong(expect(r, "TTL", 2)[1]);
    }

    public long incr(String key, long delta) {
        return Long.parseLong(expect(call("INCR " + key + " " + delta), "INT", 2)[1]);
    }

    public java.util.Map<String, Long> stats() {
        String[] t = expect(call("STATS"), "STATS", -1);
        var m = new java.util.LinkedHashMap<String, Long>();
        for (int i = 1; i < t.length; i++) {
            String[] kv = t[i].split("=", 2);
            m.put(kv[0], Long.parseLong(kv[1]));
        }
        return m;
    }

    /** Sends raw bytes and returns the next reply line (for tests and the CLI). */
    public String raw(byte[] bytes) {
        try {
            out.write(bytes);
            out.flush();
            return readLine();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String readLine() throws IOException {
        var b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) throw new EOFException("connection closed");
            b.write(c);
        }
        byte[] line = b.toByteArray();
        if (line.length == 0 || line[line.length - 1] != '\r') throw new KvException("reply without CRLF");
        return new String(line, 0, line.length - 1, StandardCharsets.ISO_8859_1);
    }

    private String call(String line) {
        return raw((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    private String callWithData(String line, byte[] data) {
        var b = new ByteArrayOutputStream(line.length() + data.length + 4);
        b.writeBytes((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        b.writeBytes(data);
        b.writeBytes(new byte[]{'\r', '\n'});
        return raw(b.toByteArray());
    }

    private static boolean check(String reply, String yes) {
        if (reply.equals(yes)) return true;
        if (reply.equals("NOT_FOUND")) return false;
        throw error(reply);
    }

    private static String[] expect(String reply, String word, int parts) {
        String[] t = reply.split(" ");
        if (!t[0].equals(word) || (parts > 0 && t.length != parts)) throw error(reply);
        return t;
    }

    private static KvException error(String reply) {
        return new KvException(reply.startsWith("ERR ") ? reply.substring(4) : "unexpected reply: " + reply);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
