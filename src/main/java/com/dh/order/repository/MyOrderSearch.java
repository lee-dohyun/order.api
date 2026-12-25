package com.dh.order.repository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.data.jpa.domain.Specification;

import com.dh.order.domain.Order;
import com.dh.order.domain.OrderItem;
import com.dh.order.domain.OrderStatus;

import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;

/**
 * 내 주문 목록 검색 조건. 소유자 조건은 {@link OrderRepository#findMineBetween} 과 동일하며,
 * 선택 상태·검색어 조합에서 Postgres null 파라미터 타입 오류를 피하기 위해 {@link AdminOrderSearch} 와
 * 같은 Criteria 조립 방식을 쓴다.
 *
 * @author leedohyun
 * @since 2026-12-25
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
 */
public record MyOrderSearch(
        String customerId,
        String customerEmail,
        LocalDateTime from,
        LocalDateTime to,
        OrderStatus status,
        String keyword) {

    /** 주문번호로 볼 수 있는 최대 자릿수 — 넘으면 Long 파싱이 터진다. */
    private static final int MAX_ID_DIGITS = 18;

    public Specification<Order> toSpecification() {
        return (root, query, cb) -> {
            Predicate owner;
            if (customerId != null && customerEmail != null) {
                owner = cb.or(
                        cb.equal(root.get("customerId"), customerId),
                        cb.and(cb.isNull(root.get("customerId")), cb.equal(root.get("customerEmail"), customerEmail)));
            } else if (customerId != null) {
                owner = cb.equal(root.get("customerId"), customerId);
            } else if (customerEmail != null) {
                owner = cb.and(cb.isNull(root.get("customerId")), cb.equal(root.get("customerEmail"), customerEmail));
            } else {
                // 둘 다 없으면 게스트 주문(customer_id IS NULL)이 딸려오지 않도록 즉시 빈 결과로 막는다.
                return cb.disjunction();
            }

            List<Predicate> where = new ArrayList<>();
            where.add(owner);
            if (from != null) {
                where.add(cb.greaterThanOrEqualTo(root.get("createdAt"), from));
            }
            if (to != null) {
                where.add(cb.lessThan(root.get("createdAt"), to));
            }
            if (status != null) {
                where.add(cb.equal(root.get("status"), status));
            }

            String text = keyword == null ? "" : keyword.trim();
            if (!text.isEmpty()) {
                List<Predicate> any = new ArrayList<>();
                // 품목 조인 대신 EXISTS 서브쿼리를 써서 주문당 행 중복과 페이징 개수 왜곡을 막는다.
                Subquery<Long> itemSubquery = query.subquery(Long.class);
                Root<OrderItem> item = itemSubquery.from(OrderItem.class);
                String like = "%" + escapeLike(text.toLowerCase(Locale.ROOT)) + "%";
                itemSubquery.select(cb.literal(1L))
                        .where(cb.equal(item.get("order"), root),
                                cb.like(cb.lower(item.get("productName")), like, '\\'));
                any.add(cb.exists(itemSubquery));

                if (text.matches("#?[0-9]{1," + MAX_ID_DIGITS + "}")) {
                    any.add(cb.equal(root.get("id"), Long.parseLong(text.replace("#", ""))));
                }
                where.add(cb.or(any.toArray(Predicate[]::new)));
            }
            return cb.and(where.toArray(Predicate[]::new));
        };
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
