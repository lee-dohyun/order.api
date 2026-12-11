package com.dh.order.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.dh.order.config.AdminJwtVerifier;
import com.dh.order.config.AdminPrincipal;
import com.dh.order.config.AuthApiClient;
import com.dh.order.config.ProductApiClient;
import com.dh.order.config.ProductApiClient.ResolvedOffer;
import com.dh.order.controller.OrderController;
import com.dh.order.dto.OrderDtos.CreateShipmentRequest;
import com.dh.order.dto.OrderDtos.OrderCreateRequest;
import com.dh.order.dto.OrderDtos.OrderItemRequest;
import com.dh.order.dto.OrderDtos.OrderResponse;
import com.dh.order.dto.OrderDtos.RefundRequest;
import com.dh.order.dto.OrderDtos.RefundResponse;
import com.dh.order.dto.OrderDtos.Requester;
import com.dh.order.service.InventoryCompensator;
import com.dh.order.service.OrderNotificationService;
import com.dh.order.service.OrderService;

/**
 * 관리자 행위 감사 기록(gateway#330) 실 DB 통합 검증.
 *
 * <p>관리자 환불·배송·개인정보(주문 목록/상세) 조회 시 {@code admin_audit_logs} 테이블에
 * 행위자 sub·역할·행위·대상·요약이 정확히 저장되고, 개인정보 원문(이름·연락처·주소·검색어)이
 * summary 에 들어가지 않는지 실제 Postgres 로 검증한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AdminAuditLogIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    @MockitoBean
    private AdminJwtVerifier adminJwtVerifier;
    @MockitoBean
    private ProductApiClient productApiClient;
    @MockitoBean
    private AuthApiClient authApiClient;
    @MockitoBean
    private InventoryCompensator inventoryCompensator;
    @MockitoBean
    private OrderNotificationService notificationService;

    @Autowired
    private OrderController orderController;
    @Autowired
    private OrderService orderService;
    @Autowired
    private AdminAuditLogRepository auditRepository;
    @Autowired
    private JdbcTemplate jdbc;

    private static final String ADMIN_SUB = "staff-sub-0001";
    private static final String ADMIN_BEARER = "Bearer staff-token";
    private static final Long SKU = 101L;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM admin_audit_logs");
        jdbc.update("DELETE FROM inventory_compensations");
        jdbc.update("DELETE FROM refunds");
        jdbc.update("DELETE FROM payments");
        jdbc.update("DELETE FROM shipments");
        jdbc.update("DELETE FROM order_items");
        jdbc.update("DELETE FROM orders");

        given(adminJwtVerifier.verify("staff-token"))
                .willReturn(new AdminPrincipal(ADMIN_SUB, "ops@posselect.com", Set.of("ORDER_MANAGER")));
        given(productApiClient.resolveOffers(anyList())).willReturn(Map.of());
        given(productApiClient.quoteShipping(anyList()))
                .willReturn(new ProductApiClient.ShippingQuote(BigDecimal.ZERO, BigDecimal.ZERO));
        given(productApiClient.resolveFeaturedOffersByVariant(anyList()))
                .willReturn(Map.of(SKU, new ResolvedOffer(
                        501L, SKU, 7L, "테스트 상품", 1L, "자사",
                        BigDecimal.valueOf(25000), BigDecimal.ZERO, true, null, true, null, null)));
        given(authApiClient.findMemberGrade(any())).willReturn(Optional.empty());
    }

    private OrderResponse createPaidOrder() {
        Requester customer = Requester.of("cust-sub-1", "buyer@example.com", null, false);
        OrderCreateRequest req = new OrderCreateRequest(
                "홍길동",
                "010-9999-8888",
                "서울시 강남구 테헤란로 123",
                "홍길동",
                "010-9999-8888",
                "06234",
                "서울시 강남구 테헤란로 123",
                "101호",
                List.of(new OrderItemRequest(null, SKU, 1)));
        OrderResponse created = orderService.createOrder(1L, req, customer, null);
        return orderService.payOrder(created.id(), customer);
    }

    @Test
    @DisplayName("관리자 환불 실행 시 admin_audit_logs 에 1행이 남고 개인정보 원문은 저장되지 않는다")
    void adminRefundWritesAuditRow() {
        OrderResponse paid = createPaidOrder();

        ResponseEntity<RefundResponse> resp = orderController.refund(
                paid.id(), new RefundRequest("단순 변심"), ADMIN_BEARER);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        List<AdminAuditLog> rows = auditRepository.findByTargetTypeAndTargetIdOrderByCreatedAtDesc(
                "ORDER", String.valueOf(paid.id()));
        assertThat(rows).hasSize(1);
        AdminAuditLog row = rows.get(0);
        assertThat(row.getActorSub()).isEqualTo(ADMIN_SUB);
        assertThat(row.getActorRoles()).isEqualTo("ORDER_MANAGER");
        assertThat(row.getAction()).isEqualTo("ORDER_REFUND");
        assertThat(row.getSummary()).contains("status=REFUNDED").contains("amount=25000");
        assertThat(row.getSummary()).doesNotContain("홍길동", "010-9999-8888", "테헤란로");
    }

    @Test
    @DisplayName("관리자 주문 목록·상세 개인정보 조회도 감사 테이블에 남고 검색어·수령인 PII는 제외된다")
    void adminOrderReadWritesPiiFreeAuditRows() {
        OrderResponse paid = createPaidOrder();

        orderController.getAll(ADMIN_BEARER, null, null, null, "홍길동", 0, 20);
        orderController.get(paid.id(), null, ADMIN_BEARER);

        List<AdminAuditLog> all = auditRepository.findAll();
        assertThat(all).extracting(AdminAuditLog::getAction)
                .containsExactlyInAnyOrder("ORDER_LIST_VIEW", "ORDER_DETAIL_VIEW");

        AdminAuditLog listRow = all.stream()
                .filter(a -> "ORDER_LIST_VIEW".equals(a.getAction())).findFirst().orElseThrow();
        assertThat(listRow.getActorSub()).isEqualTo(ADMIN_SUB);
        assertThat(listRow.getSummary()).contains("hasKeyword=true").doesNotContain("홍길동");

        AdminAuditLog detailRow = all.stream()
                .filter(a -> "ORDER_DETAIL_VIEW".equals(a.getAction())).findFirst().orElseThrow();
        assertThat(detailRow.getTargetId()).isEqualTo(String.valueOf(paid.id()));
        assertThat(detailRow.getSummary()).contains("status=PAID")
                .doesNotContain("홍길동", "010-9999-8888", "테헤란로");
    }

    @Test
    @DisplayName("관리자 운송장 등록 및 배송 완료 처리도 감사 테이블에 기록된다")
    void adminShipmentMutationsWriteAuditRows() {
        OrderResponse paid = createPaidOrder();

        orderController.createShipment(paid.id(), new CreateShipmentRequest("CJ대한통운", "1234567890"), ADMIN_BEARER);
        orderController.deliverShipment(paid.id(), ADMIN_BEARER);

        List<AdminAuditLog> rows = auditRepository.findByTargetTypeAndTargetIdOrderByCreatedAtDesc(
                "ORDER", String.valueOf(paid.id()));
        assertThat(rows).extracting(AdminAuditLog::getAction)
                .containsExactlyInAnyOrder("SHIPMENT_CREATE", "SHIPMENT_DELIVER");
    }
}
