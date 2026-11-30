package kv.protocol;

/**
 * A malformed request. If {@code fatal}, the server can no longer tell where
 * the next request starts (for example a bad data length), so it replies and
 * closes the connection; otherwise it replies and keeps reading.
 */
public final class ProtocolException extends Exception {
    private static final long serialVersionUID = 1L;
    private final boolean fatal;

    public ProtocolException(String message, boolean fatal) {
        super(message);
        this.fatal = fatal;
    }

    public boolean fatal() {
        return fatal;
    }
}
