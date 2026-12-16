package com.dh.order.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dh.order.domain.OrderItem;

/**
 * 리뷰 작성 자격 판정 전용 조회 리포지토리 (gateway#333).
 *
 * <p>구매 확정(DELIVERED) 상태이고 전량 취소·반품되지 않은 본인 주문 항목만 리뷰 작성 대상으로 인정한다.
 */
public interface OrderItemRepository extends JpaRepository<OrderItem, Long> {

    @Query("""
            select o.id as orderId,
                   i.id as orderItemId,
                   i.productId as productId,
                   i.variantId as variantId,
                   s.deliveredAt as deliveredAt,
                   o.createdAt as createdAt
            from OrderItem i
            join i.order o
            left join Shipment s on s.order = o
            where o.customerId = :userId
              and i.productId = :productId
              and o.status = com.dh.order.domain.OrderStatus.DELIVERED
              and i.claimedQuantity < i.quantity
            order by coalesce(s.deliveredAt, o.createdAt) desc, i.id desc
            """)
    List<EligibleOrderItemRow> findEligibleReviewItems(
            @Param("userId") String userId,
            @Param("productId") Long productId);

    @Query("select i from OrderItem i join fetch i.order where i.id = :orderItemId")
    Optional<OrderItem> findByIdWithOrder(@Param("orderItemId") Long orderItemId);

    interface EligibleOrderItemRow {
        Long getOrderId();

        Long getOrderItemId();

        Long getProductId();

        Long getVariantId();

        LocalDateTime getDeliveredAt();

        LocalDateTime getCreatedAt();
    }
}
