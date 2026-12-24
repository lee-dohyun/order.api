package com.dh.order.service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 유효기간이 지난 미결제(CREATED) 주문을 한 묶음씩 {@code CANCELLED / PAYMENT_EXPIRED} 로 닫는다(order.api#91).
 *
 * <p>{@code FOR UPDATE SKIP LOCKED} 로 다중 파드에서도 같은 행을 중복 처리하지 않으며,
 * {@code inventory_compensations} 에 {@code WATCHING}·{@code RESTORING} 행이 있는 주문(결제 진행 중이거나
 * 보상 복원 중)은 건드리지 않는다.
 */
@Service
public class OrderExpirationService {

    private final JdbcTemplate jdbc;

    public OrderExpirationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 만료된 미결제 주문을 최대 {@code batchSize}건 닫고 닫은 건수를 돌려준다.
     *
     * @param now 현재 시각(파드 기준 UTC LocalDateTime)
     * @param ttl {@code expires_at} 이 비어 있는 레거시 행에 적용할 기본 유효기간
     * @param batchSize 한 번의 트랜잭션에서 처리할 최대 건수
     */
    @Transactional
    public int expireBatch(LocalDateTime now, Duration ttl, int batchSize) {
        List<Long> expiredIds = jdbc.queryForList("""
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
                """, Long.class, (double) ttl.toSeconds(), Timestamp.valueOf(now), batchSize);
        return expiredIds.size();
    }
}
