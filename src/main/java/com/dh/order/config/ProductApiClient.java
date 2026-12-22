package com.dh.order.config;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.dh.order.domain.OrderItem;
import com.dh.order.service.OrderStateException;
import com.dh.order.service.OutOfStockException;
import com.dh.order.service.UpstreamUnavailableException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

// order.api와 product.api의 첫 서비스 간 동기 호출. 결제 확정 시점(payOrder)에 재고를 실제로
// 차감시키기 위함 - 클러스터 내부 DNS로만 호출하므로 게이트웨이/인증을 거치지 않는다.
@Component
public class ProductApiClient {

    private static final Logger log = LoggerFactory.getLogger(ProductApiClient.class);

    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newHttpClient();

    public ProductApiClient(
            @Value("${product-api.base-url:http://product-api.customer.svc.cluster.local:8080}") String baseUrl,
            ObjectMapper objectMapper) {
        this.baseUrl = baseUrl;
        this.objectMapper = objectMapper;
    }

    /**
     * offerId 로 가격·상품·판매자를 확정받는다(order.api#14). 클라이언트가 보낸 가격·상품명·판매자는
     * 신뢰하지 않고 전부 이 응답으로 대체한다 — Redmine posselect #232 / product.api#5.
     *
     * <p>존재하지 않는 id 는 응답에서 빠지므로 호출자가 요청 건수와 대조해야 한다. 결과 맵의 키는 offerId 다.
     *
     * @throws OrderStateException product.api 호출에 실패하면. 가격을 모르는 채로 주문을 만드는
     *         것보다 주문 생성을 실패시키는 편이 안전하다.
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "resolveOffersFallback")
    public Map<Long, ResolvedOffer> resolveOffers(List<Long> offerIds) {
        return fetchOffers("ids", offerIds).stream()
                .collect(Collectors.toMap(ResolvedOffer::offerId, o -> o));
    }

    public Map<Long, ResolvedOffer> resolveOffersFallback(List<Long> offerIds, Throwable t) {
        log.warn("서킷브레이커/폴백 동작 - 상품 서비스 호출 불가 (offerIds={})", offerIds, t);
        throw new UpstreamUnavailableException("order.catalogUnavailable");
    }

    /**
     * variantId 만 아는 품목을 위해 SKU 별 <b>대표 오퍼</b>를 product.api 가 골라 확정해 준다
     * (product.api#69). 지금 장바구니와 주문을 만드는 product.front 가 variantId 만 보내므로, 이
     * 경로 없이 오퍼로 전환하면 그 순간 결제가 깨진다. 결과 맵의 키는 variantId 다.
     *
     * <p>ACTIVE 오퍼가 없는 SKU 는 응답에서 빠진다 — 호출자가 누락으로 판정한다.
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "resolveFeaturedOffersByVariantFallback")
    public Map<Long, ResolvedOffer> resolveFeaturedOffersByVariant(List<Long> variantIds) {
        return fetchOffers("variantIds", variantIds).stream()
                .collect(Collectors.toMap(ResolvedOffer::variantId, o -> o));
    }

    public Map<Long, ResolvedOffer> resolveFeaturedOffersByVariantFallback(List<Long> variantIds, Throwable t) {
        log.warn("서킷브레이커/폴백 동작 - 상품 서비스 호출 불가 (variantIds={})", variantIds, t);
        throw new UpstreamUnavailableException("order.catalogUnavailable");
    }

    /**
     * 주문 전체의 배송비를 product.api 에서 받는다(gateway#322). 계산 규칙(판매자별 묶음 1회, 조건부 무료의
     * 기준액)은 product.api {@code ShippingFeeCalculator} 에만 있다 - 장바구니가 보여 준 금액과 여기서
     * 청구하는 금액이 같은 식에서 나와야 해서 이쪽에 복제하지 않는다.
     *
     * @throws OrderStateException 호출에 실패했거나 응답에 금액이 없으면. 배송비를 모르는 채로 주문을
     *         만들면 그 금액으로 결제가 확정되므로 0 으로 대신하지 않는다.
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "quoteShippingFallback")
    public ShippingQuote quoteShipping(List<ShippingQuoteItem> items) {
        try {
            String json = objectMapper.writeValueAsString(Map.of("items", items));
            HttpRequest request = RequestCorrelationFilter.withCorrelationHeader(
                            HttpRequest.newBuilder(URI.create(baseUrl + "/internal/offers/shipping-quote")))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(2))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                log.warn("배송비 견적 조회 실패 (status={}, body={})", response.statusCode(), response.body());
                throw new UpstreamUnavailableException("order.catalogUnavailable");
            }
            ShippingQuote quote = objectMapper.readValue(response.body(), ShippingQuote.class);
            BigDecimal fee = quote.shippingFee();
            if (fee == null || fee.signum() < 0) {
                log.warn("배송비 견적 응답이 올바르지 않다 (body={})", response.body());
                throw new UpstreamUnavailableException("order.catalogUnavailable");
            }
            // 반품 배송비는 이 필드를 싣지 않는 product.api(배포 순서 역전)와도 동작해야 하므로 없으면 0 이다.
            BigDecimal returnFee = quote.returnShippingFee() == null || quote.returnShippingFee().signum() < 0
                    ? BigDecimal.ZERO : quote.returnShippingFee();
            return new ShippingQuote(fee, returnFee);
        } catch (IOException e) {
            log.warn("상품 서비스 연결 실패 (배송비 견적, items={})", items, e);
            throw new UpstreamUnavailableException("order.catalogUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("상품 서비스 호출 중단 (배송비 견적, items={})", items, e);
            throw new UpstreamUnavailableException("order.catalogUnavailable");
        }
    }

    public ShippingQuote quoteShippingFallback(List<ShippingQuoteItem> items, Throwable t) {
        log.warn("서킷브레이커/폴백 동작 - 상품 서비스 호출 불가 (배송비 견적, items={})", items, t);
        throw new UpstreamUnavailableException("order.catalogUnavailable");
    }

    /**
     * 배송비 견적 요청의 한 줄 - 확정된 오퍼와 수량. 주문 생성 때는 금액을 보내지 않는다(product.api 가 다시 읽는다).
     * {@code unitPrice} 는 부분 취소·반품 뒤 남은 품목을 <b>주문 당시 단가</b>로 다시 계산할 때만 채운다(gateway#320).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ShippingQuoteItem(Long offerId, int quantity, BigDecimal unitPrice) {

        public ShippingQuoteItem(Long offerId, int quantity) {
            this(offerId, quantity, null);
        }
    }

    /** 배송비와 반품 배송비(편도, gateway#320). */
    public record ShippingQuote(BigDecimal shippingFee, BigDecimal returnShippingFee) {
    }

    /** 상품 옵션(variant) 하나 — 교환 옵션 판정용(gateway#320). {@code label} 은 옵션 값들을 " / " 로 이은 것. */
    public record VariantOption(Long variantId, BigDecimal price, boolean active, Integer stockQuantity, String label) {
    }

    private record VariantPayload(Long id, BigDecimal price, boolean active, Integer stockQuantity,
            List<Map<String, Object>> optionValues) {
    }

    /**
     * 상품의 옵션 목록(product.api 공개 경로 {@code GET /api/products/{id}/variants}). 숨김·판매 중지 상품이면
     * product.api 가 404 를 주므로 빈 목록이다 — 교환할 수 없다는 뜻이다.
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "listVariantsFallback")
    public List<VariantOption> listVariants(Long productId) {
        URI uri = URI.create(baseUrl + "/api/products/" + productId + "/variants");
        try {
            HttpResponse<String> response = httpClient.send(
                    RequestCorrelationFilter.withCorrelationHeader(HttpRequest.newBuilder(uri))
                            .timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return List.of();
            }
            if (response.statusCode() >= 400) {
                log.warn("옵션 목록 조회 실패 (productId={}, status={})", productId, response.statusCode());
                throw new UpstreamUnavailableException("order.catalogUnavailable");
            }
            return objectMapper.readValue(response.body(), new TypeReference<List<VariantPayload>>() {
            }).stream()
                    .map(v -> new VariantOption(v.id(), v.price(), v.active(), v.stockQuantity(), label(v.optionValues())))
                    .toList();
        } catch (IOException e) {
            log.warn("상품 서비스 연결 실패 (옵션 목록, productId={})", productId, e);
            throw new UpstreamUnavailableException("order.catalogUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpstreamUnavailableException("order.catalogUnavailable");
        }
    }

    public List<VariantOption> listVariantsFallback(Long productId, Throwable t) {
        log.warn("서킷브레이커/폴백 동작 - 옵션 목록 조회 불가 (productId={})", productId, t);
        throw new UpstreamUnavailableException("order.catalogUnavailable");
    }

    /** 옵션 값들을 "블랙 / L" 처럼 잇는다. 값이 없는 단일 옵션 상품은 "기본". */
    private static String label(List<Map<String, Object>> optionValues) {
        if (optionValues == null || optionValues.isEmpty()) {
            return "기본";
        }
        return optionValues.stream()
                .map(v -> String.valueOf(v.getOrDefault("value", "")))
                .filter(s -> !s.isBlank())
                .collect(Collectors.joining(" / "));
    }

    /**
     * 교환 발송분 재고 차감(gateway#320, product.api {@code /internal/inventory/deduct-claim}). 같은 키는 한 번만 빠진다.
     *
     * @throws OrderStateException 재고가 부족하면 {@code order.exchangeOutOfStock}, 그 밖의 실패는 재고 확인 실패
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "deductForClaimFallback")
    public void deductForClaim(Long orderId, String claimKey, List<PartialRestoreItem> items) {
        try {
            String json = objectMapper.writeValueAsString(Map.of("orderId", orderId, "claimKey", claimKey, "items", items));
            HttpResponse<String> response = httpClient.send(
                    RequestCorrelationFilter.withCorrelationHeader(
                                    HttpRequest.newBuilder(URI.create(baseUrl + "/internal/inventory/deduct-claim")))
                            .header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(2))
                            .POST(HttpRequest.BodyPublishers.ofString(json))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 409) {
                log.info("교환 옵션 재고 부족 (orderId={}, claimKey={}, body={})", orderId, claimKey, response.body());
                throw new com.dh.order.service.ExchangeOutOfStockException();
            }
            if (response.statusCode() >= 400) {
                log.warn("교환 차감 실패 (orderId={}, status={}, body={})", orderId, response.statusCode(), response.body());
                throw new UpstreamUnavailableException("order.inventoryUnavailable");
            }
        } catch (IOException e) {
            log.warn("재고 서비스 연결 실패 (교환 차감, orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        }
    }

    public void deductForClaimFallback(Long orderId, String claimKey, List<PartialRestoreItem> items, Throwable t) {
        if (t instanceof com.dh.order.service.ExchangeOutOfStockException e) {
            throw e;
        }
        log.warn("서킷브레이커/폴백 동작 - 교환 차감 불가 (orderId={})", orderId, t);
        throw new UpstreamUnavailableException("order.inventoryUnavailable");
    }

    /** 부분 복원 한 줄(gateway#320). */
    public record PartialRestoreItem(Long variantId, int quantity) {
    }

    /**
     * 클레임 품목만 재고에 되돌린다(gateway#320, product.api {@code /internal/inventory/restore-partial}).
     * {@code claimKey} 가 같으면 product.api 가 한 번만 반영하므로 재시도는 안전하다.
     *
     * @throws OrderStateException 호출에 실패하면 — 호출자(보상기)가 행을 남겨 재시도한다
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "restorePartialFallback")
    public void restorePartial(Long orderId, String claimKey, List<PartialRestoreItem> items) {
        try {
            String json = objectMapper.writeValueAsString(Map.of("orderId", orderId, "claimKey", claimKey, "items", items));
            HttpRequest request = RequestCorrelationFilter.withCorrelationHeader(
                            HttpRequest.newBuilder(URI.create(baseUrl + "/internal/inventory/restore-partial")))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(2))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                log.warn("부분 재고 복원 실패 (orderId={}, claimKey={}, status={}, body={})",
                        orderId, claimKey, response.statusCode(), response.body());
                throw new UpstreamUnavailableException("order.inventoryUnavailable");
            }
        } catch (IOException e) {
            log.warn("재고 서비스 연결 실패 (부분 복원, orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("재고 서비스 호출 중단 (부분 복원, orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        }
    }

    public void restorePartialFallback(Long orderId, String claimKey, List<PartialRestoreItem> items, Throwable t) {
        log.warn("서킷브레이커/폴백 동작 - 부분 재고 복원 불가 (orderId={}, claimKey={})", orderId, claimKey, t);
        throw new UpstreamUnavailableException("order.inventoryUnavailable");
    }

    private List<ResolvedOffer> fetchOffers(String param, List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        String joined = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        URI uri = URI.create(baseUrl + "/internal/offers/resolve?" + param + "=" + joined);
        try {
            HttpRequest request = RequestCorrelationFilter.withCorrelationHeader(HttpRequest.newBuilder(uri))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                log.warn("오퍼 확정 조회 실패 (status={}, body={})", response.statusCode(), response.body());
                throw new UpstreamUnavailableException("order.catalogUnavailable");
            }
            return objectMapper.readValue(response.body(), new TypeReference<List<ResolvedOffer>>() {
            });
        } catch (IOException e) {
            log.warn("상품 서비스 연결 실패 ({}={})", param, ids, e);
            throw new UpstreamUnavailableException("order.catalogUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("상품 서비스 호출 중단 ({}={})", param, ids, e);
            throw new UpstreamUnavailableException("order.catalogUnavailable");
        }
    }

    /**
     * product.api 가 확정해 준 오퍼({@code OfferResolveResponse}). 주문 금액과 판매자 스냅샷의
     * 유일한 출처다. variantId 는 재고 차감 기준 키로 계속 쓴다(1P 재고는 variant 단위).
     *
     * <p>{@code active=false} 면 주문 불가다 — 오퍼 상태만이 아니라 숨김 상품·판매 기간 밖·판매자
     * 정지·해지까지 합친 값이다(product.api#108). {@code maxPurchaseQuantity} 는 상품 단위 1회 최대
     * 구매 수량(null = 제한 없음, product.api#97). 이 두 값이 오퍼 응답에 실리기 전에 주문을 오퍼
     * 기준으로 바꾸면 그 차단들이 한꺼번에 사라진다.
     */
    public record ResolvedOffer(
            Long offerId,
            Long variantId,
            Long productId,
            String productName,
            Long sellerId,
            String sellerName,
            BigDecimal price,
            BigDecimal shippingFee,
            boolean freeShipping,
            Short leadTimeDays,
            boolean active,
            Integer maxPurchaseQuantity,
            /**
             * variant 의 현재 재고(order.api#47). 주문 생성 때 미리 거르는 용도의 조회값이고 예약이 아니다.
             * 이 필드를 싣지 않는 product.api 와도 동작해야 하므로 null 이면 "모름"으로 보고 검사를 건너뛴다.
             */
            Integer stockQuantity) {
    }

    /**
     * @throws OutOfStockException product.api 가 재고 부족(409)으로 거절하면
     * @throws OrderStateException 그 밖의 오류 응답이거나 호출에 실패하면 (둘 다 ApiExceptionHandler가 409로 응답)
     */
    @CircuitBreaker(name = "productApi", fallbackMethod = "deductInventoryFallback")
    public void deductInventory(Long orderId, List<OrderItem> items) {
        List<Map<String, Object>> itemPayload = items.stream()
                .map(item -> Map.<String, Object>of("variantId", item.getVariantId(), "quantity", item.getQuantity()))
                .toList();
        Map<String, Object> body = Map.of("orderId", orderId, "items", itemPayload);

        try {
            String json = objectMapper.writeValueAsString(body);
            HttpRequest request = RequestCorrelationFilter.withCorrelationHeader(
                            HttpRequest.newBuilder(URI.create(baseUrl + "/internal/inventory/deduct")))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(2))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            // product.api의 원문 응답은 고객에게 보여줄 것이 아니므로 로그로만 남긴다.
            if (response.statusCode() == 409) {
                // 재고 부족은 product.api 가 정상적으로 내린 거절이다 - 장애와 섞지 않는다(order.api#45).
                log.info("재고 부족으로 차감 거절 (orderId={}, body={})", orderId, response.body());
                throw new OutOfStockException();
            }
            if (response.statusCode() >= 400) {
                log.warn("재고 차감 실패 (orderId={}, status={}, body={})", orderId, response.statusCode(), response.body());
                throw new UpstreamUnavailableException("order.inventoryUnavailable");
            }
        } catch (IOException e) {
            // OrderStateException은 메시지 키만 들고 다녀서 cause를 못 싣는다 — 원인은 여기서 로그로 남긴다.
            log.warn("재고 서비스 연결 실패 (orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("재고 서비스 호출 중단 (orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        }
    }

    public void deductInventoryFallback(Long orderId, List<OrderItem> items, Throwable t) {
        // 폴백은 메서드가 던진 모든 예외를 받는다. 재고 부족까지 "호출 불가"로 바꾸면 고객은 품절 상품에
        // "잠시 후 다시 시도"를 안내받는다 - 그대로 내보낸다.
        if (t instanceof OutOfStockException outOfStock) {
            throw outOfStock;
        }
        log.warn("서킷브레이커/폴백 동작 - 재고 서비스 호출 불가 (orderId={})", orderId, t);
        throw new UpstreamUnavailableException("order.inventoryUnavailable");
    }

    @CircuitBreaker(name = "productApi", fallbackMethod = "restoreInventoryFallback")
    public void restoreInventory(Long orderId, List<com.dh.order.dto.OrderDtos.OrderItemResponse> items) {
        List<Map<String, Object>> itemPayload = items.stream()
                .map(item -> Map.<String, Object>of("variantId", item.variantId(), "quantity", item.quantity()))
                .toList();
        Map<String, Object> body = Map.of("orderId", orderId, "items", itemPayload);

        try {
            String json = objectMapper.writeValueAsString(body);
            HttpRequest request = RequestCorrelationFilter.withCorrelationHeader(
                            HttpRequest.newBuilder(URI.create(baseUrl + "/internal/inventory/restore")))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(2))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                log.warn("재고 복원 실패 (orderId={}, status={}, body={})", orderId, response.statusCode(), response.body());
                throw new UpstreamUnavailableException("order.inventoryUnavailable");
            }
        } catch (IOException e) {
            log.warn("재고 서비스 연결 실패 (orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("재고 서비스 호출 중단 (orderId={})", orderId, e);
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        }
    }

    public void restoreInventoryFallback(Long orderId, List<com.dh.order.dto.OrderDtos.OrderItemResponse> items, Throwable t) {
        log.warn("서킷브레이커/폴백 동작 - 재고 복원 불가 (orderId={})", orderId, t);
        throw new UpstreamUnavailableException("order.inventoryUnavailable");
    }
}
