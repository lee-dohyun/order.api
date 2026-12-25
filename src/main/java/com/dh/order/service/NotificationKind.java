package com.dh.order.service;

/**
 * 고객 통지 한 종류 = 재시도 한 단위. 결제 완료는 메일과 알림함이 따로 실패하므로 값도 둘이다 — 한쪽만
 * 실패했을 때 이미 나간 쪽까지 다시 보내지 않는다. {@code notification_failures.kind} 와 메트릭 태그에 그대로 쓴다.
 *
 * @author leedohyun
 * @since 2026-12-25
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/80">order.api#80</a>
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
 */
public enum NotificationKind {
    PAID,
    PAID_INBOX,
    SHIPPED,
    SHIPPED_INBOX,
    DELIVERED,
    DELIVERED_INBOX,
    REFUNDED,
    REFUNDED_INBOX,
    CLAIM_REJECTED,
    EXCHANGE_SHIPPED,
    ORDER_EXPIRED
}
