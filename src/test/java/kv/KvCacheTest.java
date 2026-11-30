package kv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import kv.cache.CasResult;
import kv.cache.KvCache;
import kv.cache.Stats;

public class KvCacheTest {

    static void runThreads(int n, java.util.function.IntConsumer body) throws InterruptedException {
        var threads = new ArrayList<Thread>();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        for (int i = 0; i < n; i++) {
            final int id = i;
            Thread t = new Thread(() -> body.accept(id));
            t.setUncaughtExceptionHandler((th, e) -> failure.set(e));
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) t.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    @Test
    public void segmentCountMustBeAPowerOfTwo() {
        assertThrows(IllegalArgumentException.class, () -> new KvCache(1 << 20, 3, () -> 0));
        assertThrows(IllegalArgumentException.class, () -> new KvCache(1 << 20, 0, () -> 0));
        assertEquals(8, new KvCache(1 << 20, 8, () -> 0).segmentCount());
    }

    @Test
    public void keysSpreadOverAllSegments() {
        var c = new KvCache(1 << 20, 16, () -> 0);
        int[] counts = new int[16];
        for (int i = 0; i < 16_000; i++) counts[c.segmentOf("key:" + i)]++;
        for (int x : counts) assertTrue("segment load " + x, x > 800 && x < 1200);
    }

    @Test
    public void concurrentIncrementsAreNeverLost() throws InterruptedException {
        var c = new KvCache(1 << 20, 16, () -> 0);
        runThreads(8, id -> {
            for (int i = 0; i < 20_000; i++) {
                c.incr("counter", 1);
                c.incr("c" + (i % 50), 1);
            }
        });
        assertEquals("160000", new String(c.get("counter").value(), StandardCharsets.US_ASCII));
        long sum = 0;
        for (int i = 0; i < 50; i++) sum += Long.parseLong(new String(c.get("c" + i).value(), StandardCharsets.US_ASCII));
        assertEquals(160_000, sum);
    }

    @Test
    public void casRetryLoopsGiveExactCounts() throws InterruptedException {
        var c = new KvCache(1 << 20, 4, () -> 0);
        c.set("x", "0".getBytes(StandardCharsets.US_ASCII), 0);
        AtomicLong conflicts = new AtomicLong();
        runThreads(8, id -> {
            for (int i = 0; i < 5_000; i++) {
                while (true) {
                    var e = c.get("x");
                    long v = Long.parseLong(new String(e.value(), StandardCharsets.US_ASCII));
                    CasResult r = c.cas("x", e.version(), Long.toString(v + 1).getBytes(StandardCharsets.US_ASCII), 0);
                    if (r.status() == CasResult.Status.OK) break;
                    conflicts.incrementAndGet();
                }
            }
        });
        assertEquals("40000", new String(c.get("x").value(), StandardCharsets.US_ASCII));
        System.out.println("CAS conflicts retried: " + conflicts.get());
    }

    @Test
    public void memoryBoundHoldsUnderConcurrentWrites() throws InterruptedException {
        var clock = new ManualClock();
        long cap = 64 * 1024;
        var c = new KvCache(cap, 8, clock);
        runThreads(8, id -> {
            Random r = new Random(id);
            for (int i = 0; i < 30_000; i++) {
                String k = "k" + r.nextInt(2_000);
                switch (r.nextInt(4)) {
                    case 0 -> c.set(k, new byte[r.nextInt(500)], r.nextBoolean() ? 0 : 1 + r.nextInt(5));
                    case 1 -> c.get(k);
                    case 2 -> c.delete(k);
                    default -> {
                        clock.advance(1);
                        c.sweep();
                    }
                }
                if (i % 1000 == 0) assertTrue(c.stats().usedBytes() <= cap);
            }
        });
        Stats s = c.stats();
        assertTrue(s.usedBytes() <= cap);
        assertTrue("evictions happened", s.evictions() > 0);
        assertTrue("expirations happened", s.expirations() > 0);
    }

    @Test
    public void versionsAreUniqueAcrossSegments() {
        var c = new KvCache(1 << 20, 16, () -> 0);
        var seen = new java.util.HashSet<Long>();
        for (int i = 0; i < 1000; i++) assertTrue(seen.add(c.set("k" + i, new byte[1], 0)));
    }
}
