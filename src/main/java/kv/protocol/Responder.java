package kv.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import kv.cache.CasResult;
import kv.cache.Entry;
import kv.cache.KvCache;
import kv.cache.Stats;

/** Executes a request against the cache and produces the reply bytes. */
public final class Responder {
    private final KvCache cache;
    private final java.util.function.Supplier<String> extraStats;

    public Responder(KvCache cache, java.util.function.Supplier<String> extraStats) {
        this.cache = cache;
        this.extraStats = extraStats;
    }

    public static byte[] line(String s) {
        return (s + "\r\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    public static byte[] error(String message) {
        return line("ERR " + message);
    }

    public byte[] respond(Request r) {
        try {
            return switch (r.command()) {
                case PING -> line("PONG");
                case QUIT -> line("BYE");
                case GET -> {
                    Entry e = cache.get(r.key());
                    if (e == null) yield line("NOT_FOUND");
                    var out = new ByteArrayOutputStream(e.value().length + 32);
                    out.writeBytes(line("VALUE " + e.value().length + " " + e.version()));
                    out.writeBytes(e.value());
                    out.writeBytes(line(""));
                    yield out.toByteArray();
                }
                case SET -> line("OK " + cache.set(r.key(), r.data(), r.ttl()));
                case CAS -> {
                    CasResult c = cache.cas(r.key(), r.version(), r.data(), r.ttl());
                    yield switch (c.status()) {
                        case OK -> line("OK " + c.version());
                        case CONFLICT -> line("CONFLICT");
                        case NOT_FOUND -> line("NOT_FOUND");
                    };
                }
                case DEL -> line(cache.delete(r.key()) ? "DELETED" : "NOT_FOUND");
                case EXPIRE -> line(cache.expire(r.key(), r.ttl()) ? "OK" : "NOT_FOUND");
                case TTL -> {
                    long t = cache.ttl(r.key());
                    yield line(t == -2 ? "NOT_FOUND" : "TTL " + t);
                }
                case INCR -> line("INT " + cache.incr(r.key(), r.delta()));
                case STATS -> {
                    Stats s = cache.stats();
                    yield line("STATS hits=" + s.hits() + " misses=" + s.misses() + " evictions=" + s.evictions()
                            + " expirations=" + s.expirations() + " items=" + s.items() + " used_bytes=" + s.usedBytes()
                            + " capacity_bytes=" + s.capacityBytes() + extraStats.get());
                }
            };
        } catch (NumberFormatException e) {
            return error("value is not an integer");
        } catch (ArithmeticException e) {
            return error("integer overflow");
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
    }
}
