package kv.cache;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.PriorityQueue;
import java.util.function.LongSupplier;

/**
 * One LRU cache with a memory budget and per-key expiry. Not thread-safe:
 * {@link KvCache} puts each segment behind its own lock.
 *
 * <p>Rules (the reference model in the tests follows the same ones):
 * <ul>
 *   <li>An entry costs {@code utf8(key) + value.length + OVERHEAD} bytes; the
 *       total never exceeds the capacity after an operation returns.</li>
 *   <li>An entry with {@code expiresAt != 0} is gone once {@code now >= expiresAt}.
 *       Expired entries are removed lazily on access, by {@link #sweep}, and
 *       before any live entry is evicted.</li>
 *   <li>A GET hit, SET, INCR and a successful CAS make the key the most recently
 *       used. TTL, EXPIRE and a failed CAS do not change the order.</li>
 *   <li>When space is needed, the least recently used entries are evicted.</li>
 * </ul>
 * Recency is a doubly linked list threaded through the hash map's nodes, so
 * every operation is O(1) apart from expiry bookkeeping (O(log n), a heap).
 */
public final class LruSegment {
    /** Bytes charged per entry on top of key and value: object headers, links, map slot. */
    public static final int OVERHEAD = 64;

    private static final class Node {
        final String key;
        final int keyBytes;
        byte[] value;
        long version;
        long expiresAt;
        Node prev, next;

        Node(String key, int keyBytes) {
            this.key = key;
            this.keyBytes = keyBytes;
        }

        long size() {
            return (long) keyBytes + value.length + OVERHEAD;
        }
    }

    /** A pending expiry; stale if the key was rewritten since (version differs). */
    private record Deadline(long at, String key, long version) {
    }

    private final long capacity;
    private final Clock clock;
    private final LongSupplier versions;
    private final HashMap<String, Node> map = new HashMap<>();
    private final Node head = new Node(null, 0);   // sentinel: head.next is the most recent
    private final PriorityQueue<Deadline> deadlines =
            new PriorityQueue<>((a, b) -> Long.compare(a.at, b.at));
    private long used;
    private long hits, misses, evictions, expirations;

    public LruSegment(long capacityBytes, Clock clock, LongSupplier versions) {
        if (capacityBytes <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacityBytes;
        this.clock = clock;
        this.versions = versions;
        head.prev = head.next = head;
    }

    public static long sizeOf(String key, int valueLength) {
        return (long) key.getBytes(StandardCharsets.UTF_8).length + valueLength + OVERHEAD;
    }

    // ------------------------------------------------------------ list helpers

    private void unlink(Node n) {
        n.prev.next = n.next;
        n.next.prev = n.prev;
    }

    private void pushFront(Node n) {
        n.next = head.next;
        n.prev = head;
        head.next.prev = n;
        head.next = n;
    }

    private void touch(Node n) {
        unlink(n);
        pushFront(n);
    }

    private void remove(Node n) {
        unlink(n);
        map.remove(n.key);
        used -= n.size();
    }

    private boolean expired(Node n, long now) {
        return n.expiresAt != 0 && now >= n.expiresAt;
    }

    /** The live node for key, removing it first if it has expired. */
    private Node live(String key, long now) {
        Node n = map.get(key);
        if (n != null && expired(n, now)) {
            remove(n);
            expirations++;
            return null;
        }
        return n;
    }

    private long deadline(long now, long ttlMs) {
        if (ttlMs < 0) throw new IllegalArgumentException("ttl must be >= 0");
        if (ttlMs == 0) return 0;
        long at = now + ttlMs;
        return at <= 0 ? Long.MAX_VALUE : at;   // saturate on overflow
    }

    private void schedule(Node n) {
        if (n.expiresAt != 0) deadlines.add(new Deadline(n.expiresAt, n.key, n.version));
        if (deadlines.size() > 2 * map.size() + 64) {      // drop stale deadlines now and then
            deadlines.removeIf(d -> {
                Node m = map.get(d.key);
                return m == null || m.version != d.version || m.expiresAt != d.at;
            });
        }
    }

    // ------------------------------------------------------------ operations

    public Entry get(String key) {
        Node n = live(key, clock.millis());
        if (n == null) {
            misses++;
            return null;
        }
        hits++;
        touch(n);
        return new Entry(n.value, n.version, n.expiresAt);
    }

    /** Stores the value; returns its new version. ttlMs = 0 means no expiry. */
    public long set(String key, byte[] value, long ttlMs) {
        long now = clock.millis();
        long size = sizeOf(key, value.length);
        if (size > capacity) throw new IllegalArgumentException("entry larger than the cache");
        long at = deadline(now, ttlMs);
        Node n = live(key, now);
        if (n == null) {
            n = new Node(key, (int) (size - value.length - OVERHEAD));
            n.value = value;
            map.put(key, n);
            pushFront(n);
            used += n.size();
        } else {
            used += value.length - n.value.length;
            n.value = value;
            touch(n);
        }
        n.version = versions.getAsLong();
        n.expiresAt = at;
        schedule(n);
        makeRoom(n);
        return n.version;
    }

    public boolean delete(String key) {
        Node n = live(key, clock.millis());
        if (n == null) return false;
        remove(n);
        return true;
    }

    /** Sets a new TTL (0 removes it). Returns false if the key doesn't exist. */
    public boolean expire(String key, long ttlMs) {
        long now = clock.millis();
        long at = deadline(now, ttlMs);
        Node n = live(key, now);
        if (n == null) return false;
        n.expiresAt = at;
        schedule(n);
        return true;
    }

    /** Remaining time to live in ms; -1 if the key never expires, -2 if it doesn't exist. */
    public long ttl(String key) {
        long now = clock.millis();
        Node n = live(key, now);
        if (n == null) return -2;
        return n.expiresAt == 0 ? -1 : n.expiresAt - now;
    }

    /**
     * Adds delta to a decimal integer value; a missing key counts as 0 and is
     * created without expiry. An existing TTL is kept.
     *
     * @throws NumberFormatException if the value isn't a decimal long
     * @throws ArithmeticException   on overflow
     */
    public long incr(String key, long delta) {
        long now = clock.millis();
        Node n = live(key, now);
        long current = n == null ? 0 : parseCanonical(n.value);
        long next = Math.addExact(current, delta);
        byte[] bytes = Long.toString(next).getBytes(StandardCharsets.US_ASCII);
        long ttlLeft = n == null || n.expiresAt == 0 ? 0 : n.expiresAt - now;
        set(key, bytes, ttlLeft);
        return next;
    }

    private static long parseCanonical(byte[] v) {
        // Long.parseLong accepts "+5" and "007"; INCR only accepts what it would itself write.
        String s = new String(v, StandardCharsets.ISO_8859_1);
        long x = Long.parseLong(s);
        if (!s.equals(Long.toString(x))) throw new NumberFormatException("not an integer");
        return x;
    }

    /** Writes only if the key exists and its version still equals expectedVersion. */
    public CasResult cas(String key, long expectedVersion, byte[] value, long ttlMs) {
        Node n = live(key, clock.millis());
        if (n == null) return CasResult.NOT_FOUND;
        if (n.version != expectedVersion) return CasResult.CONFLICT;
        return new CasResult(CasResult.Status.OK, set(key, value, ttlMs));
    }

    /** Removes every entry whose deadline has passed; returns how many. */
    public int sweep() {
        long now = clock.millis();
        int removed = 0;
        while (!deadlines.isEmpty() && deadlines.peek().at <= now) {
            Deadline d = deadlines.poll();
            Node n = map.get(d.key);
            if (n != null && n.version == d.version && n.expiresAt == d.at && expired(n, now)) {
                remove(n);
                expirations++;
                removed++;
            }
        }
        return removed;
    }

    private void makeRoom(Node keep) {
        if (used <= capacity) return;
        sweep();
        while (used > capacity) {
            Node lru = head.prev;
            if (lru == keep) throw new IllegalStateException("unreachable: entry fits by construction");
            remove(lru);
            evictions++;
        }
    }

    public Stats stats() {
        return new Stats(hits, misses, evictions, expirations, map.size(), used, capacity);
    }

    /** Keys from most to least recently used (for tests and debugging). */
    public java.util.List<String> keysByRecency() {
        var out = new java.util.ArrayList<String>(map.size());
        for (Node n = head.next; n != head; n = n.next) out.add(n.key);
        return out;
    }

    public void clear() {
        map.clear();
        deadlines.clear();
        head.prev = head.next = head;
        used = 0;
    }
}
