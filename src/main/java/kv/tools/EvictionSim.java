package kv.tools;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.PriorityQueue;
import java.util.Random;

import kv.cache.KvCache;
import kv.cache.LruSegment;

/**
 * Trace-driven comparison of eviction policies: what hit ratio does each get
 * for the same request sequence and the same number of slots?
 *
 * <ul>
 *   <li>LRU: the real {@link LruSegment}, driven through GET-then-SET-on-miss.</li>
 *   <li>LRU-16: the real {@link KvCache} with 16 segments (LRU per segment).</li>
 *   <li>FIFO and RANDOM: simple baselines.</li>
 *   <li>OPT: Belady's offline optimum (evict the key used farthest in the future),
 *       an upper bound no online policy can beat.</li>
 * </ul>
 *
 * Workloads: Zipf(alpha) over N keys, and the same with a sequential scan of
 * fresh keys injected periodically (the classic case where LRU does badly).
 */
public final class EvictionSim {
    static final int VALUE = 8;
    static final int KEY_CHARS = 8;
    static final long ENTRY = KEY_CHARS + VALUE + LruSegment.OVERHEAD;

    /** Keys as fixed-width strings so every entry has the same size. */
    static String key(int id) {
        String s = Integer.toString(id, 36);
        return "k" + "0".repeat(KEY_CHARS - 1 - s.length()) + s;
    }

    public static int[] zipf(int n, double alpha, int length, long seed) {
        double[] cdf = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) cdf[i] = sum += 1.0 / Math.pow(i + 1, alpha);
        int[] perm = new int[n];
        for (int i = 0; i < n; i++) perm[i] = i;
        Random r = new Random(seed);
        for (int i = n - 1; i > 0; i--) {       // hot keys are random ids, not 0, 1, 2 ...
            int j = r.nextInt(i + 1);
            int t = perm[i]; perm[i] = perm[j]; perm[j] = t;
        }
        int[] trace = new int[length];
        for (int i = 0; i < length; i++) {
            int rank = Arrays.binarySearch(cdf, r.nextDouble() * sum);
            trace[i] = perm[rank < 0 ? -rank - 1 : rank];
        }
        return trace;
    }

    /** Every `every` requests, insert a scan of `scanLength` keys never seen before. */
    public static int[] withScans(int[] base, int every, int scanLength, int firstFreshId) {
        int scans = base.length / every;
        int[] out = new int[base.length + scans * scanLength];
        int o = 0, fresh = firstFreshId;
        for (int i = 0; i < base.length; i++) {
            out[o++] = base[i];
            if ((i + 1) % every == 0) for (int s = 0; s < scanLength; s++) out[o++] = fresh++;
        }
        return out;
    }

    public static double lru(int[] trace, int slots) {
        long counter[] = {0};
        var seg = new LruSegment(slots * ENTRY, () -> 0, () -> ++counter[0]);
        byte[] v = new byte[VALUE];
        int hits = 0;
        for (int id : trace) {
            String k = key(id);
            if (seg.get(k) != null) hits++;
            else seg.set(k, v, 0);
        }
        return (double) hits / trace.length;
    }

    public static double segmented(int[] trace, int slots, int segments) {
        var cache = new KvCache(slots * ENTRY, segments, () -> 0);
        byte[] v = new byte[VALUE];
        int hits = 0;
        for (int id : trace) {
            String k = key(id);
            if (cache.get(k) != null) hits++;
            else cache.set(k, v, 0);
        }
        return (double) hits / trace.length;
    }

    /** A plain-Java LRU written independently of LruSegment, used to cross-check it. */
    public static double lruReference(int[] trace, int slots) {
        var m = new java.util.LinkedHashMap<Integer, Boolean>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<Integer, Boolean> e) {
                return size() > slots;
            }
        };
        int hits = 0;
        for (int id : trace) {
            if (m.get(id) != null) hits++;
            else m.put(id, Boolean.TRUE);
        }
        return (double) hits / trace.length;
    }

    public static double fifo(int[] trace, int slots) {
        var set = new HashSet<Integer>();
        var queue = new ArrayDeque<Integer>();
        int hits = 0;
        for (int id : trace) {
            if (set.contains(id)) {
                hits++;
                continue;
            }
            if (set.size() == slots) set.remove(queue.poll());
            set.add(id);
            queue.add(id);
        }
        return (double) hits / trace.length;
    }

    public static double random(int[] trace, int slots, long seed) {
        var pos = new HashMap<Integer, Integer>();
        int[] arr = new int[slots];
        int size = 0, hits = 0;
        Random r = new Random(seed);
        for (int id : trace) {
            if (pos.containsKey(id)) {
                hits++;
                continue;
            }
            if (size < slots) {
                arr[size] = id;
                pos.put(id, size++);
            } else {
                int victim = r.nextInt(slots);
                pos.remove(arr[victim]);
                arr[victim] = id;
                pos.put(id, victim);
            }
        }
        return (double) hits / trace.length;
    }

    /** Belady's MIN: on a miss with a full cache, evict the key whose next use is farthest away. */
    public static double opt(int[] trace, int slots) {
        int n = trace.length;
        int[] next = new int[n];
        var last = new HashMap<Integer, Integer>();
        for (int i = n - 1; i >= 0; i--) {
            next[i] = last.getOrDefault(trace[i], Integer.MAX_VALUE);
            last.put(trace[i], i);
        }
        var nextUse = new HashMap<Integer, Integer>();            // key -> its next use
        var heap = new PriorityQueue<long[]>((a, b) -> Long.compare(b[0], a[0]));   // max next use
        int hits = 0;
        for (int i = 0; i < n; i++) {
            int id = trace[i];
            if (nextUse.containsKey(id)) hits++;
            else if (nextUse.size() == slots) {
                while (true) {                                    // skip stale heap entries
                    long[] top = heap.poll();
                    Integer cur = nextUse.get((int) top[1]);
                    if (cur != null && cur == top[0]) {
                        nextUse.remove((int) top[1]);
                        break;
                    }
                }
            }
            nextUse.put(id, next[i]);
            heap.add(new long[]{next[i], id});
        }
        return (double) hits / n;
    }

    public static void main(String[] args) {
        int keys = 100_000, length = 1_000_000;
        double alpha = 0.9;
        long seed = 1;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--keys" -> keys = Integer.parseInt(args[++i]);
                case "--length" -> length = Integer.parseInt(args[++i]);
                case "--alpha" -> alpha = Double.parseDouble(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        int[] zipf = zipf(keys, alpha, length, seed);
        int[] scans = withScans(zipf, 10_000, 5_000, keys);
        System.out.printf("Zipf alpha=%.2f over %,d keys, %,d requests (seed %d)%n", alpha, keys, length, seed);
        for (var w : new Object[][]{{"zipf", zipf}, {"zipf + scans", scans}}) {
            int[] t = (int[]) w[1];
            System.out.printf("%n%s (%,d requests)%n", w[0], t.length);
            System.out.printf("%8s %9s %9s %9s %9s %9s %9s%n", "slots", "cache %", "OPT", "LRU", "LRU-16seg", "FIFO", "RANDOM");
            for (double frac : new double[]{0.01, 0.05, 0.10, 0.25}) {
                int slots = (int) (keys * frac);
                System.out.printf("%8d %8.0f%% %9.4f %9.4f %9.4f %9.4f %9.4f%n", slots, frac * 100,
                        opt(t, slots), lru(t, slots), segmented(t, slots, 16), fifo(t, slots), random(t, slots, seed));
            }
        }
    }
}
