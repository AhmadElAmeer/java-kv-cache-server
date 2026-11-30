package kv.cache;

/**
 * An immutable snapshot of a cached value.
 *
 * @param value     the bytes (callers must not modify the array)
 * @param version   changes on every write to the key; used for compare-and-set
 * @param expiresAt clock time at which the entry stops existing, or 0 for never
 */
public record Entry(byte[] value, long version, long expiresAt) {
}
