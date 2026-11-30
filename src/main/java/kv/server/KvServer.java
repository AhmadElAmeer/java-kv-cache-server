package kv.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import kv.cache.Clock;
import kv.cache.KvCache;
import kv.protocol.ProtocolException;
import kv.protocol.Request;
import kv.protocol.RequestReader;
import kv.protocol.Responder;

/**
 * A TCP server for the cache. One virtual thread per connection (Java 21), so
 * the handler is plain blocking code and thousands of idle connections cost
 * little. Replies to pipelined requests are buffered and flushed only when the
 * client has nothing more waiting, so a batch of requests costs one write.
 */
public final class KvServer implements AutoCloseable {

    public record Config(String host, int port, long capacityBytes, int segments, int maxValueBytes,
                         int maxConnections, int idleTimeoutMs, int sweepIntervalMs) {
        public static Config defaults() {
            return new Config("127.0.0.1", 7379, 64L << 20, 16, 1 << 20, 1024, 300_000, 100);
        }

        public Config withPort(int p) {
            return new Config(host, p, capacityBytes, segments, maxValueBytes, maxConnections, idleTimeoutMs, sweepIntervalMs);
        }

        public Config withCapacity(long c) {
            return new Config(host, port, c, segments, maxValueBytes, maxConnections, idleTimeoutMs, sweepIntervalMs);
        }

        public Config withSegments(int s) {
            return new Config(host, port, capacityBytes, s, maxValueBytes, maxConnections, idleTimeoutMs, sweepIntervalMs);
        }

        public Config withLimits(int maxValue, int maxConns, int idleMs) {
            return new Config(host, port, capacityBytes, segments, maxValue, maxConns, idleMs, sweepIntervalMs);
        }
    }

    private final Config config;
    private final KvCache cache;
    private final Responder responder;
    private final Semaphore slots;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final AtomicLong totalConnections = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong commands = new AtomicLong();
    private ServerSocket listener;
    private Thread acceptor, sweeper;
    private volatile boolean running;

    public KvServer(Config config, Clock clock) {
        this.config = config;
        this.cache = new KvCache(config.capacityBytes(), config.segments(), clock);
        this.responder = new Responder(cache, () -> " connections=" + clients.size()
                + " total_connections=" + totalConnections.get() + " rejected=" + rejected.get()
                + " commands=" + commands.get());
        this.slots = new Semaphore(config.maxConnections());
    }

    public KvCache cache() {
        return cache;
    }

    /** Binds and starts accepting; returns the bound port (useful with port 0). */
    public int start() throws IOException {
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(InetAddress.getByName(config.host()), config.port()), 512);
        running = true;
        acceptor = Thread.ofPlatform().name("kv-acceptor").start(this::acceptLoop);
        sweeper = Thread.ofVirtual().name("kv-sweeper").start(this::sweepLoop);
        return listener.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            Socket s;
            try {
                s = listener.accept();
            } catch (IOException e) {
                if (running) System.err.println("accept failed: " + e.getMessage());
                continue;
            }
            totalConnections.incrementAndGet();
            if (!slots.tryAcquire()) {
                rejected.incrementAndGet();
                Thread.ofVirtual().start(() -> refuse(s));
                continue;
            }
            clients.add(s);
            Thread.ofVirtual().name("kv-conn").start(() -> {
                try {
                    serve(s);
                } finally {
                    clients.remove(s);
                    slots.release();
                    closeQuietly(s);
                }
            });
        }
    }

    private static void refuse(Socket s) {
        try (s) {
            s.getOutputStream().write(Responder.error("server busy"));
        } catch (IOException ignored) {
            // the client went away; nothing to do
        }
    }

    private void serve(Socket s) {
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(config.idleTimeoutMs());
            var in = new BufferedInputStream(s.getInputStream(), 16 * 1024);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16 * 1024);
            var reader = new RequestReader(in, config.maxValueBytes());
            while (running) {
                Request r;
                try {
                    r = reader.next();
                } catch (ProtocolException e) {
                    out.write(Responder.error(e.getMessage()));
                    out.flush();
                    if (e.fatal()) return;
                    continue;
                }
                if (r == null) return;
                commands.incrementAndGet();
                out.write(responder.respond(r));
                if (r.command() == Request.Command.QUIT) {
                    out.flush();
                    return;
                }
                if (in.available() == 0) out.flush();   // no pipelined request waiting
            }
        } catch (SocketTimeoutException | EOFException | SocketException e) {
            // idle timeout, half-sent request or reset by the client: just close
        } catch (IOException e) {
            if (running) System.err.println("connection error: " + e.getMessage());
        }
    }

    private void sweepLoop() {
        while (running) {
            try {
                Thread.sleep(config.sweepIntervalMs());
            } catch (InterruptedException e) {
                return;
            }
            cache.sweep();
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        if (listener != null) listener.close();
        for (Socket s : clients) closeQuietly(s);
        if (sweeper != null) sweeper.interrupt();
        try {
            if (acceptor != null) acceptor.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) throws Exception {
        Config c = Config.defaults();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> c = c.withPort(Integer.parseInt(args[++i]));
                case "--capacity-mb" -> c = c.withCapacity(Long.parseLong(args[++i]) << 20);
                case "--segments" -> c = c.withSegments(Integer.parseInt(args[++i]));
                case "--max-connections" -> c = c.withLimits(c.maxValueBytes(), Integer.parseInt(args[++i]), c.idleTimeoutMs());
                default -> {
                    System.err.println("usage: KvServer [--port N] [--capacity-mb N] [--segments N] [--max-connections N]");
                    System.exit(2);
                }
            }
        }
        KvServer server = new KvServer(c, Clock.SYSTEM);
        int port = server.start();
        System.out.printf("kv-cache listening on %s:%d (capacity %d MiB, %d segments)%n",
                c.host(), port, c.capacityBytes() >> 20, c.segments());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.close();
            } catch (IOException ignored) {
                // shutting down
            }
        }));
        server.acceptor.join();
    }
}
