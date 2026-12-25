package com.dh.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.dh.order.config.AuthApiClient;
import com.dh.order.config.ProductApiClient;
import com.dh.order.domain.Channel;
import com.dh.order.domain.Order;
import com.dh.order.domain.OrderItem;
import com.dh.order.domain.OrderStatus;
import com.dh.order.dto.OrderDtos.Requester;
import com.dh.order.repository.ChannelRepository;
import com.dh.order.repository.OrderRepository;

/**
 * 미결제 주문 유효기간 만료 및 결제·만료 동시성 통합 테스트(order.api#91).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class OrderExpirationIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private OrderService orderService;
    @Autowired
    private OrderExpirationService expirationService;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ChannelRepository channelRepository;
    @Autowired
    private InventoryCompensationStore inventoryCompensationStore;
    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private ProductApiClient productApiClient;
    @MockitoBean
    private AuthApiClient authApiClient;
    @MockitoBean
    private OrderNotificationService notificationService;

    private Channel channel;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM notification_failures");
        jdbc.update("DELETE FROM inventory_compensations");
        jdbc.update("DELETE FROM refunds");
        jdbc.update("DELETE FROM payments");
        jdbc.update("DELETE FROM order_claim_items");
        jdbc.update("DELETE FROM order_claims");
        jdbc.update("DELETE FROM shipments");
        jdbc.update("DELETE FROM order_items");
        jdbc.update("DELETE FROM orders");
        channel = channelRepository.findById(1L).orElseThrow();
        reset(productApiClient, notificationService);
    }

    private Order saveGuestOrder(OrderStatus status, LocalDateTime expiresAt) {
        Order order = new Order();
        order.setChannel(channel);
        order.setGuestToken(UUID.randomUUID().toString());
        order.setGuestEmail("guest@example.com");
        order.setOrdererName("홍길동");
        order.setOrdererPhone("010-1234-5678");
        order.setShippingAddress("서울시 강남구 테헤란로 1");
        order.setStatus(status);
        order.setTotalPrice(BigDecimal.valueOf(10000));
        order.setExpiresAt(expiresAt);
        OrderItem item = new OrderItem();
        item.setProductId(100L);
        item.setVariantId(200L);
        item.setProductName("테스트 상품");
        item.setPrice(BigDecimal.valueOf(10000));
        item.setQuantity(1);
        item.setSellerId(1L);
        item.setSellerName("포스셀렉트");
        order.addItem(item);
        return orderRepository.saveAndFlush(order);
    }

    @ParameterizedTest
    @CsvSource({
        "ko, 결제 유효기간이 지나 주문이 만료되었습니다. 다시 주문해 주세요. (주문번호: {0})",
        "en, Payment window expired for order {0}. Please place a new order.",
        "ja, お支払い期限が過ぎたため注文が失効しました。再度ご注文ください。（注文番号: {0}）",
        "zh, 订单 {0} 已超过支付有效期，请重新下单。"
    })
    @DisplayName("유효기간이 지난 CREATED 주문 결제는 409와 로케일별 안내 문구로 거절되고 재고 차감이 호출되지 않는다")
    void payOrder_ShouldRejectWithLocalizedMessageAndZeroDeductions_WhenExpired(String language, String template)
            throws Exception {
        Order expired = saveGuestOrder(OrderStatus.CREATED, LocalDateTime.now().minusMinutes(1));
        String expectedMessage = template.replace("{0}", String.valueOf(expired.getId()));

        mockMvc.perform(post("/api/orders/{id}/pay", expired.getId())
                        .header("X-Order-Guest-Token", expired.getGuestToken())
                        .header("Accept-Language", language))
                .andExpect(status().isConflict())
                .andExpect(content().string(expectedMessage));

        verifyNoInteractions(productApiClient);
        Order reloaded = orderRepository.findById(expired.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CREATED);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_compensations WHERE order_id = ?", Long.class, expired.getId()))
                .isZero();
    }

    @Test
    @DisplayName("expireBatch 는 만료된 CREATED 주문만 CANCELLED/PAYMENT_EXPIRED 로 닫고 재실행은 멱등이다")
    void expireBatch_ShouldExpireOnlyEligibleOrdersAndBeIdempotent() {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        Order expiredExplicit = saveGuestOrder(OrderStatus.CREATED, now.minusSeconds(1));
        Order expiredLegacyNull = saveGuestOrder(OrderStatus.CREATED, null);
        jdbc.update("UPDATE orders SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(now.minusMinutes(31)), expiredLegacyNull.getId());

        Order notExpired = saveGuestOrder(OrderStatus.CREATED, now.plusMinutes(10));
        Order alreadyPaid = saveGuestOrder(OrderStatus.PAID, now.minusMinutes(5));
        java.util.List<Boolean> txActiveDuringNotify = new java.util.ArrayList<>();
        doAnswer(inv -> {
            txActiveDuringNotify.add(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(notificationService).notifyOrderExpired(org.mockito.ArgumentMatchers.anyLong());

        int firstRun = expirationService.expireBatch(now, Duration.ofMinutes(30), 100);
        int secondRun = expirationService.expireBatch(now, Duration.ofMinutes(30), 100);

        assertThat(firstRun).isEqualTo(2);
        assertThat(secondRun).isZero();
        verify(notificationService).notifyOrderExpired(expiredExplicit.getId());
        verify(notificationService).notifyOrderExpired(expiredLegacyNull.getId());
        assertThat(txActiveDuringNotify).containsExactly(false, false);

        Order reloadedExplicit = orderRepository.findById(expiredExplicit.getId()).orElseThrow();
        assertThat(reloadedExplicit.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloadedExplicit.getCancelReason()).isEqualTo(Order.CANCEL_REASON_PAYMENT_EXPIRED);

        Order reloadedLegacy = orderRepository.findById(expiredLegacyNull.getId()).orElseThrow();
        assertThat(reloadedLegacy.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(reloadedLegacy.getCancelReason()).isEqualTo(Order.CANCEL_REASON_PAYMENT_EXPIRED);

        Order reloadedNotExpired = orderRepository.findById(notExpired.getId()).orElseThrow();
        assertThat(reloadedNotExpired.getStatus()).isEqualTo(OrderStatus.CREATED);
        assertThat(reloadedNotExpired.getCancelReason()).isNull();

        Order reloadedPaid = orderRepository.findById(alreadyPaid.getId()).orElseThrow();
        assertThat(reloadedPaid.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(reloadedPaid.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("inventory_compensations 에 WATCHING/RESTORING 행이 있는 주문은 만료되지 않는다")
    void expireBatch_ShouldSkipOrdersWithActiveInventoryCompensation() {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        Order watchingOrder = saveGuestOrder(OrderStatus.CREATED, now.minusMinutes(5));
        Order restoringOrder = saveGuestOrder(OrderStatus.CREATED, now.minusMinutes(5));

        assertThat(inventoryCompensationStore.beginPayment(watchingOrder.getId())).isTrue();
        assertThat(inventoryCompensationStore.beginPayment(restoringOrder.getId())).isTrue();
        assertThat(inventoryCompensationStore.claimPaymentForRestore(restoringOrder.getId())).hasSize(1);

        int expiredCount = expirationService.expireBatch(now, Duration.ofMinutes(30), 100);

        assertThat(expiredCount).isZero();
        assertThat(orderRepository.findById(watchingOrder.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.CREATED);
        assertThat(orderRepository.findById(restoringOrder.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.CREATED);
    }

    @Test
    @DisplayName("이미 PAYMENT_EXPIRED 로 닫힌 주문 결제는 order.expired 로 거절되고 재고 차감이 호출되지 않는다")
    void payOrder_ShouldRejectWithExpired_WhenAlreadyCancelledByExpiration() {
        Order order = saveGuestOrder(OrderStatus.CREATED, LocalDateTime.now().minusMinutes(5));
        assertThat(expirationService.expireBatch(LocalDateTime.now(), Duration.ofMinutes(30), 100)).isEqualTo(1);

        assertThatThrownBy(() -> orderService.payOrder(order.getId(), Requester.of(null, null, order.getGuestToken(), false)))
                .isInstanceOf(OrderStateException.class)
                .hasMessageContaining("order.expired");

        verifyNoInteractions(productApiClient);
    }

    @Test
    @DisplayName("동시 실행된 payOrder 와 expireBatch 는 PAID 또는 CANCELLED 중 정확히 하나의 결과로 수렴한다")
    void payOrder_And_ExpireBatch_ShouldProduceSingleOutcome_WhenRacing() throws Exception {
        LocalDateTime boundary = LocalDateTime.now().plusSeconds(30);
        Order order = saveGuestOrder(OrderStatus.CREATED, boundary);
        Long orderId = order.getId();
        Requester requester = Requester.of(null, null, order.getGuestToken(), false);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);

        Future<Boolean> payFuture = executor.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            try {
                orderService.payOrder(orderId, requester);
                return true;
            } catch (OrderStateException e) {
                assertThat(e.getMessageKey()).isEqualTo("order.expired");
                return false;
            }
        });

        Future<Integer> expireFuture = executor.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return expirationService.expireBatch(boundary.plusSeconds(1), Duration.ofMinutes(30), 100);
        });

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        boolean paidWon = payFuture.get(15, TimeUnit.SECONDS);
        int expireCount = expireFuture.get(15, TimeUnit.SECONDS);
        executor.shutdown();

        Order reloaded = orderRepository.findById(orderId).orElseThrow();
        long paymentRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Long.class, orderId);

        if (paidWon) {
            assertThat(expireCount).isZero();
            assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(reloaded.getCancelReason()).isNull();
            assertThat(paymentRows).isEqualTo(1);
        } else {
            assertThat(expireCount).isEqualTo(1);
            assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(reloaded.getCancelReason()).isEqualTo(Order.CANCEL_REASON_PAYMENT_EXPIRED);
            assertThat(paymentRows).isZero();
            verifyNoInteractions(productApiClient);
        }

        // 두 결과는 배타적이어야 한다.
        assertThat(List.of(paidWon, expireCount == 1)).containsExactlyInAnyOrder(true, false);
    }
}
