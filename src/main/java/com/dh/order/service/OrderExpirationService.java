package com.dh.order.service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 유효기간이 지난 미결제(CREATED) 주문을 한 묶음씩 {@code CANCELLED / PAYMENT_EXPIRED} 로 닫는다(order.api#91).
 *
 * <p>{@code FOR UPDATE SKIP LOCKED} 로 다중 파드에서도 같은 행을 중복 처리하지 않으며,
 * {@code inventory_compensations} 에 {@code WATCHING}·{@code RESTORING} 행이 있는 주문(결제 진행 중이거나
 * 보상 복원 중)은 건드리지 않는다.
 *
 * <p>만료 인앱 알림은 DB 커밋이 끝난 뒤 트랜잭션 밖에서 전송해 원격 HTTP 대기 중 행 잠금·커넥션 점유를 피한다.
 *
 * @author leedohyun
 * @since 2026-12-25
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/91">order.api#91</a>
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
 */
@Service
public class OrderExpirationService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final OrderNotificationService notificationService;

    public OrderExpirationService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            OrderNotificationService notificationService) {
        this.jdbc = jdbc;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.notificationService = notificationService;
    }

    /**
     * 만료된 미결제 주문을 최대 {@code batchSize}건 닫고, 커밋 이후 만료 알림을 보낸 뒤 닫은 건수를 돌려준다.
     *
     * @param now 현재 시각(파드 기준 UTC LocalDateTime)
     * @param ttl {@code expires_at} 이 비어 있는 레거시 행에 적용할 기본 유효기간
     * @param batchSize 한 번의 트랜잭션에서 처리할 최대 건수
     */
    public int expireBatch(LocalDateTime now, Duration ttl, int batchSize) {
        List<Long> expiredIds = transactionTemplate.execute(status -> jdbc.queryForList("""
                WITH expired AS (
                  SELECT o.id
                  FROM orders o
                  WHERE o.status = 'CREATED'
                    AND COALESCE(o.expires_at, o.created_at + (? * interval '1 second')) <= ?
                    AND NOT EXISTS (
                      SELECT 1 FROM inventory_compensations ic
                      WHERE ic.order_id = o.id AND ic.status IN ('WATCHING', 'RESTORING')
                    )
                  ORDER BY o.id
                  LIMIT ?
                  FOR UPDATE SKIP LOCKED
                )
                UPDATE orders o
                SET status = 'CANCELLED', cancel_reason = 'PAYMENT_EXPIRED'
                FROM expired
                WHERE o.id = expired.id AND o.status = 'CREATED'
                RETURNING o.id
                """, Long.class, (double) ttl.toSeconds(), Timestamp.valueOf(now), batchSize));
        if (expiredIds == null || expiredIds.isEmpty()) {
            return 0;
        }
        // 트랜잭션 커밋 이후 원격 알림 호출을 수행해 커넥션 홀드와 롤백 불일치를 막는다(order.api#94).
        for (Long orderId : expiredIds) {
            notificationService.notifyOrderExpired(orderId);
        }
        return expiredIds.size();
    }

    /**
     * 만료 워커가 아직 돌기 전에 같은 멱등 키로 재주문이 들어온 경우, 해당 미결제 주문이
     * 유효기간을 지났다면 단일 조건부 UPDATE 로 {@code CANCELLED / PAYMENT_EXPIRED} 로 닫는다(order.api#93).
     *
     * <p>{@link #expireBatch} 와 동일하게 {@code inventory_compensations} 에
     * {@code WATCHING}·{@code RESTORING} 행이 있는 주문은 건드리지 않으며,
     * 만료 알림은 DB 커밋 이후 트랜잭션 밖에서 전송한다.
     *
     * @param orderId 닫을 대상 주문 ID
     * @param now 현재 시각(파드 기준 UTC LocalDateTime)
     * @param ttl {@code expires_at} 이 비어 있는 레거시 행에 적용할 기본 유효기간
     * @return 실제로 만료 취소 처리됐으면 {@code true}, 이미 처리됐거나 보상 진행 중·미만료면 {@code false}
     * @author leedohyun
     * @since 2026-12-27
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/93">order.api#93</a>
     */
    public boolean expireIfOverdue(Long orderId, LocalDateTime now, Duration ttl) {
        Boolean expired = transactionTemplate.execute(status -> {
            int updated = jdbc.update("""
                    UPDATE orders o
                    SET status = 'CANCELLED', cancel_reason = 'PAYMENT_EXPIRED'
                    WHERE o.id = ?
                      AND o.status = 'CREATED'
                      AND COALESCE(o.expires_at, o.created_at + (? * interval '1 second')) <= ?
                      AND NOT EXISTS (
                        SELECT 1 FROM inventory_compensations ic
                        WHERE ic.order_id = o.id AND ic.status IN ('WATCHING', 'RESTORING')
                      )
                    """, orderId, (double) ttl.toSeconds(), Timestamp.valueOf(now));
            return updated > 0;
        });
        if (!Boolean.TRUE.equals(expired)) {
            return false;
        }
        // 트랜잭션 커밋 이후 원격 알림 호출을 수행해 커넥션 홀드와 롤백 불일치를 막는다(order.api#94).
        notificationService.notifyOrderExpired(orderId);
        return true;
    }
}
