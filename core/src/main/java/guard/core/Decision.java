package guard.core;

/** Pure promotion rule. A confirmed violation always wins; too little data never promotes. */
public final class Decision {
    public enum Status { SUCCEEDED, FAILED, IN_PROGRESS }
    public record Result(Status status, String reason) {}
    public record Limits(int minSample, int minCoupon, long timeoutSeconds) {}

    public static Result decide(Report r, long elapsedSeconds, Limits l) {
        if (!r.violations().isEmpty())
            return new Result(Status.FAILED, r.violations().get(0).code());
        if (r.canaryOrders() >= l.minSample() && r.couponOrders() >= l.minCoupon() && r.pendingPayments() == 0)
            return new Result(Status.SUCCEEDED, "OK");
        if (elapsedSeconds >= l.timeoutSeconds())
            return new Result(Status.FAILED, "INCONCLUSIVE_LOW_SAMPLE");
        return new Result(Status.IN_PROGRESS, "COLLECTING");
    }
}
