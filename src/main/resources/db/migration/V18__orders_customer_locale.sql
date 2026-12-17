-- 주문 생성 시점의 고객 요청 로케일(ko/en/zh/ja) 스냅샷(order.api#44).
-- 출고·배송완료·환불 등 관리자/비동기 트리거 메일도 고객 언어로 발송하기 위해 저장한다.
ALTER TABLE orders
    ADD COLUMN IF NOT EXISTS customer_locale VARCHAR(10) NOT NULL DEFAULT 'ko';
