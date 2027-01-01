package guard.app;

import guard.app.OrderService.Fault;
import guard.app.OrderService.Request;
import guard.core.Decision;
import guard.core.Evaluator;
import guard.core.Report;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Needs a disposable PostgreSQL: DB_URL, DB_USER, DB_PASSWORD. Tables are dropped before each test. */
class OrderServiceTest {
    private static final Decision.Limits LIMITS = new Decision.Limits(20, 5, 100);
    private final PGSimpleDataSource ds = new PGSimpleDataSource();

    @BeforeEach
    void cleanDatabase() throws Exception {
        String url = System.getenv("DB_URL");
        assumeTrue(url != null, "DB_URL not set");
        ds.setUrl(url);
        ds.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        ds.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "guard"));
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS payments, order_lines, orders");
        }
        service(Fault.NONE).init();
    }

    private OrderService service(Fault fault) {
        return new OrderService(ds, "canary", fault);
    }

    private Report evaluate(int graceSeconds) throws Exception {
        try (var c = ds.getConnection()) {
            return Evaluator.evaluate(c, "canary", graceSeconds);
        }
    }

    private void place(Fault fault, int count) throws Exception {
        var svc = service(fault);
        for (int i = 0; i < count; i++) {
            var req = new Request("c1", "cart-" + i, i % 2 == 0 ? "SAVE10" : null, Map.of("SKU-A", 1));
            svc.create("k" + i, req);
            svc.create("k" + i, req); // client retry
        }
    }

    @Test
    void retryReturnsTheSameOrder() throws Exception {
        var req = new Request("c1", "cart", null, Map.of("SKU-B", 1));
        var first = service(Fault.NONE).create("k", req);
        var second = service(Fault.NONE).create("k", req);
        assertEquals(first.orderId(), second.orderId());
        assertFalse(first.replayed());
        assertTrue(second.replayed());
    }

    @Test
    void concurrentRetriesCreateOneOrder() throws Exception {
        var req = new Request("c1", "cart", null, Map.of("SKU-B", 1));
        var svc = service(Fault.NONE);
        Callable<String> call = () -> svc.create("k", req).orderId();
        var ids = new HashSet<String>();
        try (var pool = Executors.newFixedThreadPool(20)) {
            for (var result : pool.invokeAll(Collections.nCopies(40, call))) ids.add(result.get());
        }
        assertEquals(1, ids.size());
        assertEquals(1, evaluate(0).canaryOrders());
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() throws Exception {
        service(Fault.NONE).create("k", new Request("c1", "a", null, Map.of("SKU-B", 1)));
        assertThrows(OrderService.Conflict.class,
                () -> service(Fault.NONE).create("k", new Request("c1", "b", null, Map.of("SKU-B", 2))));
    }

    @ParameterizedTest
    @CsvSource({"DOUBLE_DISCOUNT, INV_TOTAL_MISMATCH", "PAYMENT_MISMATCH, INV_PAYMENT_MISMATCH",
            "DUPLICATE_ORDER, INV_DUPLICATE_ORDER", "PARTIAL_FAILURE, INV_MISSING_PAYMENT"})
    void eachFaultFailsWithItsCode(Fault fault, String code) throws Exception {
        place(fault, 40);
        var report = evaluate(0);
        assertEquals(Set.of(code), report.violations().stream().map(Report.Violation::code).collect(Collectors.toSet()));
        assertEquals(Decision.Status.FAILED, Decision.decide(report, 0, LIMITS).status());
    }

    @Test
    void missingPaymentIsPendingInsideGracePeriod() throws Exception {
        place(Fault.PARTIAL_FAILURE, 40);
        var report = evaluate(3600);
        assertTrue(report.violations().isEmpty());
        assertTrue(report.pendingPayments() > 0);
        assertEquals(Decision.Status.IN_PROGRESS, Decision.decide(report, 0, LIMITS).status());
    }

    @ParameterizedTest
    @CsvSource({"19, 0, IN_PROGRESS", "20, 0, SUCCEEDED", "19, 100, FAILED"})
    void sampleThreshold(int orders, long elapsedSeconds, Decision.Status expected) throws Exception {
        place(Fault.NONE, orders);
        assertEquals(expected, Decision.decide(evaluate(0), elapsedSeconds, LIMITS).status());
    }

    @Test
    void couponCoverageIsRequired() throws Exception {
        place(Fault.NONE, 20); // 10 coupon orders
        var stricter = new Decision.Limits(20, 11, 100);
        assertEquals(Decision.Status.IN_PROGRESS, Decision.decide(evaluate(0), 0, stricter).status());
    }
}
