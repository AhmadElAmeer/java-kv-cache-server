package kv;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Test;

import kv.cache.CasResult;
import kv.cache.Entry;
import kv.cache.LruSegment;
import kv.cache.Stats;

public class LruSegmentTest {
    static final int O = LruSegment.OVERHEAD;

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static LruSegment segment(long capacity, ManualClock clock) {
        long[] v = {0};
        return new LruSegment(capacity, clock, () -> ++v[0]);
    }

    @Test
    public void getSetDelete() {
        var s = segment(10_000, new ManualClock());
        assertNull(s.get("a"));
        long v1 = s.set("a", b("one"), 0);
        Entry e = s.get("a");
        assertArrayEquals(b("one"), e.value());
        assertEquals(v1, e.version());
        long v2 = s.set("a", b("two"), 0);
        assertTrue(v2 > v1);
        assertTrue(s.delete("a"));
        assertFalse(s.delete("a"));
        assertNull(s.get("a"));
        assertEquals(new Stats(1, 2, 0, 0, 0, 0, 10_000), s.stats());
    }

    @Test
    public void evictsLeastRecentlyUsedByBytes() {
        // Each entry: 1-byte key + 10-byte value + overhead.
        long entry = 1 + 10 + O;
        var s = segment(3 * entry, new ManualClock());
        s.set("a", new byte[10], 0);
        s.set("b", new byte[10], 0);
        s.set("c", new byte[10], 0);
        s.get("a");                                  // a is now most recent; b is the LRU
        s.set("d", new byte[10], 0);
        assertNull(s.get("b"));
        assertEquals(List.of("d", "a", "c"), s.keysByRecency().subList(0, 3));
        // A big value pushes out as many entries as it needs.
        s.set("e", new byte[10 + 2 * (int) entry], 0);
        assertEquals(List.of("e"), s.keysByRecency());
        assertEquals(1 + 10 + 2 * entry + O, s.stats().usedBytes());
        assertEquals(4, s.stats().evictions());
    }

    @Test
    public void rejectsEntriesLargerThanTheCache() {
        var s = segment(100, new ManualClock());
        s.set("k", new byte[100 - 1 - O], 0);       // exactly fits
        assertThrows(IllegalArgumentException.class, () -> s.set("k", new byte[100 - O], 0));
        assertArrayEquals(new byte[100 - 1 - O], s.get("k").value());   // old value untouched
    }

    @Test
    public void ttlExpiresExactlyAtTheDeadline() {
        var clock = new ManualClock();
        var s = segment(10_000, clock);
        s.set("t", b("x"), 100);
        assertEquals(100, s.ttl("t"));
        clock.advance(99);
        assertEquals(1, s.ttl("t"));
        assertTrue(s.get("t") != null);
        clock.advance(1);
        assertEquals(-2, s.ttl("t"));
        assertNull(s.get("t"));
        assertEquals(1, s.stats().expirations());
        s.set("p", b("x"), 0);
        assertEquals(-1, s.ttl("p"));
        assertThrows(IllegalArgumentException.class, () -> s.set("n", b("x"), -1));
    }

    @Test
    public void expireAddsChangesAndRemovesTtl() {
        var clock = new ManualClock();
        var s = segment(10_000, clock);
        assertFalse(s.expire("missing", 10));
        s.set("k", b("v"), 0);
        assertTrue(s.expire("k", 50));
        assertEquals(50, s.ttl("k"));
        assertTrue(s.expire("k", 0));
        assertEquals(-1, s.ttl("k"));
        clock.advance(1000);
        assertTrue(s.get("k") != null);
    }

    @Test
    public void sweepRemovesExpiredEntriesWithoutTouchingRewrittenOnes() {
        var clock = new ManualClock();
        var s = segment(10_000, clock);
        s.set("a", b("1"), 10);
        s.set("b", b("1"), 10);
        s.set("b", b("2"), 0);                       // rewritten without TTL: must survive
        s.set("c", b("1"), 30);
        clock.advance(10);
        assertEquals(1, s.sweep());
        assertEquals(List.of("c", "b"), s.keysByRecency());
        clock.advance(20);
        assertEquals(1, s.sweep());
        assertEquals(List.of("b"), s.keysByRecency());
        assertEquals(2, s.stats().expirations());
    }

    @Test
    public void expiredEntriesAreReclaimedBeforeLiveOnesAreEvicted() {
        var clock = new ManualClock();
        long entry = 1 + 1 + O;
        var s = segment(3 * entry, clock);
        s.set("a", b("1"), 0);                       // least recent, but live
        s.set("b", b("1"), 5);
        s.set("c", b("1"), 5);
        clock.advance(5);
        s.set("d", b("1"), 0);                       // needs one slot: b and c expired
        assertEquals(List.of("d", "a"), s.keysByRecency());
        assertEquals(0, s.stats().evictions());
        assertEquals(2, s.stats().expirations());
    }

    @Test
    public void incrementAndItsErrors() {
        var clock = new ManualClock();
        var s = segment(10_000, clock);
        assertEquals(5, s.incr("n", 5));
        assertEquals(2, s.incr("n", -3));
        assertArrayEquals(b("2"), s.get("n").value());
        s.set("t", b("10"), 100);
        clock.advance(40);
        assertEquals(11, s.incr("t", 1));
        assertEquals(60, s.ttl("t"));                // the TTL is kept, not reset
        s.set("x", b("abc"), 0);
        assertThrows(NumberFormatException.class, () -> s.incr("x", 1));
        s.set("x", b("007"), 0);
        assertThrows(NumberFormatException.class, () -> s.incr("x", 1));
        s.set("x", b("+7"), 0);
        assertThrows(NumberFormatException.class, () -> s.incr("x", 1));
        s.set("x", b(Long.toString(Long.MAX_VALUE)), 0);
        assertThrows(ArithmeticException.class, () -> s.incr("x", 1));
        assertArrayEquals(b(Long.toString(Long.MAX_VALUE)), s.get("x").value());
    }

    @Test
    public void compareAndSet() {
        var s = segment(10_000, new ManualClock());
        assertEquals(CasResult.Status.NOT_FOUND, s.cas("k", 1, b("v"), 0).status());
        long v = s.set("k", b("a"), 0);
        assertEquals(CasResult.Status.CONFLICT, s.cas("k", v + 100, b("b"), 0).status());
        CasResult ok = s.cas("k", v, b("b"), 0);
        assertEquals(CasResult.Status.OK, ok.status());
        assertEquals(CasResult.Status.CONFLICT, s.cas("k", v, b("c"), 0).status());   // old version now stale
        assertArrayEquals(b("b"), s.get("k").value());
        assertEquals(ok.version(), s.get("k").version());
    }

    @Test
    public void ttlNearLongMaxDoesNotOverflowIntoThePast() {
        var s = segment(10_000, new ManualClock());
        s.set("k", b("v"), Long.MAX_VALUE);
        assertTrue(s.get("k") != null);
        assertTrue(s.ttl("k") > 0);
    }

    // ------------------------------------------------------------------ model-based test

    /**
     * An independent model of the same rules, written as simply as possible:
     * a LinkedHashMap in access order, and full scans for expiry and size.
     */
    static final class Model {
        record E(byte[] value, long version, long expiresAt) {
        }

        final LinkedHashMap<String, E> map = new LinkedHashMap<>(16, 0.75f, true);
        final long capacity;
        final ManualClock clock;
        long version, hits, misses, evictions, expirations;

        Model(long capacity, ManualClock clock) {
            this.capacity = capacity;
            this.clock = clock;
        }

        boolean expired(E e) {
            return e.expiresAt != 0 && clock.millis() >= e.expiresAt;
        }

        long size(String k, E e) {
            return k.length() + e.value.length + O;
        }

        long used() {
            return map.entrySet().stream().mapToLong(x -> size(x.getKey(), x.getValue())).sum();
        }

        /** Looks a key up without changing the order; drops it if expired. */
        E peek(String k) {
            E e = map.entrySet().stream().filter(x -> x.getKey().equals(k)).map(Map.Entry::getValue)
                    .findFirst().orElse(null);
            if (e != null && expired(e)) {
                map.remove(k);
                expirations++;
                return null;
            }
            return e;
        }

        E get(String k) {
            E e = peek(k);
            if (e == null) misses++;
            else {
                hits++;
                map.get(k);                          // access-order touch
            }
            return e;
        }

        long set(String k, byte[] v, long ttl) {
            peek(k);
            long at = ttl == 0 ? 0 : clock.millis() + ttl;
            map.remove(k);
            map.put(k, new E(v, ++version, at));
            if (used() > capacity) {
                var dead = new ArrayList<String>();
                map.forEach((key, e) -> { if (expired(e)) dead.add(key); });
                for (String d : dead) {
                    map.remove(d);
                    expirations++;
                }
                while (used() > capacity) {
                    map.remove(map.keySet().iterator().next());
                    evictions++;
                }
            }
            return version;
        }

        List<String> recency() {
            var l = new ArrayList<>(map.keySet());
            java.util.Collections.reverse(l);
            return l;
        }
    }

    @Test
    public void matchesAnIndependentModelOnRandomOperations() {
        for (long seed = 1; seed <= 4; seed++) {
            Random r = new Random(seed);
            var clock = new ManualClock();
            long cap = 600 + r.nextInt(600);
            var s = segment(cap, clock);
            var m = new Model(cap, clock);
            for (int step = 0; step < 20_000; step++) {
                String k = "k" + r.nextInt(12);
                String ctx = "seed " + seed + " step " + step;
                switch (r.nextInt(9)) {
                    case 0, 1 -> {
                        Entry e = s.get(k);
                        Model.E me = m.get(k);
                        assertEquals(ctx, me == null, e == null);
                        if (e != null) {
                            assertArrayEquals(ctx, me.value(), e.value());
                            assertEquals(ctx, me.version(), e.version());
                        }
                    }
                    case 2, 3 -> {
                        byte[] v = new byte[r.nextInt(120)];
                        r.nextBytes(v);
                        long ttl = r.nextBoolean() ? 0 : 1 + r.nextInt(50);
                        assertEquals(ctx, m.set(k, v, ttl), s.set(k, v, ttl));
                    }
                    case 4 -> {
                        boolean present = m.peek(k) != null;
                        if (present) m.map.remove(k);
                        assertEquals(ctx, present, s.delete(k));
                    }
                    case 5 -> {
                        Model.E me = m.peek(k);
                        long want = me == null ? -2 : me.expiresAt() == 0 ? -1 : me.expiresAt() - clock.millis();
                        assertEquals(ctx, want, s.ttl(k));
                    }
                    case 6 -> {
                        long ttl = r.nextInt(30);
                        Model.E me = m.peek(k);
                        if (me != null) {
                            // replace without touching: rebuild in the same position
                            var copy = new LinkedHashMap<String, Model.E>(m.map.size(), 0.75f, true);
                            for (var x : m.map.entrySet()) copy.put(x.getKey(), x.getKey().equals(k)
                                    ? new Model.E(me.value(), me.version(), ttl == 0 ? 0 : clock.millis() + ttl) : x.getValue());
                            m.map.clear();
                            m.map.putAll(copy);
                        }
                        assertEquals(ctx, me != null, s.expire(k, ttl));
                    }
                    case 7 -> clock.advance(r.nextInt(10));
                    case 8 -> {
                        Model.E me = m.peek(k);
                        long ver = me == null || r.nextBoolean() ? r.nextInt(100) : me.version();
                        byte[] v = new byte[r.nextInt(40)];
                        CasResult c = s.cas(k, ver, v, 0);
                        if (me == null) assertEquals(ctx, CasResult.Status.NOT_FOUND, c.status());
                        else if (me.version() != ver) assertEquals(ctx, CasResult.Status.CONFLICT, c.status());
                        else assertEquals(ctx, m.set(k, v, 0), c.version());
                    }
                    default -> throw new AssertionError();
                }
                assertEquals(ctx, m.recency(), s.keysByRecency());
                Stats st = s.stats();
                assertEquals(ctx, m.used(), st.usedBytes());
                assertTrue(ctx, st.usedBytes() <= cap);
                assertEquals(ctx, m.hits, st.hits());
                assertEquals(ctx, m.misses, st.misses());
                assertEquals(ctx, m.evictions, st.evictions());
                assertEquals(ctx, m.expirations, st.expirations());
            }
        }
    }
}
