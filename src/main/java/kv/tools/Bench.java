package kv.tools;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;

import kv.cache.Clock;
import kv.client.KvClient;
import kv.server.KvServer;

/**
 * Load generator. Starts an in-process server (or uses --host/--port), preloads
 * the keys, then runs closed-loop clients for a fixed time and reports
 * throughput and latency percentiles. With --pipeline N each client sends N
 * GETs before reading the N replies.
 */
public final class Bench {
    public static void main(String[] args) throws Exception {
        int clients = 8, seconds = 5, keys = 10_000, valueSize = 100, segments = 16, pipeline = 1;
        double reads = 0.9;
        String host = null;
        int port = 0;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--clients" -> clients = Integer.parseInt(args[++i]);
                case "--seconds" -> seconds = Integer.parseInt(args[++i]);
                case "--keys" -> keys = Integer.parseInt(args[++i]);
                case "--value" -> valueSize = Integer.parseInt(args[++i]);
                case "--reads" -> reads = Double.parseDouble(args[++i]);
                case "--segments" -> segments = Integer.parseInt(args[++i]);
                case "--pipeline" -> pipeline = Integer.parseInt(args[++i]);
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        KvServer server = null;
        if (host == null) {
            server = new KvServer(KvServer.Config.defaults().withPort(0).withSegments(segments)
                    .withCapacity(256L << 20), Clock.SYSTEM);
            port = server.start();
            host = "127.0.0.1";
        }
        byte[] value = new byte[valueSize];
        Arrays.fill(value, (byte) 'x');
        try (var c = new KvClient(host, port)) {
            for (int k = 0; k < keys; k++) c.set("key:" + k, value, 0);
        }
        final String h = host;
        final int p = port, ks = keys, pl = pipeline;
        final double rd = reads;
        var results = new ArrayList<long[]>();
        var start = new CountDownLatch(1);
        var threads = new ArrayList<Thread>();
        long deadline[] = new long[1];
        for (int t = 0; t < clients; t++) {
            long[][] slot = new long[1][];
            final int seed = t;
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                    slot[0] = pl > 1 ? runPipelined(h, p, ks, pl, deadline[0], seed)
                            : runSimple(h, p, ks, value, rd, deadline[0], seed);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                synchronized (results) {
                    results.add(slot[0]);
                }
            }));
        }
        deadline[0] = System.nanoTime() + seconds * 1_000_000_000L;
        long t0 = System.nanoTime();
        start.countDown();
        for (Thread t : threads) t.join();
        double elapsed = (System.nanoTime() - t0) / 1e9;
        long[] all = results.stream().flatMapToLong(Arrays::stream).sorted().toArray();
        System.out.printf("clients=%d segments=%d pipeline=%d reads=%.0f%% keys=%d value=%dB%n",
                clients, segments, pipeline, reads * 100, keys, valueSize);
        System.out.printf("ops=%d  throughput=%.0f ops/s  latency us: p50=%.1f p99=%.1f p99.9=%.1f%n",
                all.length, all.length / elapsed, pct(all, 0.50), pct(all, 0.99), pct(all, 0.999));
        if (server != null) server.close();
    }

    static double pct(long[] sorted, double q) {
        if (sorted.length == 0) return Double.NaN;
        return sorted[Math.min(sorted.length - 1, (int) (q * sorted.length))] / 1000.0;
    }

    /** One request at a time; returns each operation's latency in ns. */
    static long[] runSimple(String host, int port, int keys, byte[] value, double reads, long deadline, int seed)
            throws IOException {
        var lat = new LongList();
        var r = new Random(seed);
        try (var c = new KvClient(host, port)) {
            while (System.nanoTime() < deadline) {
                String k = "key:" + r.nextInt(keys);
                long t = System.nanoTime();
                if (r.nextDouble() < reads) c.get(k);
                else c.set(k, value, 0);
                lat.add(System.nanoTime() - t);
            }
        }
        return lat.toArray();
    }

    /** Batches of GETs; each request's latency is its batch's round trip divided by the batch size. */
    static long[] runPipelined(String host, int port, int keys, int depth, long deadline, int seed) throws IOException {
        var lat = new LongList();
        var r = new Random(seed);
        try (Socket s = new Socket(host, port)) {
            s.setTcpNoDelay(true);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
            InputStream in = new BufferedInputStream(s.getInputStream(), 64 * 1024);
            while (System.nanoTime() < deadline) {
                long t = System.nanoTime();
                for (int i = 0; i < depth; i++)
                    out.write(("GET key:" + r.nextInt(keys) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                for (int i = 0; i < depth; i++) skipReply(in);
                long per = (System.nanoTime() - t) / depth;
                for (int i = 0; i < depth; i++) lat.add(per);
            }
        }
        return lat.toArray();
    }

    private static void skipReply(InputStream in) throws IOException {
        var sb = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) throw new IOException("closed");
            sb.append((char) c);
        }
        String line = sb.toString().trim();
        if (line.startsWith("VALUE ")) {
            int n = Integer.parseInt(line.split(" ")[1]);
            in.skipNBytes(n + 2);
        } else if (!line.equals("NOT_FOUND")) {
            throw new IOException("unexpected reply " + line);
        }
    }

    static final class LongList {
        long[] a = new long[1 << 16];
        int n;

        void add(long v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        long[] toArray() {
            return Arrays.copyOf(a, n);
        }
    }
}
