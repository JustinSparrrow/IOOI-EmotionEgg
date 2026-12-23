package com.iooi.health;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务信息与健康探活接口（对齐原 Go 项目的 GET / 与 GET /healthz 契约）。
 *
 * <p>强弱依赖分级原则：
 * <ul>
 *   <li>PostgreSQL 是强依赖：不可用时返回 503（unhealthy），通知负载均衡器摘除流量。</li>
 *   <li>Redis 是弱依赖（仅用于异步队列分发）：不可用时返回 200 但标记 status=degraded，不阻断主链路写入。</li>
 * </ul>
 */
@RestController
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);
    private static final ZoneId SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;
    private final RedisConnectionFactory redisConnectionFactory;

    public HealthController(JdbcTemplate jdbcTemplate, RedisConnectionFactory redisConnectionFactory) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisConnectionFactory = redisConnectionFactory;
    }

    @GetMapping("/")
    public ServiceInfo index() {
        return new ServiceInfo(
                "iooi-emotion-egg",
                "0.0.1-SNAPSHOT",
                "running",
                OffsetDateTime.now(SHANGHAI_ZONE)
        );
    }

    @GetMapping("/healthz")
    public ResponseEntity<HealthReport> healthz() {
        ComponentStatus dbStatus = checkPostgres();
        ComponentStatus redisStatus = checkRedis();

        OffsetDateTime now = OffsetDateTime.now(SHANGHAI_ZONE);
        if (!dbStatus.up()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new HealthReport("unhealthy", now, dbStatus, redisStatus));
        }

        String overall = redisStatus.up() ? "ok" : "degraded";
        return ResponseEntity.ok(new HealthReport(overall, now, dbStatus, redisStatus));
    }

    private ComponentStatus checkPostgres() {
        try {
            Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            if (result != null && result == 1) {
                return ComponentStatus.ok("PostgreSQL reachable");
            }
            return ComponentStatus.down("Unexpected probe result: " + result);
        } catch (Exception ex) {
            log.warn("PostgreSQL health check failed: {}", ex.getMessage());
            return ComponentStatus.down(ex.getMessage());
        }
    }

    private ComponentStatus checkRedis() {
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            String pong = connection.ping();
            if ("PONG".equalsIgnoreCase(pong)) {
                return ComponentStatus.ok("Redis reachable");
            }
            return ComponentStatus.down("Unexpected ping response: " + pong);
        } catch (Exception ex) {
            log.warn("Redis health check failed (non-blocking): {}", ex.getMessage());
            return ComponentStatus.down(ex.getMessage());
        }
    }

    public record ServiceInfo(
            String service,
            String version,
            String status,
            OffsetDateTime timestamp
    ) {}

    public record ComponentStatus(
            boolean up,
            String detail
    ) {
        static ComponentStatus ok(String detail) {
            return new ComponentStatus(true, detail);
        }

        static ComponentStatus down(String detail) {
            return new ComponentStatus(false, detail);
        }
    }

    public record HealthReport(
            String status,
            OffsetDateTime timestamp,
            ComponentStatus database,
            ComponentStatus redis
    ) {}
}
