package com.dh.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import com.dh.order.config.AuthApiClient;
import com.dh.order.config.ProductApiClient;
import com.dh.order.domain.Order;
import com.dh.order.domain.OrderItem;
import com.dh.order.domain.OrderStatus;
import com.dh.order.domain.Shipment;
import com.dh.order.domain.ShipmentStatus;
import com.dh.order.dto.OrderDtos.CreateShipmentRequest;
import com.dh.order.dto.OrderDtos.OrderResponse;
import com.dh.order.dto.OrderDtos.RefundRequest;
import com.dh.order.dto.OrderDtos.RefundResponse;
import com.dh.order.dto.OrderDtos.Requester;
import com.dh.order.dto.OrderDtos.ShipmentResponse;
import com.dh.order.payment.Payment;
import com.dh.order.payment.PaymentRepository;
import com.dh.order.payment.RefundRepository;
import com.dh.order.repository.OrderRepository;
import com.dh.order.repository.ShipmentRepository;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    private OrderRepository orderRepository;
    @Mock
    private com.dh.order.repository.OrderItemRepository orderItemRepository;
    @Mock
    private ShipmentRepository shipmentRepository;
    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private RefundRepository refundRepository;
    @Mock
    private OrderNotificationService notificationService;
    @Mock
    private ProductApiClient productApiClient;
    @Mock
    private com.dh.order.repository.ChannelRepository channelRepository;
    @Mock
    private OrderPaymentFinalizer orderPaymentFinalizer;
    @Mock
    private InventoryCompensationStore inventoryCompensationStore;
    @Mock
    private InventoryCompensator inventoryCompensator;

    @Mock
    private AuthApiClient authApiClient;

    @Mock
    private com.dh.order.claim.OrderClaimRepository claimRepository;

    @Mock
    private OrderExpirationService orderExpirationService;

    private OrderService orderService;

    private Order order;
    private Requester adminRequester;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(
                orderRepository,
                orderItemRepository,
                shipmentRepository,
                paymentRepository,
                refundRepository,
                notificationService,
                productApiClient,
                channelRepository,
                orderPaymentFinalizer,
                inventoryCompensationStore,
                inventoryCompensator,
                authApiClient,
                claimRepository,
                orderExpirationService,
                30L);
        order = new Order();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", 1L);
        order.setTotalPrice(BigDecimal.valueOf(1000));
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setVariantId(20L);
        item.setProductName("테스트 상품");
        item.setPrice(BigDecimal.valueOf(1000));
        item.setQuantity(1);
        order.addItem(item);
        adminRequester = new Requester(null, null, null, true);
    }

    @Test
    void payOrder_ShouldRecordAttemptBeforeDeductingInventory() {
        // 차감 뒤에 기록하면 그 사이에 죽었을 때 흔적이 없다(#34) - 순서가 계약이다.
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        given(orderPaymentFinalizer.markPaid(1L)).willReturn(order);

        orderService.payOrder(1L, adminRequester);

        InOrder inOrder = Mockito.inOrder(orderPaymentFinalizer, productApiClient);
        inOrder.verify(orderPaymentFinalizer).beginPaymentIfOpen(eq(1L), any(LocalDateTime.class), eq(Duration.ofMinutes(30)));
        inOrder.verify(productApiClient).deductInventory(eq(1L), any());
    }

    @Test
    void payOrder_ShouldRejectWithoutDeducting_WhenRestoreIsInProgress() {
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        doThrow(new UpstreamUnavailableException("order.inventoryUnavailable"))
                .when(orderPaymentFinalizer).beginPaymentIfOpen(eq(1L), any(LocalDateTime.class), any(Duration.class));

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester))
                .isInstanceOf(UpstreamUnavailableException.class)
                .hasMessageContaining("order.inventoryUnavailable");

        verifyNoInteractions(productApiClient);
        verify(orderPaymentFinalizer, never()).markPaid(any());
    }

    @Test
    void payOrder_ShouldRejectWithoutDeducting_WhenExpired() {
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        doThrow(new OrderStateException("order.expired", "1"))
                .when(orderPaymentFinalizer).beginPaymentIfOpen(eq(1L), any(LocalDateTime.class), any(Duration.class));

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester))
                .isInstanceOf(OrderStateException.class)
                .hasMessageContaining("order.expired");

        verifyNoInteractions(productApiClient);
        verify(orderPaymentFinalizer, never()).markPaid(any());
    }

    @Test
    void payOrder_ShouldTransitionToPaid_WhenStatusIsCreated() {
        // loadAccessibleWithItems가 findByIdWithItems를 쓴다 - JOIN FETCH로 items를 미리
        // 초기화해서 반환하는 전용 조회이고, 일반 findById와는 다른 메서드다.
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        // OrderPaymentFinalizer.markPaid는 별도 트랜잭션 빈 - 실제 구현처럼 order를 PAID로
        // 전이시키고 반환하도록 스텁한다.
        given(orderPaymentFinalizer.markPaid(1L)).willAnswer(invocation -> {
            order.setStatus(OrderStatus.PAID);
            order.setPaidAt(java.time.LocalDateTime.now());
            return order;
        });

        OrderResponse response = orderService.payOrder(1L, adminRequester);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(order.getPaidAt()).isNotNull();
        assertThat(response.status()).isEqualTo("PAID");

        // 재고 차감 -> 로컬 커밋 -> 알림 발송 순서가 지켜져야 한다(알림은 트랜잭션 밖,
        // 커밋 이후여야 함 - 롤백 불가능한 부수효과를 커넥션을 잡은 채로 하지 않기 위함).
        InOrder inOrder = Mockito.inOrder(productApiClient, orderPaymentFinalizer, notificationService);
        inOrder.verify(productApiClient).deductInventory(eq(1L), any());
        inOrder.verify(orderPaymentFinalizer).markPaid(1L);
        inOrder.verify(notificationService).notifyPaid(order);

        // 성공 경로에서는 보상 복원이 절대 호출되지 않는다.
        verify(inventoryCompensator, never()).compensatePaymentNow(any());
    }

    @Test
    void payOrder_ShouldThrowException_WhenAlreadyPaid() {
        order.setStatus(OrderStatus.PAID);
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        doThrow(new OrderStateException("order.alreadyPaid", "1"))
                .when(orderPaymentFinalizer).beginPaymentIfOpen(eq(1L), any(LocalDateTime.class), any(Duration.class));

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester))
                .isInstanceOf(OrderStateException.class)
                .hasMessageContaining("order.alreadyPaid");

        // 초기 상태 가드에서 걸렸으므로 재고 차감 자체를 시도하지 않는다.
        verifyNoInteractions(productApiClient);
        verify(orderPaymentFinalizer, never()).markPaid(any());
    }

    @Test
    void payOrder_ShouldNotCallDeductInventory_WhenAlreadyPaid() {
        // 위 테스트와 의도는 같지만 "차감을 시도하지 않는다"는 사실 자체를 명시적으로 검증한다
        // - 재고를 건드리지 않아야 아무 보상도 필요 없다.
        order.setStatus(OrderStatus.PAID);
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        doThrow(new OrderStateException("order.alreadyPaid", "1"))
                .when(orderPaymentFinalizer).beginPaymentIfOpen(eq(1L), any(LocalDateTime.class), any(Duration.class));

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester));

        verify(productApiClient, never()).deductInventory(any(), any());
    }

    @Test
    void payOrder_ShouldRestoreInventory_WhenLocalCommitFailsAndOrderIsNotConcurrentlyPaid() {
        // 재고 차감은 성공했는데 로컬 커밋(PAID 전이 + Payment 저장)이 진짜 이유로 실패한
        // 경우 - 방금 나간 차감을 보상 복원해야 한다("payOrder에는 보상 로직이 없다"던
        // 결함을 고치는 게 이 테스트의 핵심).
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        given(orderPaymentFinalizer.markPaid(1L))
                .willThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));
        // 재확인 시점에도 여전히 CREATED다 - 동시 결제 경합에서 진 게 아니라 진짜 실패라는 뜻.
        given(orderRepository.findById(1L)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester))
                .isInstanceOf(OrderStateException.class)
                .hasMessageContaining("order.paymentConfirmationFailed");

        verify(productApiClient).deductInventory(eq(1L), any());
        verify(inventoryCompensator).compensatePaymentNow(1L);
        verifyNoInteractions(notificationService);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CREATED);
    }

    @Test
    void payOrder_ShouldNotRestoreInventory_WhenLostConcurrentPaymentRace() {
        // 두 요청이 동시에 CREATED를 읽고 둘 다 재고 차감까지 통과했다고 가정한다. 이긴 쪽이
        // 먼저 markPaid를 커밋해 주문이 PAID가 되고, 진 쪽은 payments.order_id UNIQUE
        // 제약(또는 markPaid 안의 재확인 가드)에 걸려 예외를 받는다 - 이 요청(진 쪽)은
        // 자신이 차감한 재고를 복원하면 안 된다. 그 차감은 이긴 쪽의 정당한 결제분이다.
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        given(orderPaymentFinalizer.markPaid(1L))
                .willThrow(new IllegalStateException("order already committed by a concurrent request: 1"));
        Order alreadyPaidByWinner = new Order();
        org.springframework.test.util.ReflectionTestUtils.setField(alreadyPaidByWinner, "id", 1L);
        alreadyPaidByWinner.setStatus(OrderStatus.PAID);
        given(orderRepository.findById(1L)).willReturn(Optional.of(alreadyPaidByWinner));

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester))
                .isInstanceOf(OrderStateException.class)
                .hasMessageContaining("order.alreadyPaid");

        verify(productApiClient).deductInventory(eq(1L), any());
        verify(inventoryCompensator, never()).compensatePaymentNow(any());
        verifyNoInteractions(notificationService);
    }

    @Test
    void payOrder_ShouldNotAttemptLocalCommitOrRestore_WhenDeductInventoryFails() {
        // 재고 차감 자체가 실패하면(품절/product.api 오류) 아무것도 확정되지 않았으므로
        // 로컬 커밋도, 보상 복원도 시도하지 않는다.
        given(orderRepository.findByIdWithItems(1L)).willReturn(Optional.of(order));
        org.mockito.BDDMockito.willThrow(new OrderStateException("order.outOfStock"))
                .given(productApiClient).deductInventory(eq(1L), any());

        assertThatThrownBy(() -> orderService.payOrder(1L, adminRequester))
                .isInstanceOf(OrderStateException.class)
                .hasMessageContaining("order.outOfStock");

        verify(orderPaymentFinalizer, never()).markPaid(any());
        verify(inventoryCompensator, never()).compensatePaymentNow(any());
        verifyNoInteractions(notificationService);
    }

    @Test
    void createShipment_ShouldTransitionToShipped_WhenStatusIsPaid() {
        order.setStatus(OrderStatus.PAID);
        given(orderRepository.findByIdForUpdate(1L)).willReturn(Optional.of(order));
        given(shipmentRepository.findByOrderId(1L)).willReturn(Optional.empty());

        ShipmentResponse response = orderService.createShipment(1L, new CreateShipmentRequest("FedEx", "123"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(response.status()).isEqualTo("SHIPPED");
        verify(shipmentRepository).save(any(Shipment.class));
    }

    @Test
    void createShipment_ShouldThrowException_WhenNotPaid() {
        order.setStatus(OrderStatus.CREATED);
        given(orderRepository.findByIdForUpdate(1L)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.createShipment(1L, new CreateShipmentRequest("FedEx", "123")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("결제 완료 상태의 주문만 배송을 등록할 수 있습니다");
    }

    @Test
    void markDelivered_ShouldTransitionToDelivered_WhenStatusIsShipped() {
        order.setStatus(OrderStatus.SHIPPED);
        Shipment shipment = new Shipment(order, "FedEx", "123");
        org.springframework.test.util.ReflectionTestUtils.setField(shipment, "status", ShipmentStatus.SHIPPED);
        given(orderRepository.findByIdForUpdate(1L)).willReturn(Optional.of(order));
        given(shipmentRepository.findByOrderId(1L)).willReturn(Optional.of(shipment));

        ShipmentResponse response = orderService.markDelivered(1L);

        assertThat(shipment.getStatus()).isEqualTo(ShipmentStatus.DELIVERED);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(response.status()).isEqualTo("DELIVERED");
    }

    @Test
    void refundOrder_ShouldTransitionToRefunded_WhenStatusIsPaid() {
        order.setStatus(OrderStatus.PAID);
        Payment payment = new Payment(order, BigDecimal.valueOf(1000), "MOCK");
        given(orderRepository.findByIdForUpdate(1L)).willReturn(Optional.of(order));
        given(paymentRepository.findByOrderId(1L)).willReturn(Optional.of(payment));

        RefundResponse response = orderService.refundOrder(1L, new RefundRequest("Customer request"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(response.status()).isEqualTo("COMPLETED");
        verify(refundRepository).save(any());
        // 재고 복원 예약이 같은 트랜잭션에 실린다(#34).
        verify(inventoryCompensationStore).recordRefund(1L);
    }

    @Test
    void refundOrder_ShouldThrowException_WhenStatusIsCreated() {
        order.setStatus(OrderStatus.CREATED);
        given(orderRepository.findByIdForUpdate(1L)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.refundOrder(1L, new RefundRequest("Customer request")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("환불할 수 없는 주문 상태입니다");
    }

    // ------------------------------------------------------------------ 고객 주문 상세·목록 (gateway#321)

    @Test
    void getOrder_ShouldIncludeShipment_WhenTrackingNumberIsRegistered() {
        order.setCustomerId("member-1");
        order.setStatus(OrderStatus.SHIPPED);
        given(orderRepository.findById(1L)).willReturn(Optional.of(order));
        Shipment shipment = new Shipment(order, "CJ대한통운", "123456789012");
        given(shipmentRepository.findByOrderId(1L)).willReturn(Optional.of(shipment));

        OrderResponse response = orderService.getOrder(1L, Requester.of("member-1", null, null, false));

        assertThat(response.shipment()).isNotNull();
        assertThat(response.shipment().carrier()).isEqualTo("CJ대한통운");
        assertThat(response.shipment().trackingNumber()).isEqualTo("123456789012");
        assertThat(response.shipment().status()).isEqualTo("SHIPPED");
    }

    @Test
    void getOrder_ShouldHaveNoShipment_BeforeTrackingNumberIsRegistered() {
        order.setCustomerId("member-1");
        given(orderRepository.findById(1L)).willReturn(Optional.of(order));
        given(shipmentRepository.findByOrderId(1L)).willReturn(Optional.empty());

        assertThat(orderService.getOrder(1L, Requester.of("member-1", null, null, false)).shipment()).isNull();
    }

    @Test
    void getOrder_ShouldHideOthersOrderAs404_EvenWithShipment() {
        order.setCustomerId("member-1");
        given(orderRepository.findById(1L)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.getOrder(1L, Requester.of("member-2", null, null, false)))
                .isInstanceOf(java.util.NoSuchElementException.class);
        verifyNoInteractions(shipmentRepository);
    }

    /** 한국 날짜 10/1~10/31 은 UTC 9/30 15:00 이상 ~ 10/31 15:00 미만이다 — 파드가 UTC 로 주문 시각을 저장한다. */
    @Test
    void getMyOrders_ShouldConvertKstDatesToUtcHalfOpenRange() {
        given(orderRepository.findMineBetween(eq("member-1"), eq(null), any(), any(), any())).willReturn(java.util.List.of());
        var expectedSort = org.springframework.data.domain.Sort.by(
                org.springframework.data.domain.Sort.Order.desc("createdAt"),
                org.springframework.data.domain.Sort.Order.desc("id"));

        orderService.getMyOrders("member-1", null,
                java.time.LocalDate.of(2026, 10, 1), java.time.LocalDate.of(2026, 10, 31), 0, 20);

        verify(orderRepository).findMineBetween("member-1", null,
                java.time.LocalDateTime.of(2026, 9, 30, 15, 0), java.time.LocalDateTime.of(2026, 10, 31, 15, 0),
                org.springframework.data.domain.PageRequest.of(0, 20, expectedSort));
    }

    @Test
    void getMyOrders_ShouldReturnEverything_WhenNoFilterIsGiven() {
        given(orderRepository.findMineBetween(any(), any(), any(), any(), any())).willReturn(java.util.List.of(order));
        var row1 = org.mockito.Mockito.mock(com.dh.order.repository.OrderItemRepository.OrderItemSummaryRow.class);
        given(row1.getOrderId()).willReturn(1L);
        given(row1.getProductName()).willReturn("대표 상품");
        var row2 = org.mockito.Mockito.mock(com.dh.order.repository.OrderItemRepository.OrderItemSummaryRow.class);
        given(row2.getOrderId()).willReturn(1L);
        given(row2.getProductName()).willReturn("두 번째 상품");
        given(orderItemRepository.findSummariesByOrderIdIn(java.util.List.of(1L)))
                .willReturn(java.util.List.of(row1, row2));
        var expectedSort = org.springframework.data.domain.Sort.by(
                org.springframework.data.domain.Sort.Order.desc("createdAt"),
                org.springframework.data.domain.Sort.Order.desc("id"));

        var result = orderService.getMyOrders("member-1", null, null, null, null, null);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).itemCount()).isEqualTo(2);
        assertThat(result.get(0).representativeProductName()).isEqualTo("대표 상품");

        verify(orderRepository).findMineBetween(eq("member-1"), eq(null), any(), any(),
                eq(org.springframework.data.domain.Pageable.unpaged(expectedSort)));
        verify(orderItemRepository).findSummariesByOrderIdIn(java.util.List.of(1L));
    }

    @Test
    void getMyOrders_ShouldCapPageSize() {
        given(orderRepository.findMineBetween(any(), any(), any(), any(), any())).willReturn(java.util.List.of());
        var expectedSort = org.springframework.data.domain.Sort.by(
                org.springframework.data.domain.Sort.Order.desc("createdAt"),
                org.springframework.data.domain.Sort.Order.desc("id"));

        orderService.getMyOrders("member-1", null, null, null, 0, 10_000);

        verify(orderRepository).findMineBetween(eq("member-1"), eq(null), any(), any(),
                eq(org.springframework.data.domain.PageRequest.of(0, 100, expectedSort)));
    }

    // ------------------------------------------------------------------ 비회원 주문 조회 (gateway#323)

    @Test
    void lookupGuestOrder_ShouldReturnToken_WhenPhoneDigitsMatch() {
        order.setGuestToken("tok-1");
        order.setOrdererPhone("010-1234-5678");
        given(orderRepository.findById(1L)).willReturn(Optional.of(order));

        assertThat(orderService.lookupGuestOrder(1L, "01012345678").guestToken()).isEqualTo("tok-1");
    }

    @Test
    void lookupGuestOrder_ShouldBe404_ForWrongPhoneOrMemberOrder() {
        order.setGuestToken("tok-1");
        order.setOrdererPhone("010-1234-5678");
        given(orderRepository.findById(1L)).willReturn(Optional.of(order));
        assertThatThrownBy(() -> orderService.lookupGuestOrder(1L, "010-0000-0000"))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThatThrownBy(() -> orderService.lookupGuestOrder(1L, "---"))
                .isInstanceOf(java.util.NoSuchElementException.class);

        Order member = new Order();
        member.setCustomerId("member-1");
        member.setOrdererPhone("010-1234-5678");
        given(orderRepository.findById(2L)).willReturn(Optional.of(member));
        assertThatThrownBy(() -> orderService.lookupGuestOrder(2L, "01012345678"))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }
}
