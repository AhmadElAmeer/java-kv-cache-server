package kv.cache;

/** Milliseconds since some fixed point. Tests substitute a manual clock. */
@FunctionalInterface
public interface Clock {
    long millis();

    Clock SYSTEM = () -> System.nanoTime() / 1_000_000L;
}
