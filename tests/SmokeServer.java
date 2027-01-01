import com.sun.net.httpserver.HttpServer;
import guard.app.OrderService;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** Test double for the Spring layer only: stable on :8081, canary on :8082. Parses loadgen.py's JSON. */
public class SmokeServer {
    static String text(String body, String key) {
        var m = Pattern.compile("\"" + key + "\": \"([^\"]*)\"").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    public static void main(String[] args) throws Exception {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("DB_URL"));
        ds.setUser(System.getenv("DB_USER"));
        ds.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "guard"));
        start(8081, new OrderService(ds, "baseline", OrderService.Fault.NONE));
        start(8082, new OrderService(ds, "local-canary", OrderService.Fault.valueOf(args[0])));
    }

    static void start(int port, OrderService service) throws Exception {
        service.init();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 100);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/orders", x -> {
            try {
                String body = new String(x.getRequestBody().readAllBytes());
                var lines = new HashMap<String, Integer>();
                var m = Pattern.compile("\"(SKU-\\w)\": (\\d+)").matcher(body);
                while (m.find()) lines.put(m.group(1), Integer.parseInt(m.group(2)));
                var o = service.create(x.getRequestHeaders().getFirst("Idempotency-Key"), new OrderService.Request(
                        text(body, "customerId"), text(body, "cartId"), text(body, "coupon"), lines));
                var out = String.format("{\"orderId\":\"%s\",\"releaseId\":\"%s\",\"totalPaise\":%d,\"paymentPaise\":%s,"
                        + "\"createdAt\":\"%s\"}", o.orderId(), o.releaseId(), o.totalPaise(), o.paymentPaise(), o.createdAt()).getBytes();
                x.sendResponseHeaders(200, out.length);
                x.getResponseBody().write(out);
            } catch (Exception e) {
                e.printStackTrace();
                x.sendResponseHeaders(500, -1);
            }
            x.close();
        });
        server.start();
    }
}
