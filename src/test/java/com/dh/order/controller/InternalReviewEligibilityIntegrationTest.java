package com.dh.order.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.LocalDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 상품 리뷰 작성 자격 내부 API 통합 테스트 (gateway#333).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class InternalReviewEligibilityIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM shipments");
        jdbcTemplate.update("DELETE FROM order_items");
        jdbcTemplate.update("DELETE FROM orders");
    }

    private long insertOrder(String customerId, String status, LocalDateTime createdAt) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO orders (status, total_price, created_at, channel_id, customer_id, "
                        + "orderer_name, orderer_phone, shipping_address, recipient_name, recipient_phone) "
                        + "VALUES (?, 10000, ?, 1, ?, '주문자', '01000000000', '주소', '수령인', '01000000000') "
                        + "RETURNING id",
                Long.class,
                status, createdAt, customerId);
    }

    private long insertItem(long orderId, long productId, long variantId, int quantity, int claimedQuantity) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO order_items (order_id, product_id, variant_id, product_name, price, quantity, "
                        + "claimed_quantity, seller_id, seller_name) "
                        + "VALUES (?, ?, ?, '테스트 상품', 10000, ?, ?, 1, 'PosSelect') "
                        + "RETURNING id",
                Long.class,
                orderId, productId, variantId, quantity, claimedQuantity);
    }

    private void insertDeliveredShipment(long orderId, LocalDateTime deliveredAt) {
        jdbcTemplate.update(
                "INSERT INTO shipments (order_id, carrier, tracking_number, status, created_at, shipped_at, delivered_at) "
                        + "VALUES (?, 'CJ', 'TRK-1', 'DELIVERED', ?, ?, ?)",
                orderId, deliveredAt.minusDays(1), deliveredAt.minusHours(12), deliveredAt);
    }

    @Test
    @DisplayName("배송 완료(DELIVERED) 본인 주문 항목만 작성 가능 목록에 포함된다")
    void listEligibleItemsFiltersStatusOwnerProductAndClaims() throws Exception {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        long deliveredOrder = insertOrder("user-sub-1", "DELIVERED", now.minusDays(2));
        long eligibleItem = insertItem(deliveredOrder, 100L, 1001L, 2, 0);
        insertItem(deliveredOrder, 100L, 1002L, 1, 1); // 전량 반품/클레임 -> 제외
        insertItem(deliveredOrder, 200L, 2001L, 1, 0); // 다른 상품 -> 제외
        insertDeliveredShipment(deliveredOrder, now.minusDays(1));

        long shippedOrder = insertOrder("user-sub-1", "SHIPPED", now.minusDays(1));
        insertItem(shippedOrder, 100L, 1001L, 1, 0);

        long otherUserOrder = insertOrder("user-sub-2", "DELIVERED", now.minusDays(1));
        insertItem(otherUserOrder, 100L, 1001L, 1, 0);

        long guestOrder = insertOrder(null, "DELIVERED", now.minusDays(1));
        insertItem(guestOrder, 100L, 1001L, 1, 0);

        mockMvc.perform(get("/internal/orders/review-eligibility")
                        .param("userId", "user-sub-1")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].orderId").value(deliveredOrder))
                .andExpect(jsonPath("$[0].orderItemId").value(eligibleItem))
                .andExpect(jsonPath("$[0].productId").value(100))
                .andExpect(jsonPath("$[0].variantId").value(1001))
                .andExpect(jsonPath("$[0].deliveredAt").isNotEmpty())
                .andExpect(jsonPath("$[0].createdAt").isNotEmpty());
    }

    @Test
    @DisplayName("단건 검증: 본인 + 상품 일치 + DELIVERED + 미클레임일 때만 eligible=true")
    void checkEligibilitySingleItem() throws Exception {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        long deliveredOrder = insertOrder("user-sub-1", "DELIVERED", now.minusDays(2));
        long okItem = insertItem(deliveredOrder, 100L, 1001L, 1, 0);
        long claimedItem = insertItem(deliveredOrder, 100L, 1002L, 1, 1);

        long paidOrder = insertOrder("user-sub-1", "PAID", now.minusDays(1));
        long paidItem = insertItem(paidOrder, 100L, 1001L, 1, 0);

        // 정상 통과
        mockMvc.perform(get("/internal/orders/items/{id}/review-eligibility", okItem)
                        .param("userId", "user-sub-1")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.orderId").value(deliveredOrder))
                .andExpect(jsonPath("$.orderItemId").value(okItem))
                .andExpect(jsonPath("$.productId").value(100))
                .andExpect(jsonPath("$.reason").doesNotExist());

        // 타인 주문
        mockMvc.perform(get("/internal/orders/items/{id}/review-eligibility", okItem)
                        .param("userId", "user-sub-2")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("NOT_OWNER"));

        // 상품 불일치
        mockMvc.perform(get("/internal/orders/items/{id}/review-eligibility", okItem)
                        .param("userId", "user-sub-1")
                        .param("productId", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("PRODUCT_MISMATCH"));

        // 배송 미완료
        mockMvc.perform(get("/internal/orders/items/{id}/review-eligibility", paidItem)
                        .param("userId", "user-sub-1")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("NOT_DELIVERED"));

        // 전량 반품/클레임
        mockMvc.perform(get("/internal/orders/items/{id}/review-eligibility", claimedItem)
                        .param("userId", "user-sub-1")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("FULLY_CLAIMED"));

        // 존재하지 않는 항목
        mockMvc.perform(get("/internal/orders/items/{id}/review-eligibility", 999999L)
                        .param("userId", "user-sub-1")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("ORDER_ITEM_NOT_FOUND"));
    }

    @Test
    @DisplayName("빈 userId 는 목록 빈 배열, 단건은 MISSING_USER 로 거부한다")
    void blankUserIdIsRejectedSafely() throws Exception {
        var listResult = mockMvc.perform(get("/internal/orders/review-eligibility")
                        .param("userId", " ")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(listResult.getResponse().getContentAsString()).isEqualTo("[]");

        mockMvc.perform(get("/internal/orders/items/1/review-eligibility")
                        .param("userId", " ")
                        .param("productId", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reason").value("MISSING_USER"));
    }
}
