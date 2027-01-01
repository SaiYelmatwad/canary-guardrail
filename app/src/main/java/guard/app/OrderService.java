package guard.app;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Synchronous order + payment in one transaction. Faults are switched on per release by config. */
public final class OrderService {
    public enum Fault { NONE, DOUBLE_DISCOUNT, PAYMENT_MISMATCH, DUPLICATE_ORDER, PARTIAL_FAILURE }
    public record Request(String customerId, String cartId, String coupon, Map<String, Integer> lines) {}
    public record Order(String orderId, String releaseId, long totalPaise, Long paymentPaise, Instant createdAt, boolean replayed) {}
    public static final class Conflict extends RuntimeException {
        Conflict() { super("Idempotency-Key reused with a different request"); }
    }

    private static final Map<String, Long> PRICES = Map.of("SKU-A", 49_999L, "SKU-B", 19_999L, "SKU-C", 101L);
    private final DataSource ds;
    private final String releaseId;
    private final Fault fault;

    public OrderService(DataSource ds, String releaseId, Fault fault) {
        this.ds = ds;
        this.releaseId = releaseId;
        this.fault = fault;
    }

    public void init() throws Exception {
        String sql;
        try (InputStream in = OrderService.class.getResourceAsStream("/schema.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SELECT pg_advisory_xact_lock(42)"); // two tasks may start together
            s.execute(sql);
            // On RDS only: a read-only IAM-authenticated user for the evaluator.
            s.execute("""
                DO $$ BEGIN
                  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rds_iam') THEN
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'evaluator') THEN CREATE USER evaluator; END IF;
                    GRANT rds_iam TO evaluator;
                    GRANT SELECT ON orders, order_lines, payments TO evaluator;
                  END IF;
                END $$""");
            c.commit();
        }
    }

    public Order create(String idemKey, Request r) throws SQLException {
        validate(idemKey, r);
        long subtotal = r.lines().entrySet().stream().mapToLong(e -> PRICES.get(e.getKey()) * e.getValue()).sum();
        long discount = "SAVE10".equals(r.coupon()) ? subtotal / 10 : 0;
        long total = subtotal - (fault == Fault.DOUBLE_DISCOUNT ? 2 * discount : discount);
        long payment = fault == Fault.PAYMENT_MISMATCH ? subtotal : total;
        String key = fault == Fault.DUPLICATE_ORDER ? idemKey + ":" + UUID.randomUUID() : idemKey;
        String hash = hash(r);
        UUID id = UUID.randomUUID();

        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement("INSERT INTO orders (order_id, customer_id, cart_id, idem_key, "
                    + "request_hash, release_id, coupon, total_paise) VALUES (?,?,?,?,?,?,?,?) "
                    + "ON CONFLICT (customer_id, idem_key) DO NOTHING")) {
                Object[] v = {id, r.customerId(), r.cartId(), key, hash, releaseId, r.coupon(), total};
                for (int i = 0; i < v.length; i++) p.setObject(i + 1, v[i]);
                if (p.executeUpdate() == 0) { // a concurrent or earlier request won
                    c.rollback();
                    return replay(c, r.customerId(), key, hash);
                }
                for (var line : r.lines().entrySet()) {
                    update(c, "INSERT INTO order_lines VALUES (?,?,?)", id, line.getKey(), line.getValue());
                }
                // Fault: the order commits but the payment step is silently lost for about 1 in 5 carts.
                boolean lost = fault == Fault.PARTIAL_FAILURE && Math.floorMod(r.cartId().hashCode(), 5) == 0;
                if (!lost) update(c, "INSERT INTO payments VALUES (?,?)", id, payment);
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
            Order o = load(c, r.customerId(), key, false);
            c.commit();
            return o;
        }
    }

    private Order replay(Connection c, String customer, String key, String hash) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT request_hash FROM orders WHERE customer_id=? AND idem_key=?")) {
            p.setString(1, customer);
            p.setString(2, key);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                if (!rs.getString(1).equals(hash)) throw new Conflict();
            }
        }
        Order o = load(c, customer, key, true);
        c.commit();
        return o;
    }

    private Order load(Connection c, String customer, String key, boolean replayed) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT o.order_id, o.release_id, o.total_paise, p.amount_paise, o.created_at "
                + "FROM orders o LEFT JOIN payments p USING (order_id) WHERE o.customer_id=? AND o.idem_key=?")) {
            p.setString(1, customer);
            p.setString(2, key);
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                long paid = rs.getLong(4);
                Long payment = rs.wasNull() ? null : paid;
                return new Order(rs.getString(1), rs.getString(2), rs.getLong(3), payment, rs.getTimestamp(5).toInstant(), replayed);
            }
        }
    }

    private static void update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            p.executeUpdate();
        }
    }

    private static void validate(String key, Request r) {
        if (key == null || key.isBlank() || key.length() > 100 || r.customerId() == null || r.cartId() == null
                || (r.coupon() != null && !r.coupon().equals("SAVE10")) || r.lines() == null || r.lines().isEmpty()
                || r.lines().entrySet().stream().anyMatch(e -> !PRICES.containsKey(e.getKey())
                        || e.getValue() == null || e.getValue() < 1 || e.getValue() > 100))
            throw new IllegalArgumentException("invalid order");
    }

    private static String hash(Request r) {
        try {
            String s = r.customerId() + "|" + r.cartId() + "|" + r.coupon() + "|" + new TreeMap<>(r.lines());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
