package com.dh.order.controller;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.dh.order.repository.OrderItemRepository;

/**
 * product.api 가 메인 페이지 「베스트 상품」을 고를 때 부르는 상품별 판매 수량 상위 목록(gateway#414).
 *
 * <p>{@code /internal/**} 는 게이트웨이에 라우트가 없어 클러스터 내부망에서만 호출할 수 있다
 * ({@link InternalPurchaseSummaryController} 와 같은 신뢰 경계). 판매량은 외부에 공개하지 않는 값이다.
 *
 * <p>여기서는 상품이 지금 팔리는 중인지 모른다 — 숨김·삭제된 상품을 거르는 것은 호출하는 쪽의 몫이다.
 *
 * @author leedohyun
 * @since 2026-12-22
 * @see <a href="https://github.com/lee-dohyun/gateway/issues/414">gateway#414</a>
 */
@RestController
@RequestMapping("/internal/product-sales")
public class InternalProductSalesController {

    private static final int MAX_DAYS = 365;
    private static final int MAX_LIMIT = 200;

    private final OrderItemRepository orderItemRepository;

    public InternalProductSalesController(OrderItemRepository orderItemRepository) {
        this.orderItemRepository = orderItemRepository;
    }

    public record ProductSalesResponse(Long productId, long soldQuantity) {
    }

    /**
     * @param days  최근 며칠의 주문을 셀지(1~365). 시각이 아니라 일수로 받는다 — 주문 시각은 타임존 없는
     *              값이라 호출하는 쪽의 시계로 만든 기준 시각과 섞으면 어긋난다.
     * @param limit 최대 상품 수(1~200)
     */
    @GetMapping("/top")
    public List<ProductSalesResponse> top(
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "20") int limit) {
        LocalDateTime since = LocalDateTime.now().minusDays(Math.clamp(days, 1, MAX_DAYS));
        return orderItemRepository.findTopSelling(since, PageRequest.of(0, Math.clamp(limit, 1, MAX_LIMIT))).stream()
                .map(row -> new ProductSalesResponse(row.getProductId(), row.getSoldQuantity()))
                .toList();
    }
}
