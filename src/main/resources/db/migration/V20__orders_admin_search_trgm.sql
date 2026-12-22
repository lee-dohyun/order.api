-- V20: 관리자 주문 키워드 검색(AdminOrderSearch) 부분 일치용 pg_trgm GIN 인덱스 (order.api#79, gateway#336 후속).
-- AdminOrderSearch 는 lower(orderer_name / customer_email / guest_email) LIKE '%...%' ESCAPE '\' 와
-- 숫자·하이픈 검색 시 replace(replace(orderer_phone, '-', ''), ' ', '') LIKE '%...%' 를 OR 로 묶는다.
-- B-tree 인덱스를 쓸 수 없어 주문 20만 건 규모에서 Parallel Seq Scan 이 발생한다.
-- pg_trgm 은 PostgreSQL 13+ trusted 확장이므로 ordersdb CREATE 권한이 있는 orders_user 도 직접 설치할 수 있다.
-- 검색어가 2글자 이하면 트라이그램이 생성되지 않아 GIN 인덱스로 좁혀지지 않으며(결과 정확도는 동일),
-- 운영 orders 테이블 규모가 작아 일반 CREATE INDEX 도 수 ms 내 완료된다.
CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX IF NOT EXISTS idx_orders_orderer_name_trgm
    ON orders USING gin (lower(orderer_name) gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_orders_customer_email_trgm
    ON orders USING gin (lower(customer_email) gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_orders_guest_email_trgm
    ON orders USING gin (lower(guest_email) gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_orders_orderer_phone_digits_trgm
    ON orders USING gin (replace(replace(orderer_phone, '-', ''), ' ', '') gin_trgm_ops);
