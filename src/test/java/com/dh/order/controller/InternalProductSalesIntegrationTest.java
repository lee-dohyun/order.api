package com.dh.order.controller;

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
 * 상품별 판매 수량 상위 내부 API 통합 테스트 (gateway#414). 베스트 순위의 근거라 집계 규칙을 쿼리째 고정한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class InternalProductSalesIntegrationTest {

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

    private void sale(String status, int daysAgo, long productId, int quantity, int claimedQuantity) {
        Long orderId = jdbcTemplate.queryForObject(
                "INSERT INTO orders (status, total_price, created_at, channel_id, customer_id, "
                        + "orderer_name, orderer_phone, shipping_address, recipient_name, recipient_phone) "
                        + "VALUES (?, 10000, ?, 1, 'user-1', '주문자', '01000000000', '주소', '수령인', '01000000000') "
                        + "RETURNING id",
                Long.class, status, LocalDateTime.now().minusDays(daysAgo));
        jdbcTemplate.update(
                "INSERT INTO order_items (order_id, product_id, variant_id, product_name, price, quantity, "
                        + "claimed_quantity, seller_id, seller_name) "
                        + "VALUES (?, ?, 1, '테스트 상품', 10000, ?, ?, 1, 'PosSelect')",
                orderId, productId, quantity, claimedQuantity);
    }

    @Test
    @DisplayName("결제 이후 상태의 주문만 상품별로 합쳐 많이 팔린 순으로 돌려준다")
    void ranksPaidOrdersByQuantity() throws Exception {
        sale("PAID", 1, 10, 1, 0);
        sale("PREPARING", 1, 10, 1, 0);
        sale("SHIPPED", 1, 20, 2, 0);
        sale("DELIVERED", 1, 20, 3, 0);
        sale("CREATED", 1, 30, 99, 0);
        sale("CANCELLED", 1, 30, 99, 0);
        sale("REFUNDED", 1, 30, 99, 0);

        mockMvc.perform(get("/internal/product-sales/top"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].productId").value(20))
                .andExpect(jsonPath("$[0].soldQuantity").value(5))
                .andExpect(jsonPath("$[1].productId").value(10))
                .andExpect(jsonPath("$[1].soldQuantity").value(2));
    }

    @Test
    @DisplayName("취소·반품으로 잡힌 수량은 빼고, 남은 수량이 없는 상품은 나오지 않는다")
    void subtractsClaimedQuantity() throws Exception {
        sale("DELIVERED", 1, 10, 5, 4);
        sale("DELIVERED", 1, 20, 2, 0);
        sale("DELIVERED", 1, 30, 3, 3);

        mockMvc.perform(get("/internal/product-sales/top"))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].productId").value(20))
                .andExpect(jsonPath("$[1].productId").value(10))
                .andExpect(jsonPath("$[1].soldQuantity").value(1));
    }

    @Test
    @DisplayName("기간 밖 주문은 세지 않고, 기간은 호출하는 쪽이 정한다")
    void respectsWindow() throws Exception {
        sale("PAID", 40, 10, 9, 0);
        sale("PAID", 2, 20, 1, 0);

        mockMvc.perform(get("/internal/product-sales/top"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].productId").value(20));
        mockMvc.perform(get("/internal/product-sales/top").param("days", "60"))
                .andExpect(jsonPath("$[0].productId").value(10));
    }

    @Test
    @DisplayName("동률은 나중에 등록된 상품이 먼저이고, limit 은 범위를 벗어나도 오류가 아니다")
    void tieBreakAndLimit() throws Exception {
        sale("PAID", 1, 10, 1, 0);
        sale("PAID", 1, 20, 1, 0);

        mockMvc.perform(get("/internal/product-sales/top").param("limit", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].productId").value(20));
        mockMvc.perform(get("/internal/product-sales/top").param("limit", "100000").param("days", "100000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }
}
