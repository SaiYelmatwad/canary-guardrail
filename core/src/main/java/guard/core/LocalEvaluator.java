package guard.core;

import java.nio.file.*;
import java.sql.*;

/** Local stand-in for the ECS hook: polls until there is a verdict and writes it to a file. */
public final class LocalEvaluator {
    static String env(String k, String d) { return System.getenv().getOrDefault(k, d); }

    public static void main(String[] args) throws Exception {
        String release = env("RELEASE_ID", "local-canary");
        var limits = new Decision.Limits(Integer.parseInt(env("MIN_SAMPLE", "50")),
                Integer.parseInt(env("MIN_COUPON", "10")), Long.parseLong(env("TIMEOUT_SECONDS", "120")));
        int grace = Integer.parseInt(env("GRACE_SECONDS", "5"));
        Path out = Path.of(env("VERDICT_FILE", "reports/verdict.json"));
        Long start = null; // the timeout starts with the first canary order, not at container boot
        while (true) {
            try (Connection c = DriverManager.getConnection(env("DB_URL", ""), env("DB_USER", "guard"), env("DB_PASSWORD", "guard"))) {
                Report r = Evaluator.evaluate(c, release, grace);
                if (start == null && r.canaryOrders() > 0) start = System.nanoTime();
                long elapsed = start == null ? 0 : (System.nanoTime() - start) / 1_000_000_000L;
                var d = Decision.decide(r, elapsed, limits);
                System.out.println(d.status() + " " + d.reason() + " sample=" + r.canaryOrders());
                if (d.status() != Decision.Status.IN_PROGRESS) {
                    Path tmp = out.resolveSibling("verdict.tmp");
                    Files.writeString(tmp, r.toJson(d.status().name(), d.reason()));
                    Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE);
                    return;
                }
            } catch (SQLException e) {
                System.out.println("waiting for database: " + e.getMessage());
            }
            Thread.sleep(2000);
        }
    }
}
