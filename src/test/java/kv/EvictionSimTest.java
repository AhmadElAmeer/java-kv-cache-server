package kv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Test;

import kv.tools.EvictionSim;

public class EvictionSimTest {
    /** The reference string from Silberschatz, Operating System Concepts (ch. 10), with 3 frames. */
    static final int[] TEXTBOOK = {7, 0, 1, 2, 0, 3, 0, 4, 2, 3, 0, 3, 2, 1, 2, 0, 1, 7, 0, 1};

    static long faults(double hitRatio, int n) {
        return Math.round(n * (1 - hitRatio));
    }

    @Test
    public void textbookPageFaultCounts() {
        int n = TEXTBOOK.length;
        assertEquals(15, faults(EvictionSim.fifo(TEXTBOOK, 3), n));
        assertEquals(12, faults(EvictionSim.lru(TEXTBOOK, 3), n));
        assertEquals(12, faults(EvictionSim.lruReference(TEXTBOOK, 3), n));
        assertEquals(9, faults(EvictionSim.opt(TEXTBOOK, 3), n));
    }

    @Test
    public void realLruMatchesTheReferenceLruExactly() {
        Random r = new Random(5);
        for (int trial = 0; trial < 30; trial++) {
            int[] t = EvictionSim.zipf(200 + r.nextInt(2000), 0.5 + r.nextDouble(), 20_000, trial);
            int slots = 1 + r.nextInt(300);
            assertEquals(EvictionSim.lruReference(t, slots), EvictionSim.lru(t, slots), 0.0);
            assertEquals(EvictionSim.lruReference(t, slots), EvictionSim.segmented(t, slots, 1), 0.0);
        }
    }

    @Test
    public void optIsAnUpperBound() {
        Random r = new Random(6);
        for (int trial = 0; trial < 30; trial++) {
            int[] t = new int[5_000];
            int keys = 10 + r.nextInt(300);
            for (int i = 0; i < t.length; i++) t[i] = r.nextInt(keys);
            if (trial % 2 == 0) t = EvictionSim.zipf(keys, 1.0, 5_000, trial);
            int slots = 1 + r.nextInt(keys);
            double opt = EvictionSim.opt(t, slots);
            double seg = slots >= 4 ? EvictionSim.segmented(t, slots, 4) : 0;   // each segment needs a slot
            for (double other : new double[]{EvictionSim.lru(t, slots), EvictionSim.fifo(t, slots),
                    EvictionSim.random(t, slots, trial), seg})
                assertTrue(opt + " < " + other, opt >= other);
        }
    }

    @Test
    public void aCacheBigEnoughForEverythingOnlyMissesFirstUses() {
        int[] t = EvictionSim.zipf(500, 0.8, 10_000, 3);
        long distinct = java.util.Arrays.stream(t).distinct().count();
        double want = (double) (t.length - distinct) / t.length;
        for (double got : new double[]{EvictionSim.opt(t, 500), EvictionSim.lru(t, 500), EvictionSim.fifo(t, 500),
                EvictionSim.random(t, 500, 1)})
            assertEquals(want, got, 1e-12);
    }

    @Test
    public void scansHurtLruAndZipfFollowsItsDistribution() {
        int[] z = EvictionSim.zipf(10_000, 1.0, 200_000, 1);
        // With alpha = 1 over N keys, the hottest key has probability 1 / H(N).
        double h = 0;
        for (int i = 1; i <= 10_000; i++) h += 1.0 / i;
        int[] counts = new int[10_000];
        for (int k : z) counts[k]++;
        int max = java.util.Arrays.stream(counts).max().getAsInt();
        assertEquals(1 / h, max / 200_000.0, 0.005);
        int[] s = EvictionSim.withScans(z, 1_000, 1_000, 10_000);
        assertEquals(400_000, s.length);
        assertTrue(EvictionSim.lru(s, 500) < EvictionSim.lru(z, 500));
    }
}
