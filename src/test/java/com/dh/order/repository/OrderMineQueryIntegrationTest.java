package com.dh.order.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.dh.order.domain.Order;
import com.dh.order.domain.OrderStatus;
import com.dh.order.dto.OrderDtos.OrderSummaryResponse;
import com.dh.order.service.OrderService;

/**
 * 내 주문 목록의 기간·페이징(gateway#321). 소유자 조건은 기존 {@code findMine} 과 같아야 한다 — 남의 주문이
 * 섞이면 그대로 개인정보 노출이다. JPQL 의 날짜 비교·정렬·페이징은 실제 Postgres 에서만 의미가 있어
 * 통합 테스트로 고정한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class OrderMineQueryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private OrderService orderService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 10, 1, 0, 0);

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM order_items");
        jdbcTemplate.update("DELETE FROM orders");
        insert("me", null, BASE.minusDays(40));
        insert("me", null, BASE.minusDays(10));
        insert("me", null, BASE.minusDays(5));
        insert("me", null, BASE.minusDays(1));
        insert("other", null, BASE.minusDays(5));
        // 회원 키가 생기기 전 이메일로만 남은 옛 주문 — 기존 findMine 과 같은 규칙으로 포함된다.
        insert(null, "me@example.com", BASE.minusDays(3));
    }

    @Test
    @DisplayName("기간 안의 내 주문만, 최신순으로 — 남의 주문은 섞이지 않는다")
    void filtersByPeriodAndOwner() {
        var result = orderRepository.findMineBetween("me", "me@example.com",
                BASE.minusDays(11), BASE, Pageable.unpaged());

        assertThat(result).extracting(Order::getCreatedAt).containsExactly(
                BASE.minusDays(1), BASE.minusDays(3), BASE.minusDays(5), BASE.minusDays(10));
        assertThat(result).noneMatch(o -> "other".equals(o.getCustomerId()));
    }

    @Test
    @DisplayName("끝 시각은 포함하지 않는다(반열린 구간) — 하루 단위로 이어 붙여도 겹치지 않는다")
    void upperBoundIsExclusive() {
        var result = orderRepository.findMineBetween("me", null,
                BASE.minusDays(10), BASE.minusDays(5), Pageable.unpaged());

        assertThat(result).extracting(Order::getCreatedAt).containsExactly(BASE.minusDays(10));
    }

    @Test
    @DisplayName("페이지 단위로 자른다")
    void pages() {
        var first = orderRepository.findMineBetween("me", "me@example.com",
                BASE.minusYears(1), BASE, PageRequest.of(0, 2));
        var second = orderRepository.findMineBetween("me", "me@example.com",
                BASE.minusYears(1), BASE, PageRequest.of(1, 2));

        assertThat(first).extracting(Order::getCreatedAt).containsExactly(BASE.minusDays(1), BASE.minusDays(3));
        assertThat(second).extracting(Order::getCreatedAt).containsExactly(BASE.minusDays(5), BASE.minusDays(10));
    }

    @Test
    @DisplayName("내 주문 목록은 상태·검색어(주문번호/상품명 대소문자 무시)로 거르고 배치 조회로 대표 상품명을 채운다 (order.api#94)")
    void getMyOrdersFiltersAndPopulatesRepresentativeProductName() {
        long multiItemOrderId = insertReturningId("me", null, "PAID", BASE.minusDays(2));
        insertItem(multiItemOrderId, "Wireless Earbuds Pro");
        insertItem(multiItemOrderId, "Charging Case");

        long deliveredOrderId = insertReturningId("me", null, "DELIVERED", BASE.minusDays(1));
        insertItem(deliveredOrderId, "Mechanical Keyboard");

        long emptyItemOrderId = insertReturningId("me", null, "CANCELLED", BASE.minusDays(3));

        // 타인 주문 — 동일한 상품명이어도 절대 노출되면 안 된다.
        long otherOrderId = insertReturningId("other", null, "PAID", BASE.minusDays(2));
        insertItem(otherOrderId, "Wireless Earbuds Pro");

        // 필터 없음: 대표 상품명(첫 품목)과 품목 수, 빈 품목 주문의 null 검증
        var all = orderService.getMyOrders("me", null, null, null, null, null, 0, 20);
        assertThat(all).extracting(OrderSummaryResponse::id, OrderSummaryResponse::itemCount,
                        OrderSummaryResponse::representativeProductName)
                .contains(
                        org.assertj.core.groups.Tuple.tuple(deliveredOrderId, 1, "Mechanical Keyboard"),
                        org.assertj.core.groups.Tuple.tuple(multiItemOrderId, 2, "Wireless Earbuds Pro"),
                        org.assertj.core.groups.Tuple.tuple(emptyItemOrderId, 0, null));
        assertThat(all).noneMatch(o -> o.id().equals(otherOrderId));

        // 상태 필터 (setUp 에서 만든 PAID 4건 + multiItemOrderId = 5건, DELIVERED·CANCELLED·타인 주문 제외)
        var paidOnly = orderService.getMyOrders("me", null, null, null, OrderStatus.PAID, null, 0, 20);
        assertThat(paidOnly)
                .allMatch(o -> "PAID".equals(o.status()))
                .extracting(OrderSummaryResponse::id)
                .contains(multiItemOrderId)
                .doesNotContain(deliveredOrderId, emptyItemOrderId, otherOrderId);

        // 상품명 대소문자 무시 검색
        var byName = orderService.getMyOrders("me", null, null, null, null, "earbuds", 0, 20);
        assertThat(byName).extracting(OrderSummaryResponse::id).containsExactly(multiItemOrderId);

        // 숫자 주문번호 검색 (본인 주문만)
        var byId = orderService.getMyOrders("me", null, null, null, null, String.valueOf(deliveredOrderId), 0, 20);
        assertThat(byId).extracting(OrderSummaryResponse::id).containsExactly(deliveredOrderId);

        // 타인 주문번호 검색은 빈 결과
        var byOtherId = orderService.getMyOrders("me", null, null, null, null, String.valueOf(otherOrderId), 0, 20);
        assertThat(byOtherId).isEmpty();
    }

    private void insert(String customerId, String email, LocalDateTime createdAt) {
        insertReturningId(customerId, email, "PAID", createdAt);
    }

    private long insertReturningId(String customerId, String email, String status, LocalDateTime createdAt) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO orders (status, total_price, created_at, channel_id, customer_id, customer_email, "
                        + "orderer_name, orderer_phone, shipping_address, recipient_name, recipient_phone) "
                        + "VALUES (?, 1000, ?, 1, ?, ?, '주문자', '01000000000', '주소', '수령인', '01000000000') "
                        + "RETURNING id",
                Long.class, status, createdAt, customerId, email);
    }

    private void insertItem(long orderId, String productName) {
        jdbcTemplate.update(
                "INSERT INTO order_items (order_id, product_id, variant_id, product_name, price, quantity, "
                        + "seller_id, seller_name) VALUES (?, 10, 20, ?, 1000, 1, 1, '포스셀렉트')",
                orderId, productName);
    }
}
