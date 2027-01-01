import guard.app.OrderService;
import guard.app.OrderService.*;
import guard.core.*;
import org.postgresql.ds.PGSimpleDataSource;

import java.util.*;
import java.util.concurrent.*;

/** Runs the real order and evaluator code against a real PostgreSQL. No test framework needed. */
public class SelfTest {
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) throws Exception {
        var ds = new PGSimpleDataSource();
        ds.setUrl(args[0]);
        ds.setUser(args[1]);
        ds.setPassword(args[2]);
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS payments, order_lines, orders");
        }
        var limits = new Decision.Limits(20, 5, 100);
        var codes = Map.of(Fault.DOUBLE_DISCOUNT, "INV_TOTAL_MISMATCH", Fault.PAYMENT_MISMATCH, "INV_PAYMENT_MISMATCH",
                Fault.DUPLICATE_ORDER, "INV_DUPLICATE_ORDER", Fault.PARTIAL_FAILURE, "INV_MISSING_PAYMENT");

        for (Fault f : Fault.values()) {
            var svc = new OrderService(ds, "r-" + f, f);
            svc.init();
            for (int i = 0; i < 40; i++) {
                var req = new Request("c1", f + "-" + i, i % 2 == 0 ? "SAVE10" : null, Map.of("SKU-A", 1, "SKU-C", 3));
                svc.create("k-" + f + i, req);
                svc.create("k-" + f + i, req); // client retry
            }
            try (var c = ds.getConnection()) {
                var report = Evaluator.evaluate(c, "r-" + f, 0);
                var found = new HashSet<String>();
                report.violations().forEach(v -> found.add(v.code()));
                var verdict = Decision.decide(report, 0, limits).status();
                if (f == Fault.NONE)
                    check(found.isEmpty() && verdict == Decision.Status.SUCCEEDED && report.canaryOrders() == 40, "NONE promotes");
                else
                    check(found.equals(Set.of(codes.get(f))) && verdict == Decision.Status.FAILED, f + " -> " + codes.get(f));
            }
        }

        var svc = new OrderService(ds, "race", Fault.NONE);
        var req = new Request("c2", "race-cart", null, Map.of("SKU-B", 1));
        try (var pool = Executors.newFixedThreadPool(20)) {
            var ids = new HashSet<String>();
            Callable<String> call = () -> svc.create("same-key", req).orderId();
            for (var result : pool.invokeAll(Collections.nCopies(40, call))) ids.add(result.get());
            check(ids.size() == 1, "40 concurrent retries create 1 order");
        }
        try {
            svc.create("same-key", new Request("c2", "other", null, Map.of("SKU-B", 2)));
            check(false, "key reuse");
        } catch (Conflict e) {
            check(true, "same key, different body -> 409");
        }
        try (var c = ds.getConnection()) {
            var small = Evaluator.evaluate(c, "race", 0);
            check(Decision.decide(small, 10, limits).status() == Decision.Status.IN_PROGRESS, "low sample waits");
            check(Decision.decide(small, 100, limits).reason().equals("INCONCLUSIVE_LOW_SAMPLE"), "low sample fails at timeout");
        }
    }
}
