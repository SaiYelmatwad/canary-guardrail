package guard.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import guard.core.*;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsUtilities;
import software.amazon.awssdk.services.s3.S3Client;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;

/** ECS PRODUCTION_TRAFFIC_SHIFT hook. Also: {"mode":"reconcile","releaseId":"..."} for the final report. */
public class Handler implements RequestHandler<Map<String, Object>, Map<String, Object>> {
    private static final S3Client S3 = S3Client.create();

    private static String env(String k) { return System.getenv(k); }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context ctx) {
        boolean reconcile = "reconcile".equals(event.get("mode"));
        String release = reconcile ? String.valueOf(event.get("releaseId")) : env("RELEASE_ID");
        // The initial deployment has no old revision to compare with.
        if (!reconcile && "baseline".equals(release)) return Map.of("hookStatus", "SUCCEEDED");
        try {
            if (!release.matches("[A-Za-z0-9._-]{1,64}")) throw new IllegalArgumentException("bad releaseId");
            Map<?, ?> details = event.get("hookDetails") instanceof Map<?, ?> m ? m : Map.of();
            long now = System.currentTimeMillis() / 1000;
            long startedAt = details.get("startedAt") instanceof Number n ? n.longValue() : now;

            Report report;
            try (Connection c = connect()) {
                report = Evaluator.evaluate(c, release, Integer.parseInt(env("GRACE_SECONDS")));
            }
            if (reconcile) {
                return Map.of("reportKey", save(report, "final", "RECONCILED", "FINAL"), "violations", report.violations().size());
            }
            var d = Decision.decide(report, now - startedAt, new Decision.Limits(Integer.parseInt(env("MIN_SAMPLE")),
                    Integer.parseInt(env("MIN_COUPON")), Long.parseLong(env("TIMEOUT_SECONDS"))));
            ctx.getLogger().log("release=" + release + " status=" + d.status() + " reason=" + d.reason()
                    + " sample=" + report.canaryOrders());
            if (d.status() == Decision.Status.IN_PROGRESS)
                return Map.of("hookStatus", "IN_PROGRESS", "callBackDelay", 30, "hookDetails", Map.of("startedAt", startedAt));
            save(report, d.status().name(), d.status().name(), d.reason());
            return Map.of("hookStatus", d.status().name());
        } catch (Exception e) {
            ctx.getLogger().log("evaluator error, failing closed: " + e);
            if (reconcile) throw new IllegalStateException(e);
            return Map.of("hookStatus", "FAILED");
        }
    }

    private static Connection connect() throws Exception {
        String host = env("DB_HOST"), user = env("DB_USER");
        String token = RdsUtilities.builder().region(Region.of(env("AWS_REGION")))
                .credentialsProvider(DefaultCredentialsProvider.create()).build()
                .generateAuthenticationToken(b -> b.hostname(host).port(5432).username(user));
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", token);
        p.setProperty("sslmode", "require");
        p.setProperty("connectTimeout", "10");
        p.setProperty("socketTimeout", "30");
        return DriverManager.getConnection("jdbc:postgresql://" + host + ":5432/" + env("DB_NAME"), p);
    }

    private static String save(Report r, String prefix, String verdict, String reason) {
        String key = "reports/" + r.releaseId() + "/" + prefix + "-" + r.evaluatedAt().toEpochMilli() + ".json";
        S3.putObject(b -> b.bucket(env("BUCKET")).key(key), RequestBody.fromString(r.toJson(verdict, reason)));
        return key;
    }
}
