package guard.app;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Map;

@SpringBootApplication
@RestController
public class Application {
    private OrderService service;

    public static void main(String[] args) { SpringApplication.run(Application.class, args); }

    @Bean
    OrderService orderService(DataSource ds, @Value("${RELEASE_ID:baseline}") String release,
                              @Value("${FAULT:NONE}") OrderService.Fault fault) throws Exception {
        service = new OrderService(ds, release, fault);
        service.init();
        return service;
    }

    @PostMapping("/orders")
    OrderService.Order create(@RequestHeader("Idempotency-Key") String key, @RequestBody OrderService.Request body) throws SQLException {
        return service.create(key, body);
    }

    /** Intentionally technical only: a business bug keeps returning 200 here. */
    @GetMapping("/health")
    Map<String, String> health() { return Map.of("status", "UP"); }

    @ExceptionHandler(OrderService.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict(Exception e) { return Map.of("error", e.getMessage()); }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid(Exception e) { return Map.of("error", e.getMessage()); }
}
