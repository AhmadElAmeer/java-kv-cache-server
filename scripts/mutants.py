"""Plant one bug at a time and check that the test suite catches it.

    python3 scripts/mutants.py                      # runs ./gradlew test for each mutant
    python3 scripts/mutants.py --test-cmd "..."     # any command that exits non-zero on failure

Every pattern must occur exactly once before anything runs, so a stale
pattern fails loudly instead of silently "surviving". A mutant that makes the
tests hang (for example a server that never flushes) counts as caught when
the time limit is hit.
"""

import argparse
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
C = "src/main/java/kv/cache/"
P = "src/main/java/kv/protocol/"
S = "src/main/java/kv/server/KvServer.java"
T = "src/main/java/kv/tools/EvictionSim.java"

MUTANTS = [
    (C + "LruSegment.java", "        hits++;\n        touch(n);", "        hits++;", "GET doesn't refresh recency"),
    (C + "LruSegment.java", "Node lru = head.prev;", "Node lru = head.next.next == head ? head.prev : head.next.next;", "evicts a recent entry, not the LRU"),
    (C + "LruSegment.java", "return n.expiresAt != 0 && now >= n.expiresAt;", "return n.expiresAt != 0 && now > n.expiresAt;", "expiry one ms late"),
    (C + "LruSegment.java", "        if (used <= capacity) return;\n        sweep();", "        if (used <= capacity) return;", "live entries evicted before expired ones"),
    (C + "LruSegment.java", "if (n != null && n.version == d.version && n.expiresAt == d.at && expired(n, now)) {", "if (n != null) {", "sweep ignores rewrites"),
    (C + "LruSegment.java", "long ttlLeft = n == null || n.expiresAt == 0 ? 0 : n.expiresAt - now;", "long ttlLeft = 0;", "INCR drops the TTL"),
    (C + "LruSegment.java", "        if (!s.equals(Long.toString(x))) throw new NumberFormatException(\"not an integer\");\n", "", "INCR accepts \"007\" and \"+7\""),
    (C + "LruSegment.java", "if (n.version != expectedVersion) return CasResult.CONFLICT;", "if (n.version == expectedVersion + 1) return CasResult.CONFLICT;", "CAS ignores the version"),
    (C + "LruSegment.java", "used += value.length - n.value.length;", "used += value.length;", "size accounting on overwrite"),
    (C + "LruSegment.java", "return at <= 0 ? Long.MAX_VALUE : at;", "return at;", "TTL overflow wraps into the past"),
    (C + "LruSegment.java", "if (size > capacity) throw", "if (size > 2 * capacity) throw", "accepts entries larger than the cache"),
    (C + "LruSegment.java", "        if (n == null) return CasResult.NOT_FOUND;\n", "        if (n == null) return CasResult.CONFLICT;\n", "CAS on a missing key says CONFLICT"),
    (C + "KvCache.java", "        int i = segmentOf(key);\n        locks[i].lock();\n        try {\n            return op.apply(segments[i]);\n        } finally {\n            locks[i].unlock();\n        }",
     "        return op.apply(segments[segmentOf(key)]);", "no locking"),
    (C + "KvCache.java", "segments[i] = new LruSegment(capacityBytes / segmentCount, clock, versions::incrementAndGet);",
     "segments[i] = new LruSegment(capacityBytes / segmentCount, clock, new AtomicLong()::incrementAndGet);", "versions repeat across segments"),
    (P + "RequestReader.java", "if (n == 0 || line[n - 1] != '\\r') throw", "if (n == 0) throw", "accepts a bare LF"),
    (P + "RequestReader.java", "if (n == MAX_LINE + 1) throw", "if (n == MAX_LINE + 2) throw", "line limit off by one"),
    (P + "RequestReader.java", "if (s.isEmpty() || s.length() > 18) throw", "if (s.isEmpty() || s.length() > 19) throw", "numbers can overflow"),
    (P + "RequestReader.java", "if (c < 0x21 || c > 0x7e) throw", "if (c < 0x01 || c > 0x7e) throw", "control characters allowed in keys"),
    (P + "RequestReader.java", "yield new Request(cmd, key(t[1], false), ttl, 0, 0, data);", "yield new Request(cmd, key(t[1], true), ttl, 0, 0, data);", "bad SET key closes the connection"),
    (P + "RequestReader.java", "if (cr != '\\r' || lf != '\\n') throw", "if (cr != '\\r') throw", "value terminator not checked"),
    (P + "RequestReader.java", "if (n > maxValue) throw", "if (n > 2L * maxValue) throw", "value size limit not enforced"),
    (P + "Responder.java", "yield line(t == -2 ? \"NOT_FOUND\" : \"TTL \" + t);", "yield line(t < 0 ? \"NOT_FOUND\" : \"TTL \" + t);", "TTL of a persistent key reported missing"),
    (S, "                    if (e.fatal()) return;\n", "", "fatal protocol errors don't close"),
    (S, "                    if (e.fatal()) return;\n                    continue;", "                    return;", "recoverable errors close the connection"),
    (S, "                if (in.available() == 0) out.flush();", "                if (in.available() > 100_000) out.flush();", "replies not flushed"),
    (S, "                    slots.release();\n", "", "connection slots leak"),
    (S, "            cache.sweep();\n", "", "no background expiry"),
    (S, "                if (r.command() == Request.Command.QUIT) {\n                    out.flush();\n                    return;\n                }",
     "                if (r.command() == Request.Command.QUIT) out.flush();", "QUIT doesn't close"),
    (T, "(a, b) -> Long.compare(b[0], a[0])", "(a, b) -> Long.compare(a[0], b[0])", "OPT evicts the soonest-needed key"),
    (T, "if (set.size() == slots) set.remove(queue.poll());", "if (set.size() == slots) set.remove(queue.pollLast());", "FIFO evicts the newest"),
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--test-cmd", default="./gradlew test -q --no-daemon")
    ap.add_argument("--timeout", type=int, default=300)
    ap.add_argument("--only", help="run only mutants whose description contains this text")
    a = ap.parse_args()
    for f, old, new, why in MUTANTS:
        n = (ROOT / f).read_text().count(old)
        if n != 1:
            sys.exit(f"pattern for '{why}' occurs {n} times in {f}")
    chosen = [m for m in MUTANTS if not a.only or a.only in m[3]]
    caught = 0
    for f, old, new, why in chosen:
        path = ROOT / f
        orig = path.read_text()
        path.write_text(orig.replace(old, new))
        try:
            r = subprocess.run(a.test_cmd, shell=True, cwd=ROOT, capture_output=True, timeout=a.timeout)
            ok, how = r.returncode != 0, ""
        except subprocess.TimeoutExpired:
            ok, how = True, " (time limit)"
        finally:
            path.write_text(orig)
        caught += ok
        print(f"{'caught  ' if ok else 'MISSED  '} {why}{how}", flush=True)
    print(f"\n{caught}/{len(chosen)} planted bugs caught")
    sys.exit(0 if caught == len(chosen) else 1)


if __name__ == "__main__":
    main()
