package kv.protocol;

/**
 * A parsed request. Which fields are meaningful depends on the command:
 * {@code ttl} for SET, CAS and EXPIRE; {@code version} for CAS; {@code delta}
 * for INCR; {@code data} for SET and CAS.
 */
public record Request(Command command, String key, long ttl, long version, long delta, byte[] data) {
    public enum Command { PING, GET, SET, CAS, DEL, EXPIRE, TTL, INCR, STATS, QUIT }

    static Request of(Command c) {
        return new Request(c, null, 0, 0, 0, null);
    }
}
