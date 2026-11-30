package kv.cache;

/** Counters since start (hits ... expirations) and current occupancy (items, usedBytes). */
public record Stats(long hits, long misses, long evictions, long expirations,
                    long items, long usedBytes, long capacityBytes) {

    Stats plus(Stats o) {
        return new Stats(hits + o.hits, misses + o.misses, evictions + o.evictions,
                expirations + o.expirations, items + o.items, usedBytes + o.usedBytes,
                capacityBytes + o.capacityBytes);
    }
}
