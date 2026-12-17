-- 부하 테스트 및 대규모 데이터 EXPLAIN ANALYZE(gateway#336, order.api#74) 후속:
-- orders / order_items 주요 조회 경로의 누락 인덱스 추가.
-- 운영 DB 규모(orders 7건, order_items 7건)가 작아 일반 CREATE INDEX 도 수 ms 내 완료된다.

-- Q6: OrderRepository.findByIdWithItems(id) — order_items(400k행) Seq Scan 해소 (74.87ms -> 0.59ms)
CREATE INDEX IF NOT EXISTS idx_order_items_order_id
    ON order_items (order_id);

-- Q8/Q10: AdminOrderSearch 상태+기간 필터 및 등급 배치 집계 — orders Parallel Seq Scan 해소 (35.30ms -> 0.54ms)
CREATE INDEX IF NOT EXISTS idx_orders_status_created
    ON orders (status, created_at DESC);

-- Q7: OrderRepository.findMineBetween — 회원 주문 최신순 정렬 + 기간 필터 커버 (18.18ms -> 0.62ms)
CREATE INDEX IF NOT EXISTS idx_orders_customer_created
    ON orders (customer_id, created_at DESC, id DESC);

-- Q7: findMineBetween 레거시(customer_id IS NULL) 이메일 폴백 분기용 부분 인덱스
CREATE INDEX IF NOT EXISTS idx_orders_legacy_email
    ON orders (customer_email)
    WHERE customer_id IS NULL;
