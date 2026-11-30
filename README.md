# java-kv-cache-server

[![CI](https://github.com/AhmadElAmeer/java-kv-cache-server/actions/workflows/ci.yml/badge.svg)](https://github.com/AhmadElAmeer/java-kv-cache-server/actions/workflows/ci.yml)

An in-memory key-value cache server in Java 21: a memcached-style TCP protocol of its own, LRU eviction under a memory budget in bytes, per-key TTL, atomic INCR and compare-and-set, and one virtual thread per connection. No dependencies.

```
$ build/install/java-kv-cache-server/bin/java-kv-cache-server --capacity-mb 16
kv-cache listening on 127.0.0.1:7379 (capacity 16 MiB, 16 segments)
```
```
> SET greeting 0 5            OK 1
> hello
> GET greeting                VALUE 5 1
                              hello
> SET session:42 60000 2      OK 2
> ok
> INCR visits 1               INT 1
> CAS greeting 1 0 3          OK 6
> hey
> CAS greeting 1 0 3          CONFLICT        (version 1 is stale now)
> FROB x                      ERR unknown command
```

## Problem

A cache has to answer three questions correctly, and it's easy to get each one subtly wrong:
- **What gets evicted when memory runs out?** LRU, but measured in bytes, not entries, and never before an already-expired entry.
- **When does an entry expire?** Exactly at its deadline, even if nobody reads it, and without slowing down every request.
- **What happens when many clients write at once?** Increments must never be lost, and compare-and-set must detect every lost race.

The network side adds its own questions: where one request ends and the next begins, what to do with a malformed one, and how to serve thousands of mostly idle connections. This project answers all of them, specifies the answers in [PROTOCOL.md](PROTOCOL.md), and tests each one.

## Key results

**The cache matches an independent model exactly.** The test drives `LruSegment` and a deliberately simple model (a `LinkedHashMap` in access order, with full scans for size and expiry) with the same random operations: 4 seeds × 20,000 GET/SET/DEL/TTL/EXPIRE/CAS operations, with the clock moving. After every step, every return value, the complete recency order, the used bytes and all four counters must match.

**How much worse is LRU than optimal?** Eviction policies replayed on the same request traces (Zipf α = 0.9, 100,000 keys, 1,000,000 requests; `./gradlew sim`). OPT is Belady's offline optimum, the upper bound no real cache can reach:

| Cache size | OPT | LRU | LRU, 16 segments | FIFO | Random |
|---|---:|---:|---:|---:|---:|
| 1% of keys | 0.533 | 0.342 | 0.341 | 0.306 | 0.307 |
| 5% | 0.694 | 0.515 | 0.515 | 0.475 | 0.474 |
| 10% | 0.765 | 0.604 | 0.604 | 0.563 | 0.563 |
| 25% | 0.853 | 0.737 | 0.737 | 0.700 | 0.701 |

- **LRU beats FIFO and random** by about 4 points of hit ratio, and stays 12–19 points below the optimum.
- **Splitting the cache into 16 locked segments costs almost nothing in hit ratio:** at most 0.0011 in every row, including the scan workload below. Each segment runs LRU only on its own keys, so this was worth measuring, not assuming.
- **Scans hurt LRU.** With a sequential scan of 5,000 never-seen keys injected every 10,000 requests, LRU's lead over FIFO at the 5% size shrinks from 4.1 points to 0.5 (0.290 vs 0.285). LRU lets one-time keys push out hot ones. That is the weakness that policies like 2Q, ARC and SIEVE address.

**Throughput** (in-process load generator, both server and clients on the same 2-core machine, 10,000 keys, 100-byte values, 90% GETs, 5 s per run; `./gradlew bench`):

| Setup | Throughput | p50 | p99 |
|---|---:|---:|---:|
| 1 client | 35,562 ops/s | 8.7 µs | 120 µs |
| 8 clients, 1 segment (4 runs) | 90,845 – 116,427 ops/s | 8.4–14.2 µs | 0.62–0.73 ms |
| 8 clients, 16 segments (4 runs) | 116,099 – 139,908 ops/s | 6.7–7.9 µs | 0.76–0.88 ms |
| 32 clients, 16 segments | 120,405 ops/s | 9.2 µs | 3.7 ms |
| 8 clients, 50% writes | 117,778 ops/s | 8.1 µs | 0.87 ms |
| 4 clients, pipelining 32 GETs | **587,464 ops/s** | 3.5 µs per GET | 68 µs per GET |

- **Segments:** 16 segments beat one global lock in every paired run. The runs overlap, though: with 2 cores, lock contention is a small part of the cost.
- **Pipelining** is the big lever: 4.2× the best one-request-at-a-time run (139,908 ops/s), because the server answers a batch of requests with one write (it flushes only when no further request is waiting).
- **More clients than cores** adds queueing, not throughput: 32 clients reached 120k ops/s but p99 grew to 3.7 ms.

Raw output is in [docs/bench.txt](docs/bench.txt) and [docs/eviction-sim.txt](docs/eviction-sim.txt).

## Overview

| Component | Role |
|---|---|
| `kv.cache.LruSegment` | Hash map + intrusive doubly linked list (O(1) LRU), byte accounting, per-key deadlines in a min-heap |
| `kv.cache.KvCache` | 2ⁿ segments, each behind its own `ReentrantLock`; a key always maps to the same segment, so single-key operations are atomic |
| `kv.protocol.RequestReader` | Parses requests from a byte stream; classifies errors as recoverable or fatal (see [PROTOCOL.md](PROTOCOL.md)) |
| `kv.protocol.Responder` | Runs a request against the cache and builds the reply |
| `kv.server.KvServer` | Accept loop; a virtual thread per connection; connection limit, idle timeout, pipelining-aware flushing, background expiry sweeper, clean shutdown |
| `kv.client.KvClient` | Blocking Java client |
| `kv.tools.EvictionSim` | Trace-driven comparison of OPT, LRU, segmented LRU, FIFO and random |
| `kv.tools.Bench` | Closed-loop load generator with latency percentiles and pipelining |

## Tech stack

- **Java 21:** records, switch expressions, virtual threads (`Thread.ofVirtual()`), no external libraries.
- **Gradle 8.14** (wrapper included); `-Xlint:all -Werror`.
- **JUnit 4.13;** GitHub Actions on Temurin 21.

## Architecture

```
 client ──TCP──▶ acceptor thread ──▶ virtual thread per connection
                    │  (over the limit: "ERR server busy")
                    ▼
        RequestReader ──Request──▶ Responder ──▶ KvCache ──hash(key)──▶ segment i (lock i)
              │                                                         ├ HashMap<String, Node>
     ERR + keep going / ERR + close                                     ├ recency list (head = MRU)
                                                                        └ deadline heap (TTL)
        sweeper (virtual thread, every 100 ms) ──▶ KvCache.sweep() ──▶ removes expired entries
```

**One `SET` step by step:**
1. Look the key up. If it has expired, remove it, so an expired entry never comes back to life.
2. Write the value, move the node to the front of the list, assign a new version, and record its deadline.
3. If the segment is over budget: first remove every expired entry, then evict from the back of the list until it fits.
4. Entries larger than the whole segment are rejected up front, leaving the old value untouched.

**Expiry has two paths:**
- **Lazy:** every access checks the deadline.
- **Active:** the sweeper pops the deadline heap.

A heap entry carries the version it was created for. If the key has since been rewritten or given a new TTL, its old deadline is ignored.

## Installation

```bash
git clone https://github.com/AhmadElAmeer/java-kv-cache-server
cd java-kv-cache-server
./gradlew build            # compile, 39 tests
./gradlew installDist      # build/install/java-kv-cache-server/bin/java-kv-cache-server
```

Requires JDK 21. The Gradle wrapper downloads Gradle and JUnit on first use.

## Usage

```bash
build/install/java-kv-cache-server/bin/java-kv-cache-server --port 7379 --capacity-mb 64 --segments 16 --max-connections 1024
printf 'SET a 0 5\r\nhello\r\nGET a\r\nQUIT\r\n' | nc localhost 7379

./gradlew bench --args='--clients 8 --segments 16 --seconds 5'
./gradlew bench --args='--clients 4 --pipeline 32'
./gradlew sim   --args='--alpha 0.9 --keys 100000 --length 1000000'
```

From Java:

```java
try (var c = new KvClient("localhost", 7379)) {
    c.set("user:1", "Ahmad");
    var v = c.get("user:1");                       // value + version
    long newVersion = c.cas("user:1", v.version(), "Ahmad K".getBytes(), 60_000);
    long visits = c.incr("visits", 1);
}
```

## Testing

```bash
./gradlew test
python3 scripts/mutants.py      # plants 30 bugs, one at a time
```

**Cache (`LruSegmentTest`, `KvCacheTest`)**
- **The model-based test above.**
- **Eviction by bytes,** including one large value pushing out several entries.
- **Expiry exactly at the deadline:** not 1 ms early or late.
- **Expired entries are reclaimed before live ones are evicted.**
- **The sweeper skips rewritten keys.**
- **INCR keeps the TTL** and rejects `abc`, `007`, `+7` and overflow.
- **TTL near `Long.MAX_VALUE`** doesn't wrap into the past.
- **Concurrency, 8 threads:**
  - 160,000 increments, none lost;
  - 40,000 CAS retry loops give an exact count;
  - the memory bound holds throughout;
  - versions are unique across segments.

**Protocol (`RequestReaderTest`)**
- **Every command parses.**
- **Byte boundaries:** one-byte reads give the same requests, and every truncation point gives an EOF, never a garbled request.
- **Error classification:** 12 recoverable and 9 fatal cases.
- **After a recoverable error,** the stream is positioned at the next request.
- **The 1,024-byte line limit** is exact.
- **20,000 random byte strings** never crash the reader or stall it.

**Server over real sockets (`ServerTest`)**
- **Every command** over the network.
- **100 KB binary values** containing CRLF.
- **Pipelining:** 2,001 requests in one write are answered in order.
- **Errors:** recoverable errors keep the connection and fatal ones close it, while other clients are unaffected.
- **Value limits.**
- **Connection limit:** `ERR server busy`, and slots are released afterwards.
- **Idle timeout.**
- **The background sweeper** reclaims 100 expired keys.
- **16 clients × 500 INCRs** give exactly 8,000.
- **Shutdown** disconnects clients.

**Eviction (`EvictionSimTest`)**
- **The textbook reference string** (Silberschatz, 3 frames) gives the textbook page-fault counts: FIFO 15, LRU 12, OPT 9.
- **The real `LruSegment`** gives exactly the same hit ratio as an independent `LinkedHashMap` LRU on 30 random traces.
- **OPT is never beaten** by any policy on 30 traces.
- **The Zipf generator** gives the hottest key its theoretical share, 1/H(N).

**Planted bugs: 30 of 30 caught.** Examples:
- GET not refreshing recency;
- expiry 1 ms late;
- the sweeper ignoring rewrites;
- CAS ignoring the version;
- no locking;
- a bare LF accepted;
- the value terminator not checked;
- replies never flushed;
- leaked connection slots;
- OPT evicting the wrong key.

**A bug the tests found during development:** a connection that closed right after a value's `\r` was reported as a protocol error instead of an end of stream. The every-truncation-point test caught it.

## Technical challenges and design decisions

- **Virtual threads instead of NIO selectors.** The handler stays simple blocking code (read a request, write a reply) while an idle connection costs no platform thread, only a small heap-allocated stack plus its 32 KB of I/O buffers. An NIO selector loop would be faster per core, but much harder to get right and to read.
- **Recoverable vs fatal errors.** The rule is whether the server still knows where the next request starts. A typo'd command keeps the connection; a bad byte count in `SET` can't be recovered from safely, so the server replies and closes. A bad key in `SET` is recoverable, because the data has already been consumed.
- **Flushing only when the input is empty** turns pipelined batches into single writes without adding latency to single requests.
- **Byte budget, not entry count.** Each entry is charged its key, its value and 64 bytes of overhead, so a few large values can't blow the memory limit.
- **Segmented locking.** It trades exact global LRU for less contention. The simulation shows the hit-ratio cost is negligible, and the benchmark shows the throughput gain.
- **Expiry as lazy checks plus a heap-driven sweeper.** Memory held by expired keys is reclaimed within 100 ms even if nobody touches them, and stale heap entries (keys rewritten since) are skipped by version.
- **INCR keeps the TTL** (a rate-limit counter shouldn't live forever because it was incremented), and it only accepts values it would itself write.

## Future improvements

- **A scan-resistant policy** (SIEVE or 2Q), compared in the simulator first, since scans are LRU's measured weak spot.
- **An NIO or io_uring front end** for comparison with virtual threads, on a machine with more cores.
- **Persistence:** snapshots or an append-only log. That's the plan for the Day 30 capstone, together with the Day 21 B+ tree.
- **Multi-key operations, and replication.**

## What this project teaches

- **Network protocol design:** framing, length-prefixed binary data, error recovery and pipelining.
- **Classic cache data structures:** an O(1) LRU from a hash map and a linked list; a deadline heap with lazy invalidation.
- **Concurrency:** lock striping, atomicity per key, and compare-and-set with retry loops.
- **Evaluating with a simulator:** an optimal offline bound (Belady) shows how much room a policy leaves.
- **Testing a stateful system against a model,** including at every byte boundary.

## License

MIT
