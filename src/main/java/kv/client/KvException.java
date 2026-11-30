package kv.client;

/** The server replied ERR, or the reply didn't follow the protocol. */
public final class KvException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public KvException(String message) {
        super(message);
    }
}
