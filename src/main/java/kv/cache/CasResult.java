package kv.cache;

/** Outcome of compare-and-set. {@code version} is the new version when {@code status == OK}. */
public record CasResult(Status status, long version) {
    public enum Status { OK, CONFLICT, NOT_FOUND }

    static final CasResult CONFLICT = new CasResult(Status.CONFLICT, 0);
    static final CasResult NOT_FOUND = new CasResult(Status.NOT_FOUND, 0);
}
