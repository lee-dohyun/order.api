package com.dh.order.service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.NoSuchElementException;

import org.hibernate.Hibernate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.dh.order.domain.Order;
import com.dh.order.domain.OrderStatus;
import com.dh.order.payment.Payment;
import com.dh.order.payment.PaymentRepository;
import com.dh.order.repository.OrderRepository;

/**
 * {@code OrderService.payOrder}의 "로컬 커밋" 단계만 담당하는 좁은 트랜잭션 경계다.
 *
 * <p>payOrder는 재고 차감(원격 HTTP, 5초 타임아웃) 동안 DB 커넥션을 붙잡지 않으려고
 * {@code Propagation.NOT_SUPPORTED}로 도는데, 그 상태에서 같은 클래스 안에 이 로직을
 * {@code @Transactional} 메서드로만 선언하면 self-invocation이라 Spring 프록시를 타지
 * 않아 트랜잭션이 전혀 걸리지 않는다(AGENTS.md가 "새 쓰기 경로는 가급적 별도 서비스로
 * 분리한다"고 권고하는 이유가 정확히 이거다). 그래서 별도 빈으로 뺐다.
 *
 * <p>주문 상태 전이(PAID)와 Payment 저장을 하나의 트랜잭션으로 묶어야 "재고는 빠졌는데
 * 결제 기록만 없는" 상태가 나지 않는다.
 */
@Component
public class OrderPaymentFinalizer {

    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final InventoryCompensationStore inventoryCompensationStore;

    public OrderPaymentFinalizer(OrderRepository orderRepository, PaymentRepository paymentRepository,
            InventoryCompensationStore inventoryCompensationStore) {
        this.orderRepository = orderRepository;
        this.paymentRepository = paymentRepository;
        this.inventoryCompensationStore = inventoryCompensationStore;
    }

    /**
     * payOrder가 처음 CREATED를 확인한 뒤 재고 차감(원격 호출)이 끝날 때까지는 트랜잭션이
     * 없으므로, 그 사이 다른 요청이 먼저 결제를 끝냈을 수 있다. 여기서 행을 새로 읽어 상태를
     * 다시 확인해 그 경합 창을 좁힌다 - 완전히 없애지는 못한다(두 요청이 여기 진입도 동시에
     * 할 수 있다). 최종 방어는 {@code payments.order_id} UNIQUE 제약(V3)이고, 두 경우 모두
     * payOrder 쪽에서 "이미 결제됨"과 "진짜 실패"를 구분해 처리한다.
     *
     * <p>결제 시도 행({@code inventory_compensations})을 같은 트랜잭션에서 닫는다(#34). 닫지 못했다면
     * 스케줄러가 이 시도를 죽은 것으로 보고 재고 복원을 시작한 것이므로 결제를 확정하지 않는다 -
     * 확정하면 재고는 되돌려졌는데 주문은 PAID 인 초과 판매가 된다.
     *
     * @throws NoSuchElementException 주문이 없으면(정상 흐름에서는 사실상 발생하지 않는다)
     * @throws IllegalStateException 이미 CREATED가 아니거나(동시 결제 경합에서 진 경우), 결제 시도
     *         행이 열려 있지 않으면(복원이 시작됐거나 {@code beginPayment} 없이 불린 경우)
     */
    /**
     * 행 잠금 아래에서 주문이 아직 결제 가능한(미결제·미만료) 상태인지 확인하고 결제 시도 행(WATCHING)을 남긴다
     * (order.api#34, #91).
     *
     * <p>만료 워커({@link OrderExpirationService#expireBatch})와 동일한 {@code orders} 행 잠금 순서로 직렬화하므로,
     * 만료와 결제가 동시에 들어와도 한쪽만 이긴다.
     *
     * @throws NoSuchElementException 주문이 없을 때
     * @throws OrderStateException 유효기간이 지났거나({@code order.expired}) 이미 결제/취소된 주문({@code order.alreadyPaid})일 때
     * @throws UpstreamUnavailableException 재고 복원이 진행 중이어서 지금 결제를 받을 수 없을 때
     */
    @Transactional
    public void beginPaymentIfOpen(Long orderId, LocalDateTime now, Duration ttl) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new NoSuchElementException("order not found: " + orderId));
        if ((order.getStatus() == OrderStatus.CANCELLED
                && Order.CANCEL_REASON_PAYMENT_EXPIRED.equals(order.getCancelReason()))
                || (order.getStatus() == OrderStatus.CREATED && order.isExpired(now, ttl))) {
            throw new OrderStateException("order.expired", String.valueOf(orderId));
        }
        if (order.getStatus() != OrderStatus.CREATED) {
            throw new OrderStateException("order.alreadyPaid", String.valueOf(orderId));
        }
        if (!inventoryCompensationStore.beginPayment(orderId)) {
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        }
    }

    @Transactional
    public Order markPaid(Long orderId) {
        // 만료 워커·beginPaymentIfOpen 과 동일한 행 잠금 순서를 유지한다(order.api#91).
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new NoSuchElementException("order not found: " + orderId));
        if (order.getStatus() != OrderStatus.CREATED) {
            throw new IllegalStateException("order already committed by a concurrent request: " + orderId);
        }
        if (!inventoryCompensationStore.settlePayment(orderId)) {
            throw new IllegalStateException("payment attempt is no longer open (restore in progress): " + orderId);
        }
        order.setStatus(OrderStatus.PAID);
        order.setPaidAt(LocalDateTime.now());
        paymentRepository.save(new Payment(order, order.getTotalPrice(), "MOCK"));
        // payOrder 는 NOT_SUPPORTED 로 돌며 커밋 직후 알림 발송·응답 조립에서 items 를 읽는다.
        Hibernate.initialize(order.getItems());
        return order;
    }
}
