package com.dh.order.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * 끝나지 않은 고객 통지·재고 보상의 건수를 게이지로 낸다. 값은 DB 전체 기준이라 파드가 여러 개면 모두 같은
 * 값을 낸다 — 합치지 말고 {@code max} 로 볼 것.
 *
 * <p>스크레이프 때마다 조회하지 않고 주기적으로 갱신해 둔다. DB 가 멈췄을 때 {@code /actuator/prometheus} 까지
 * 커넥션을 기다리며 멈추면 정작 장애 때 다른 지표를 못 본다. 조회하지 못한 동안은 낡은 값 대신 NaN 이다.
 *
 * @author leedohyun
 * @since 2026-12-22
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/80">order.api#80</a>
 */
@Component
public class BacklogMetrics {

    private static final Logger log = LoggerFactory.getLogger(BacklogMetrics.class);

    static final String NOTIFICATIONS = "order.notification.failures.pending";
    static final String COMPENSATIONS = "order.inventory.compensations.pending";

    private static final List<String> NOTIFICATION_STATUSES = List.of("PENDING", "EXHAUSTED");
    private static final List<String> COMPENSATION_STATUSES = List.of("WATCHING", "RESTORING");

    private final JdbcTemplate jdbc;
    private final Map<String, Double> values = new ConcurrentHashMap<>();

    public BacklogMetrics(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        // 재시도 중(PENDING)과 자동으로는 더 보내지 않는 것(EXHAUSTED)은 대응이 달라 상태로 나눈다.
        register(registry, NOTIFICATIONS, "아직 전달되지 않은 고객 통지 건수", NOTIFICATION_STATUSES);
        // WATCHING 은 결제가 진행되는 동안 잠깐 생기는 정상 상태다. 오래 남는 RESTORING 이 이상 신호다.
        register(registry, COMPENSATIONS, "정리되지 않은 재고 보상 건수", COMPENSATION_STATUSES);
    }

    private void register(MeterRegistry registry, String name, String description, List<String> statuses) {
        for (String status : statuses) {
            String key = name + status;
            values.put(key, Double.NaN);
            Gauge.builder(name, () -> values.get(key))
                    .description(description).tag("status", status).register(registry);
        }
    }

    @Scheduled(
            fixedDelayString = "${app.backlog-metrics.refresh-interval:30s}",
            initialDelayString = "${app.backlog-metrics.initial-delay:0s}")
    public void refresh() {
        try {
            update(NOTIFICATIONS, NOTIFICATION_STATUSES, """
                    SELECT status, count(*) FROM notification_failures WHERE status <> 'RESOLVED' GROUP BY status
                    """);
            update(COMPENSATIONS, COMPENSATION_STATUSES, """
                    SELECT status, count(*) FROM inventory_compensations WHERE status <> 'DONE' GROUP BY status
                    """);
        } catch (RuntimeException e) {
            values.replaceAll((key, old) -> Double.NaN);
            log.warn("미해결 건수 조회 실패 - 게이지를 비워 둔다", e);
        }
    }

    private void update(String name, List<String> statuses, String sql) {
        Map<String, Double> counts = new HashMap<>();
        jdbc.query(sql, rs -> {
            counts.put(rs.getString(1), rs.getDouble(2));
        });
        // 행이 없는 상태는 결과에 나오지 않는다 - 0 으로 채워야 해소된 뒤에도 옛 값이 남지 않는다.
        statuses.forEach(status -> values.put(name + status, counts.getOrDefault(status, 0.0)));
    }
}
