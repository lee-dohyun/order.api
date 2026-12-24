-- 미결제 주문 유효기간 및 자동 만료 사유(order.api#91).
-- 결제창 이탈 등으로 CREATED 상태로 남은 주문이 오래된 가격·할인·배송비로 뒤늦게 결제되는 것을 막는다.
ALTER TABLE orders
    ADD COLUMN IF NOT EXISTS expires_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS cancel_reason VARCHAR(50);

UPDATE orders
SET expires_at = created_at + INTERVAL '30 minutes'
WHERE status = 'CREATED' AND expires_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_orders_created_expires_at
    ON orders (expires_at)
    WHERE status = 'CREATED' AND expires_at IS NOT NULL;
