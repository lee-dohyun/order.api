-- 미결제 유효기간 만료(CANCELLED / PAYMENT_EXPIRED)된 주문은 멱등 키 유일성 대상에서 제외한다(order.api#93).
-- 장바구니를 그대로 둔 채 유효기간(30분) 뒤 다시 주문할 때 클라이언트가 같은 Idempotency-Key 를 보내도
-- 만료된 주문을 돌려받아 결제에 영구 실패하지 않고 새 주문을 만들 수 있게 한다.
--
-- PostgreSQL 의 부분 인덱스 WHERE 절에서 UNKNOWN 은 FALSE 로 취급되므로,
-- NOT (status = 'CANCELLED' AND cancel_reason = 'PAYMENT_EXPIRED') 를 쓰면
-- cancel_reason IS NULL 인 일반 취소(수동 취소 등) 주문까지 인덱스에서 빠진다.
-- 이를 막기 위해 IS DISTINCT FROM 으로 NULL 안전하게 비교한다.
DROP INDEX IF EXISTS uq_orders_idempotency_key;

CREATE UNIQUE INDEX uq_orders_idempotency_key
    ON orders (idempotency_key)
    WHERE idempotency_key IS NOT NULL
      AND (status <> 'CANCELLED' OR cancel_reason IS DISTINCT FROM 'PAYMENT_EXPIRED');
