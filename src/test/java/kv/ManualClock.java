package kv;

import java.util.concurrent.atomic.AtomicLong;

import kv.cache.Clock;

/** A clock the test moves by hand. */
public final class ManualClock implements Clock {
    private final AtomicLong now = new AtomicLong(1_000);

    @Override
    public long millis() {
        return now.get();
    }

    public void advance(long ms) {
        now.addAndGet(ms);
    }
}
