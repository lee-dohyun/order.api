package com.dh.order.service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.dh.order.claim.ClaimReason;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code notification_failures}(V15, V19) 의 상태 전이. {@link InventoryCompensationStore} 와 같은 이유로 전이는
 * 전부 조건부 UPDATE 한 문장이고, 발송(SMTP·HTTP)은 여기 트랜잭션 밖에서 {@link NotificationRetryWorker} 가 한다.
 *
 * @author leedohyun
 * @since 2026-12-22
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/80">order.api#80</a>
 */
@Component
public class NotificationFailureStore {

    /** 주문에서 다시 읽을 수 없는 본문 값. 종류마다 쓰는 것만 채우고 나머지는 null 이다. */
    public record Params(
            String carrier, String trackingNumber, BigDecimal amount, String reason, ClaimReason claimReason) {

        static final Params NONE = new Params(null, null, null, null, null);
    }

    /**
     * 워커가 넘겨받는 재시도 한 건. {@code attempts} 는 이번 시도를 포함한 횟수이자 소유권 확인 값이다.
     * {@code kind}·{@code params} 는 읽은 그대로다 — 집는 트랜잭션 안에서 해석하다 던지면 집기가 롤백돼
     * 해석 못 하는 행 하나가 큐 맨 앞을 영원히 막는다.
     */
    public record Task(Long id, Long orderId, String kind, String params, int attempts) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Duration retryDelay;
    private final Duration maxRetryDelay;
    private final int maxAttempts;
    private final Duration maxAge;
    private final Duration lease;

    public NotificationFailureStore(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            @Value("${app.notification-retry.retry-delay:1m}") Duration retryDelay,
            @Value("${app.notification-retry.max-retry-delay:6h}") Duration maxRetryDelay,
            @Value("${app.notification-retry.max-attempts:10}") int maxAttempts,
            @Value("${app.notification-retry.max-age:24h}") Duration maxAge,
            @Value("${app.notification-retry.lease:10m}") Duration lease) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.retryDelay = retryDelay;
        this.maxRetryDelay = maxRetryDelay;
        this.maxAttempts = maxAttempts;
        this.maxAge = maxAge;
        this.lease = lease;
    }

    /** 첫 발송 실패를 재시도 대기로 남긴다. */
    @Transactional
    public void record(Long orderId, NotificationKind kind, Params params, String error) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO notification_failures
                       (order_id, kind, params, last_error, status, attempts, next_retry_at, created_at)
                VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?)
                """, orderId, kind.name(), toJson(params), trim(error),
                Timestamp.valueOf(now.plus(backoff(0))), Timestamp.valueOf(now));
    }

    /**
     * 재시도할 행 하나를 집는다. 집는 순간 {@code attempts} 를 올리고 {@code next_retry_at} 을 임대 시간만큼
     * 민 채 커밋한다 — 파드가 여러 개여도 한 행은 한 쪽만 얻고, 발송 중에 파드가 죽어도 횟수가 세어져 있어
     * 같은 행이 끝없이 되살아나지 않는다. 임대는 한 번의 발송이 걸릴 수 있는 시간보다 길어야 한다.
     */
    @Transactional
    public Optional<Task> claimNext() {
        LocalDateTime now = LocalDateTime.now();
        return jdbc.query("""
                UPDATE notification_failures
                   SET attempts = attempts + 1, next_retry_at = ?
                 WHERE id = (
                        SELECT id FROM notification_failures
                         WHERE status = 'PENDING' AND next_retry_at <= ? AND attempts < ? AND created_at > ?
                         ORDER BY next_retry_at
                         LIMIT 1
                           FOR UPDATE SKIP LOCKED)
                RETURNING id, order_id, kind, params, attempts
                """,
                (rs, n) -> new Task(rs.getLong("id"), rs.getLong("order_id"),
                        rs.getString("kind"), rs.getString("params"), rs.getInt("attempts")),
                Timestamp.valueOf(now.plus(lease)), Timestamp.valueOf(now), maxAttempts,
                Timestamp.valueOf(now.minus(maxAge)))
                .stream().findFirst();
    }

    /**
     * 더 시도하지 않을 행을 닫는다: 마지막 시도 중에 죽은 행과, 서비스가 오래 멈춰 있어 이제 보내면 철 지난
     * 안내가 되는 행. 임대 중인 행({@code next_retry_at} 이 미래)은 건드리지 않는다.
     *
     * @return 이번에 닫은 행 수
     */
    @Transactional
    public int exhaustOverdue() {
        LocalDateTime now = LocalDateTime.now();
        return jdbc.update("""
                UPDATE notification_failures SET status = 'EXHAUSTED'
                 WHERE status = 'PENDING' AND next_retry_at <= ? AND (attempts >= ? OR created_at <= ?)
                """, Timestamp.valueOf(now), maxAttempts, Timestamp.valueOf(now.minus(maxAge)));
    }

    /** 보냈다(또는 받을 대상이 없다). 임대가 지났더라도 이미 나간 것은 나간 것이므로 횟수를 따지지 않는다. */
    @Transactional
    public void markResolved(Long id) {
        jdbc.update("""
                UPDATE notification_failures SET status = 'RESOLVED', resolved_at = ? WHERE id = ?
                """, Timestamp.valueOf(LocalDateTime.now()), id);
    }

    /**
     * 재시도도 실패했다. 상한이면 {@code EXHAUSTED}, 아니면 간격을 두 배로 늘려 다시 대기시킨다. {@code attempts} 가
     * 그대로일 때만 쓴다 — 임대가 지나 다른 쪽이 다시 집은 행의 결과를 늦게 온 실패가 덮지 않게.
     *
     * @return 이번 실패로 소진됐으면 true
     */
    @Transactional
    public boolean markFailed(Task task, String error) {
        boolean exhausted = task.attempts() >= maxAttempts;
        int updated = jdbc.update("""
                UPDATE notification_failures SET status = ?, last_error = ?, next_retry_at = ?
                 WHERE id = ? AND status = 'PENDING' AND attempts = ?
                """, exhausted ? "EXHAUSTED" : "PENDING", trim(error),
                Timestamp.valueOf(LocalDateTime.now().plus(backoff(task.attempts()))), task.id(), task.attempts());
        return exhausted && updated == 1;
    }

    /** {@code retryDelay × 2^attempts}, 상한 {@code maxRetryDelay}. */
    private Duration backoff(int attempts) {
        Duration delay = retryDelay.multipliedBy(1L << Math.min(attempts, 20));
        return delay.compareTo(maxRetryDelay) > 0 ? maxRetryDelay : delay;
    }

    private String toJson(Params params) {
        try {
            return objectMapper.writeValueAsString(params);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("통지 재시도 값을 저장할 수 없다", e);
        }
    }

    /** {@link Task#params} 를 해석한다. */
    public Params parseParams(String json) {
        try {
            return objectMapper.readValue(json, Params.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("통지 재시도 값을 읽을 수 없다", e);
        }
    }

    private static String trim(String error) {
        return error == null || error.length() <= 500 ? error : error.substring(0, 500);
    }
}
