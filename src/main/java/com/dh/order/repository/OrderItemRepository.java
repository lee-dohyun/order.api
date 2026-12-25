package com.dh.order.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.dh.order.domain.OrderItem;

/**
 * 주문 항목 조회 리포지토리 — 리뷰 작성 자격 판정(gateway#333)과 상품별 판매 집계(gateway#414).
 *
 * <p>리뷰는 구매 확정(DELIVERED) 상태이고 전량 취소·반품되지 않은 본인 주문 항목만 리뷰 작성 대상으로 인정한다.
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

    /**
     * 상품별 판매 수량 상위(gateway#414). 결제된 뒤 취소·환불되지 않은 주문만 세고, 클레임이 잡고 있는 수량은 뺀다 —
     * 주문 후 반품을 반복해 순위를 올릴 수 없게 하기 위해서다. 교환도 같은 칼럼을 쓰므로 함께 빠진다.
     * 수량이 같으면 상품 id 가 큰(나중에 등록된) 쪽이 먼저라 순서가 매번 같다.
     */
    @Query("""
            select i.productId as productId,
                   sum(i.quantity - i.claimedQuantity) as soldQuantity
            from OrderItem i
            join i.order o
            where o.status in (com.dh.order.domain.OrderStatus.PAID,
                               com.dh.order.domain.OrderStatus.PREPARING,
                               com.dh.order.domain.OrderStatus.SHIPPED,
                               com.dh.order.domain.OrderStatus.DELIVERED)
              and o.createdAt >= :since
            group by i.productId
            having sum(i.quantity - i.claimedQuantity) > 0
            order by sum(i.quantity - i.claimedQuantity) desc, i.productId desc
            """)
    List<ProductSalesRow> findTopSelling(@Param("since") LocalDateTime since, Pageable pageable);

    /**
     * 여러 주문의 품목 요약(품목 수 + 첫 품목명)을 단건 배치 쿼리로 조회한다 — 내 주문 목록의 N+1 제거(order.api#94).
     * {@code id ASC} 로 정렬해 주문별 첫 행의 {@code productName} 이 대표 상품명이 된다.
     *
     * @author leedohyun
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
     */
    @Query("""
            select i.order.id as orderId,
                   i.productName as productName
            from OrderItem i
            where i.order.id in :orderIds
            order by i.order.id asc, i.id asc
            """)
    List<OrderItemSummaryRow> findSummariesByOrderIdIn(@Param("orderIds") Collection<Long> orderIds);

    interface OrderItemSummaryRow {
        Long getOrderId();

        String getProductName();
    }

    interface ProductSalesRow {
        Long getProductId();

        Long getSoldQuantity();
    }

    interface EligibleOrderItemRow {
        Long getOrderId();

        Long getOrderItemId();

        Long getProductId();

        Long getVariantId();

        LocalDateTime getDeliveredAt();

        LocalDateTime getCreatedAt();
    }
}
