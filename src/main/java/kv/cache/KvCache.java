package kv.cache;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A thread-safe cache made of independent {@link LruSegment}s, each behind its
 * own lock. A key always lives in the same segment (chosen by its hash), so
 * every single-key operation is atomic. With several segments the eviction
 * order is LRU within each segment rather than globally: that is the price
 * of less lock contention, and the README measures both sides of it.
 */
public final class KvCache {
    private final LruSegment[] segments;
    private final ReentrantLock[] locks;
    private final int mask;

    public KvCache(long capacityBytes, int segmentCount, Clock clock) {
        if (segmentCount < 1 || Integer.bitCount(segmentCount) != 1)
            throw new IllegalArgumentException("segment count must be a power of two");
        if (capacityBytes < segmentCount) throw new IllegalArgumentException("capacity too small");
        AtomicLong versions = new AtomicLong();
        segments = new LruSegment[segmentCount];
        locks = new ReentrantLock[segmentCount];
        for (int i = 0; i < segmentCount; i++) {
            segments[i] = new LruSegment(capacityBytes / segmentCount, clock, versions::incrementAndGet);
            locks[i] = new ReentrantLock();
        }
        mask = segmentCount - 1;
    }

    public int segmentOf(String key) {
        int h = key.hashCode();
        h ^= h >>> 16;           // mix high bits down, like HashMap
        return h & mask;
    }

    private <T> T locked(String key, java.util.function.Function<LruSegment, T> op) {
        int i = segmentOf(key);
        locks[i].lock();
        try {
            return op.apply(segments[i]);
        } finally {
            locks[i].unlock();
        }
    }

    public Entry get(String key) { return locked(key, s -> s.get(key)); }

    public long set(String key, byte[] value, long ttlMs) { return locked(key, s -> s.set(key, value, ttlMs)); }

    public boolean delete(String key) { return locked(key, s -> s.delete(key)); }

    public boolean expire(String key, long ttlMs) { return locked(key, s -> s.expire(key, ttlMs)); }

    public long ttl(String key) { return locked(key, s -> s.ttl(key)); }

    public long incr(String key, long delta) { return locked(key, s -> s.incr(key, delta)); }

    public CasResult cas(String key, long version, byte[] value, long ttlMs) {
        return locked(key, s -> s.cas(key, version, value, ttlMs));
    }

    /** Largest value that fits for this key (the segment's capacity minus overhead). */
    public long segmentCapacity() { return segments[0].stats().capacityBytes(); }

    public int sweep() {
        int n = 0;
        for (int i = 0; i < segments.length; i++) n += eachLocked(i, LruSegment::sweep);
        return n;
    }

    public Stats stats() {
        Stats total = new Stats(0, 0, 0, 0, 0, 0, 0);
        for (int i = 0; i < segments.length; i++) total = total.plus(eachLocked(i, LruSegment::stats));
        return total;
    }

    public void clear() {
        for (int i = 0; i < segments.length; i++) eachLocked(i, s -> { s.clear(); return null; });
    }

    private <T> T eachLocked(int i, java.util.function.Function<LruSegment, T> op) {
        locks[i].lock();
        try {
            return op.apply(segments[i]);
        } finally {
            locks[i].unlock();
        }
    }

    public int segmentCount() { return segments.length; }
}
