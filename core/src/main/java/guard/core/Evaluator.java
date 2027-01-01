package guard.core;

import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Independent oracle: deliberately does NOT reuse the application's pricing code.
 * Read-only. All timestamps come from the database clock.
 */
public final class Evaluator {
    private static final Map<String, Long> CATALOG = Map.of("SKU-A", 49_999L, "SKU-B", 19_999L, "SKU-C", 101L);

    public static long expectedTotal(long subtotal, String coupon) {
        return "SAVE10".equals(coupon) ? subtotal - subtotal / 10 : subtotal;
    }

    public static Report evaluate(Connection c, String releaseId, int graceSeconds) throws SQLException {
        c.setAutoCommit(false);
        c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ); // one consistent snapshot
        try {
            List<Report.Violation> bad = new ArrayList<>();
            Instant now = null;
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT clock_timestamp()")) {
                rs.next();
                now = rs.getTimestamp(1).toInstant();
            }

            Map<String, Long> subtotals = new HashMap<>();
            try (PreparedStatement p = c.prepareStatement("SELECT l.order_id, l.sku, l.qty FROM order_lines l "
                    + "JOIN orders o USING (order_id) WHERE o.release_id = ?")) {
                p.setString(1, releaseId);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next())
                        subtotals.merge(rs.getString(1), CATALOG.get(rs.getString(2)) * rs.getInt(3), Long::sum);
                }
            }

            int orders = 0, coupons = 0, pending = 0;
            try (PreparedStatement p = c.prepareStatement("SELECT o.order_id, o.coupon, o.total_paise, o.created_at, "
                    + "p.amount_paise, o.created_at < clock_timestamp() - make_interval(secs => ?) AS overdue "
                    + "FROM orders o LEFT JOIN payments p USING (order_id) WHERE o.release_id = ? ORDER BY o.created_at")) {
                p.setInt(1, graceSeconds);
                p.setString(2, releaseId);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        orders++;
                        String id = rs.getString("order_id");
                        String coupon = rs.getString("coupon");
                        if (coupon != null) coupons++;
                        long total = rs.getLong("total_paise");
                        Instant at = rs.getTimestamp("created_at").toInstant();
                        long expected = expectedTotal(subtotals.getOrDefault(id, 0L), coupon);
                        if (total != expected)
                            bad.add(new Report.Violation(id, "INV_TOTAL_MISMATCH", expected, total, at));
                        long paid = rs.getLong("amount_paise");
                        if (rs.wasNull()) {
                            if (rs.getBoolean("overdue"))
                                bad.add(new Report.Violation(id, "INV_MISSING_PAYMENT", total, 0, at));
                            else pending++;
                        } else if (paid != total) {
                            bad.add(new Report.Violation(id, "INV_PAYMENT_MISMATCH", total, paid, at));
                        }
                    }
                }
            }

            // Every extra order for a cart the canary touched, even if the retry landed on stable.
            try (PreparedStatement p = c.prepareStatement("SELECT order_id, total_paise, created_at FROM ("
                    + " SELECT order_id, total_paise, created_at, row_number() OVER "
                    + "  (PARTITION BY customer_id, cart_id ORDER BY created_at, order_id) AS n FROM orders"
                    + "  WHERE (customer_id, cart_id) IN (SELECT customer_id, cart_id FROM orders WHERE release_id = ?)"
                    + ") t WHERE n > 1")) {
                p.setString(1, releaseId);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next())
                        bad.add(new Report.Violation(rs.getString(1), "INV_DUPLICATE_ORDER", 0, rs.getLong(2),
                                rs.getTimestamp(3).toInstant()));
                }
            }
            return new Report(releaseId, orders, coupons, pending, now, bad);
        } finally {
            c.rollback();
        }
    }
}
