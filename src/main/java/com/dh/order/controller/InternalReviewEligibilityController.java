package com.dh.order.controller;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.dh.order.domain.Order;
import com.dh.order.domain.OrderItem;
import com.dh.order.domain.OrderStatus;
import com.dh.order.repository.OrderItemRepository;

/**
 * product.api 의 상품 리뷰 작성 자격 확인용 내부 API (gateway#333).
 *
 * <p>{@code /internal/**} 는 게이트웨이에 라우트가 없어 클러스터 내부망에서만 호출할 수 있다
 * ({@link InternalPurchaseSummaryController} 와 같은 신뢰 경계).
 * 소유자 판정은 불변 식별자인 {@code customerId}(Keycloak sub)만 사용한다.
 */
@RestController
@RequestMapping("/internal/orders")
public class InternalReviewEligibilityController {

    private final OrderItemRepository orderItemRepository;

    public InternalReviewEligibilityController(OrderItemRepository orderItemRepository) {
        this.orderItemRepository = orderItemRepository;
    }

    public record EligibleOrderItemResponse(
            Long orderId,
            Long orderItemId,
            Long productId,
            Long variantId,
            LocalDateTime deliveredAt,
            LocalDateTime createdAt) {
    }

    public record ReviewEligibilityCheckResponse(
            boolean eligible,
            Long orderId,
            Long orderItemId,
            Long productId,
            String reason) {
    }

    /**
     * 특정 회원(sub)이 해당 상품에 대해 리뷰를 작성할 수 있는 배송 완료(DELIVERED) 주문 항목 목록.
     */
    @GetMapping("/review-eligibility")
    public List<EligibleOrderItemResponse> listEligibleItems(
            @RequestParam("userId") String userId,
            @RequestParam("productId") Long productId) {
        if (userId == null || userId.isBlank() || productId == null) {
            return List.of();
        }
        return orderItemRepository.findEligibleReviewItems(userId, productId).stream()
                .map(row -> new EligibleOrderItemResponse(
                        row.getOrderId(),
                        row.getOrderItemId(),
                        row.getProductId(),
                        row.getVariantId(),
                        row.getDeliveredAt(),
                        row.getCreatedAt()))
                .toList();
    }

    /**
     * 단건 주문 항목이 해당 회원(sub)의 해당 상품 배송 완료 구매 건인지 검증한다.
     */
    @GetMapping("/items/{orderItemId}/review-eligibility")
    public ReviewEligibilityCheckResponse checkEligibility(
            @PathVariable Long orderItemId,
            @RequestParam("userId") String userId,
            @RequestParam("productId") Long productId) {
        if (userId == null || userId.isBlank()) {
            return new ReviewEligibilityCheckResponse(false, null, orderItemId, productId, "MISSING_USER");
        }
        OrderItem item = orderItemRepository.findByIdWithOrder(orderItemId).orElse(null);
        if (item == null) {
            return new ReviewEligibilityCheckResponse(false, null, orderItemId, productId, "ORDER_ITEM_NOT_FOUND");
        }
        Order order = item.getOrder();
        if (order.getCustomerId() == null || !order.getCustomerId().equals(userId)) {
            return new ReviewEligibilityCheckResponse(false, null, orderItemId, productId, "NOT_OWNER");
        }
        if (!item.getProductId().equals(productId)) {
            return new ReviewEligibilityCheckResponse(false, order.getId(), orderItemId, productId, "PRODUCT_MISMATCH");
        }
        if (order.getStatus() != OrderStatus.DELIVERED) {
            return new ReviewEligibilityCheckResponse(false, order.getId(), orderItemId, productId, "NOT_DELIVERED");
        }
        if (item.getClaimedQuantity() >= item.getQuantity()) {
            return new ReviewEligibilityCheckResponse(false, order.getId(), orderItemId, productId, "FULLY_CLAIMED");
        }
        return new ReviewEligibilityCheckResponse(true, order.getId(), item.getId(), item.getProductId(), null);
    }
}
