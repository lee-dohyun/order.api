package com.dh.order.service;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Currency;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import com.dh.order.claim.ClaimReason;
import com.dh.order.config.AuthApiClient;
import com.dh.order.config.AuthApiClient.MemberNotification;
import com.dh.order.config.LocaleConfig;
import com.dh.order.config.Messages;
import com.dh.order.config.MoneyFormatter;
import com.dh.order.domain.Order;
import com.dh.order.repository.OrderRepository;
import com.dh.order.service.NotificationFailureStore.Params;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

@Service
public class OrderNotificationService {

    private static final Logger log = LoggerFactory.getLogger(OrderNotificationService.class);

    /**
     * 알림을 눌렀을 때 가는 주문 상세 딥링크(order.api#94).
     *
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
     */
    static String orderLink(Long orderId) {
        return "https://customer.posselect.com/mypage/orders/" + orderId;
    }

    /** 비회원 주문 조회 화면(product.front, 로그인 없이 열린다 — gateway#323). 게스트 토큰이 곧 열쇠다. */
    static final String GUEST_ORDER_LINK = "https://product.posselect.com/guest-order?id=%d&token=%s";

    /**
     * 택배사 이름(관리자가 자유 입력)에 이 단어가 들어 있으면 조회 링크를 붙인다. 모르는 택배사는 링크 없이
     * 택배사와 운송장번호만 안내한다 — 추측한 주소를 고객에게 보내지 않는다. 조회 주소는 택배사 공개 페이지 기준이라 바뀔 수 있다.
     */
    static final Map<String, String> TRACKING_URLS = Map.of(
            "대한통운", "https://trace.cjlogistics.com/next/tracking.html?wblNo=%s",
            "CJ", "https://trace.cjlogistics.com/next/tracking.html?wblNo=%s",
            "한진", "https://www.hanjin.com/kor/CMS/DeliveryMgr/WaybillResult.do?mCode=MN038&schLang=KR&wblnumText2=%s",
            "롯데", "https://www.lotteglogis.com/home/reservation/tracking/linkView?InvNo=%s",
            "우체국", "https://service.epost.go.kr/trace.RetrieveDomRigiTraceList.comm?sid1=%s");

    /** 발송 시도 결과. 재시도도 한 번의 시도로 센다. Prometheus 이름은 {@code order_notification_total}. */
    static final String METRIC = "order.notification";

    private final JavaMailSender mailSender;
    private final AuthApiClient authApiClient;
    private final OrderRepository orderRepository;
    private final NotificationFailureStore failureStore;
    private final Messages messages;
    private final MeterRegistry meterRegistry;
    private final String mailFrom;
    private final Currency baseCurrency;

    public OrderNotificationService(
            JavaMailSender mailSender,
            AuthApiClient authApiClient,
            OrderRepository orderRepository,
            NotificationFailureStore failureStore,
            Messages messages,
            MeterRegistry meterRegistry,
            @Value("${app.mail-from}") String mailFrom,
            @Value("${app.base-currency}") String baseCurrency) {
        this.mailSender = mailSender;
        this.authApiClient = authApiClient;
        this.orderRepository = orderRepository;
        this.failureStore = failureStore;
        this.messages = messages;
        this.meterRegistry = meterRegistry;
        this.mailFrom = mailFrom;
        this.baseCurrency = Currency.getInstance(baseCurrency);
        // 첫 발송 전에도 0 으로 보이게 미리 만든다 - 없던 시계열이 1 로 나타나면 increase() 가 그 첫 건을 놓친다.
        for (NotificationKind kind : NotificationKind.values()) {
            counter(kind, "sent");
            counter(kind, "failed");
        }
    }

    /**
     * 결제 완료 통지 — 회원 알림함(헤더 알림)과 메일. 둘은 서로 독립이다: 한쪽이 실패하거나 대상이 없어도
     * 다른 쪽은 보낸다. 어느 쪽 실패도 결제 자체를 실패시키면 안 되므로 예외는 각자 흡수하고 재시도로 넘긴다.
     */
    public void notifyPaid(Order order) {
        // 결제 요청을 보낸 고객 본인의 요청 스레드에서 호출되므로 요청 로케일이 곧 고객의 언어다.
        // 재시도에는 요청이 없어 주문에 저장된 로케일을 쓴다(resend).
        Locale locale = LocaleContextHolder.getLocale();
        attempt(order.getId(), NotificationKind.PAID_INBOX, Params.NONE, () -> order, o -> locale);
        attempt(order.getId(), NotificationKind.PAID, Params.NONE, () -> order, o -> locale);
    }

    /**
     * 출고(운송장 등록) 안내 통지(알림함 + 메일). 운송장 등록이 커밋된 <b>뒤에</b> 컨트롤러가 부른다 — 트랜잭션
     * 안에서 원격 호출을 기다리지 않고, 실패해도 출고는 되돌리지 않는다. 실패는 {@code notification_failures} 에
     * 남아 채널별로 따로 재시도된다.
     *
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
     */
    public void notifyShipped(Long orderId, String carrier, String trackingNumber) {
        Params params = new Params(carrier, trackingNumber, null, null, null);
        attemptByOrderId(orderId, NotificationKind.SHIPPED_INBOX, params);
        attemptByOrderId(orderId, NotificationKind.SHIPPED, params);
    }

    /** 배송 완료 안내 통지(알림함 + 메일). 배송완료 처리가 커밋된 뒤에 부른다 — 이유는 {@link #notifyShipped} 와 같다. */
    public void notifyDelivered(Long orderId, String carrier, String trackingNumber) {
        Params params = new Params(carrier, trackingNumber, null, null, null);
        attemptByOrderId(orderId, NotificationKind.DELIVERED_INBOX, params);
        attemptByOrderId(orderId, NotificationKind.DELIVERED, params);
    }

    /** 환불 안내 통지(관리자 전액 환불, 알림함 + 메일). 환불이 커밋된 뒤에 부른다 — 이유는 {@link #notifyShipped} 와 같다. */
    public void notifyRefunded(Long orderId, BigDecimal amount, String reason) {
        Params params = new Params(null, null, amount, reason, null);
        attemptByOrderId(orderId, NotificationKind.REFUNDED_INBOX, params);
        attemptByOrderId(orderId, NotificationKind.REFUNDED, params);
    }

    /** 환불 안내 통지(고객 클레임 취소·반품 완료, 알림함 + 메일). 사유를 주문 시점 고객 로케일로 번역해 넣는다. */
    public void notifyClaimRefunded(Long orderId, BigDecimal amount, ClaimReason reason) {
        Params params = new Params(null, null, amount, null, reason);
        attemptByOrderId(orderId, NotificationKind.REFUNDED_INBOX, params);
        attemptByOrderId(orderId, NotificationKind.REFUNDED, params);
    }

    /**
     * 클레임 반려 인앱 알림. 반려 처리가 커밋된 뒤 트랜잭션 밖에서 호출한다.
     *
     * @author leedohyun
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
     */
    public void notifyClaimRejected(Long orderId, String reason) {
        attemptByOrderId(orderId, NotificationKind.CLAIM_REJECTED, new Params(null, null, null, reason, null));
    }

    /**
     * 교환 상품 출고 인앱 알림. 교환 운송장 등록이 커밋된 뒤 트랜잭션 밖에서 호출한다.
     *
     * @author leedohyun
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
     */
    public void notifyExchangeShipped(Long orderId, String carrier, String trackingNumber) {
        attemptByOrderId(orderId, NotificationKind.EXCHANGE_SHIPPED,
                new Params(carrier, trackingNumber, null, null, null));
    }

    /**
     * 미결제 유효기간 만료 자동 취소 인앱 알림. 만료 트랜잭션이 커밋된 뒤 트랜잭션 밖에서 호출한다.
     *
     * @author leedohyun
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/order.api/issues/94">order.api#94</a>
     */
    public void notifyOrderExpired(Long orderId) {
        attemptByOrderId(orderId, NotificationKind.ORDER_EXPIRED, Params.NONE);
    }

    /**
     * 실패했던 통지를 다시 보낸다. 수신자와 본문은 지금의 주문으로 새로 만든다 — 주소와 본문(개인정보)을 실패 기록에
     * 복제하지 않기 위해서다. 첫 발송과 달리 실패를 던진다: 횟수와 간격은 {@link NotificationRetryWorker} 가 정한다.
     */
    void resend(Long orderId, NotificationKind kind, Params params) {
        deliverAndCount(kind, params, () -> orderRepository.findByIdWithItems(orderId).orElse(null),
                OrderNotificationService::orderLocale);
    }

    private void attemptByOrderId(Long orderId, NotificationKind kind, Params params) {
        // 관리자·워커 요청에서 불리므로 요청 로케일이 아니라 주문에 저장된 고객 로케일을 쓴다.
        attempt(orderId, kind, params, () -> orderRepository.findByIdWithItems(orderId).orElse(null),
                OrderNotificationService::orderLocale);
    }

    // 주문 조회나 문구 조립이 던져도 이미 끝난 결제·출고·환불을 깨면 안 된다 - 발송 오류와 똑같이 재시도로 넘긴다.
    private void attempt(Long orderId, NotificationKind kind, Params params,
            Supplier<Order> order, Function<Order, Locale> locale) {
        try {
            deliverAndCount(kind, params, order, locale);
        } catch (RuntimeException e) {
            log.warn("고객 통지 실패 - 재시도 예정 (kind={}, orderId={})", kind, orderId, e);
            try {
                failureStore.record(orderId, kind, params, e.toString());
            } catch (RuntimeException recordFailure) {
                log.error("통지 실패 기록도 저장하지 못했다 - 재시도되지 않는다 (orderId={}, kind={})",
                        orderId, kind, recordFailure);
            }
        }
    }

    private void deliverAndCount(NotificationKind kind, Params params,
            Supplier<Order> orderSupplier, Function<Order, Locale> localeOf) {
        boolean sent;
        try {
            Order order = orderSupplier.get();
            sent = order != null && deliver(order, kind, params, localeOf.apply(order));
        } catch (RuntimeException e) {
            counter(kind, "failed").increment();
            throw e;
        }
        if (sent) {
            counter(kind, "sent").increment();
        }
    }

    private Counter counter(NotificationKind kind, String outcome) {
        return Counter.builder(METRIC).description("고객 통지 발송 시도 결과")
                .tag("kind", kind.name()).tag("outcome", outcome).register(meterRegistry);
    }

    /** @return 받을 대상이 없어 보내지 않았으면 false */
    private boolean deliver(Order order, NotificationKind kind, Params params, Locale locale) {
        String idText = String.valueOf(order.getId());
        return switch (kind) {
            case PAID_INBOX -> sendInbox(order, "ORDER_PAID",
                    messages.get(locale, "notification.orderPaid.title"),
                    // 주문번호는 문자열로 넘긴다 — 숫자로 넘기면 MessageFormat 이 자릿수 구분자를 붙인다.
                    messages.get(locale, "notification.orderPaid.body", idText,
                            MoneyFormatter.format(order.getTotalPrice(), baseCurrency, locale)),
                    "order-paid:" + idText);
            case PAID -> sendMail(order, () -> buildPaidMail(order, locale));
            case SHIPPED_INBOX -> sendInbox(order, "ORDER_SHIPPED",
                    messages.get(locale, "notification.orderShipped.title"),
                    messages.get(locale, "notification.orderShipped.body", idText,
                            dashIfBlank(params.carrier()), dashIfBlank(params.trackingNumber())),
                    "order-shipped:" + idText);
            case SHIPPED -> sendMail(order, () -> buildShippedMail(order, locale, params));
            case DELIVERED_INBOX -> sendInbox(order, "ORDER_DELIVERED",
                    messages.get(locale, "notification.orderDelivered.title"),
                    messages.get(locale, "notification.orderDelivered.body", idText),
                    "order-delivered:" + idText);
            case DELIVERED -> sendMail(order, () -> buildDeliveredMail(order, locale, params));
            case REFUNDED_INBOX -> sendInbox(order, "ORDER_REFUNDED",
                    messages.get(locale, "notification.orderRefunded.title"),
                    messages.get(locale, "notification.orderRefunded.body", idText,
                            MoneyFormatter.format(params.amount(), baseCurrency, locale)),
                    refundDedupKey(order.getId(), params));
            case REFUNDED -> sendMail(order, () -> buildRefundMail(order, locale, params));
            case CLAIM_REJECTED -> sendInbox(order, "CLAIM_REJECTED",
                    messages.get(locale, "notification.claimRejected.title"),
                    messages.get(locale, "notification.claimRejected.body", idText,
                            dashIfBlank(params.reason())),
                    claimRejectedDedupKey(order.getId(), params));
            case EXCHANGE_SHIPPED -> sendInbox(order, "EXCHANGE_SHIPPED",
                    messages.get(locale, "notification.exchangeShipped.title"),
                    messages.get(locale, "notification.exchangeShipped.body", idText,
                            dashIfBlank(params.carrier()), dashIfBlank(params.trackingNumber())),
                    exchangeShippedDedupKey(order.getId(), params));
            case ORDER_EXPIRED -> sendInbox(order, "ORDER_EXPIRED",
                    messages.get(locale, "notification.orderExpired.title"),
                    messages.get(locale, "notification.orderExpired.body", idText),
                    "order-expired:" + idText);
        };
    }

    // 게스트 주문(customerId 없음)은 알림함이 없다. dedupKey 로 재시도해도 같은 알림은 한 건만 남는다.
    private boolean sendInbox(Order order, String type, String title, String body, String dedupKey) {
        if (order.getCustomerId() == null || order.getCustomerId().isBlank()) {
            return false;
        }
        return authApiClient.sendNotification(new MemberNotification(
                order.getCustomerId(),
                type,
                title,
                body,
                orderLink(order.getId()),
                dedupKey));
    }

    private static String refundDedupKey(Long orderId, Params params) {
        if (params.amount() == null) {
            return "order-refunded:" + orderId;
        }
        return "order-refunded:" + orderId + ":" + params.amount().stripTrailingZeros().toPlainString();
    }

    private static String claimRejectedDedupKey(Long orderId, Params params) {
        if (params.reason() == null || params.reason().isBlank()) {
            return "claim-rejected:" + orderId;
        }
        return "claim-rejected:" + orderId + ":" + Integer.toHexString(params.reason().trim().hashCode());
    }

    private static String exchangeShippedDedupKey(Long orderId, Params params) {
        if (params.trackingNumber() == null || params.trackingNumber().isBlank()) {
            return "exchange-shipped:" + orderId;
        }
        return "exchange-shipped:" + orderId + ":" + params.trackingNumber().trim();
    }

    private boolean sendMail(Order order, Supplier<Mail> content) {
        String to = recipient(order);
        if (to == null) {
            return false;
        }
        Mail mail = content.get();
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(mailFrom);
        message.setTo(to);
        message.setSubject(mail.subject());
        message.setText(mail.body());
        mailSender.send(message);
        return true;
    }

    private record Mail(String subject, String body) {
    }

    private Mail buildPaidMail(Order order, Locale locale) {
        String body = messages.get(locale, "email.orderPaid.body",
                order.getOrdererName(), String.valueOf(order.getId()),
                MoneyFormatter.format(order.getTotalPrice(), baseCurrency, locale), order.getShippingAddress());
        if (isGuest(order) && order.getGuestToken() != null) {
            // 비회원은 이 링크가 주문을 다시 여는 방법이다 — 창을 닫아도 주문 상태를 볼 수 있다.
            body += messages.get(locale, "email.orderPaid.guestLink",
                    GUEST_ORDER_LINK.formatted(order.getId(), order.getGuestToken()));
        }
        return new Mail(messages.get(locale, "email.orderPaid.subject", String.valueOf(order.getId())), body);
    }

    private Mail buildShippedMail(Order order, Locale locale, Params params) {
        String trackLink = trackingUrl(params.carrier(), params.trackingNumber());
        String body = messages.get(locale, "email.orderShipped.body",
                order.getOrdererName(), String.valueOf(order.getId()), params.carrier(), params.trackingNumber(),
                itemLines(order, locale), order.getShippingAddress());
        if (trackLink != null) {
            body += messages.get(locale, "email.orderShipped.trackLink", trackLink);
        }
        return new Mail(messages.get(locale, "email.orderShipped.subject", String.valueOf(order.getId())), body);
    }

    private Mail buildDeliveredMail(Order order, Locale locale, Params params) {
        return new Mail(
                messages.get(locale, "email.orderDelivered.subject", String.valueOf(order.getId())),
                messages.get(locale, "email.orderDelivered.body",
                        order.getOrdererName(), String.valueOf(order.getId()),
                        dashIfBlank(params.carrier()), dashIfBlank(params.trackingNumber()),
                        itemLines(order, locale), order.getShippingAddress()));
    }

    private Mail buildRefundMail(Order order, Locale locale, Params params) {
        String reason = params.claimReason() != null
                ? messages.get(locale, "claim.reason." + params.claimReason().name())
                : dashIfBlank(params.reason());
        return new Mail(
                messages.get(locale, "email.orderRefunded.subject", String.valueOf(order.getId())),
                messages.get(locale, "email.orderRefunded.body",
                        order.getOrdererName(), String.valueOf(order.getId()),
                        MoneyFormatter.format(params.amount(), baseCurrency, locale),
                        reason, itemLines(order, locale)));
    }

    private static String dashIfBlank(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static Locale orderLocale(Order order) {
        return LocaleConfig.toSupportedLocale(order.getCustomerLocale());
    }

    private static boolean isGuest(Order order) {
        return order.getCustomerEmail() == null || order.getCustomerEmail().isBlank();
    }

    // 회원은 계정 이메일, 비회원은 주문할 때 받은 이메일(gateway#323). 둘 다 없으면 null.
    private static String recipient(Order order) {
        String to = isGuest(order) ? order.getGuestEmail() : order.getCustomerEmail();
        return to == null || to.isBlank() ? null : to;
    }

    private String itemLines(Order order, Locale locale) {
        return order.getItems().stream()
                .map(item -> messages.get(locale, "email.itemLine",
                        item.getProductName(), String.valueOf(item.getQuantity())))
                .collect(Collectors.joining("\n"));
    }

    static String trackingUrl(String carrier, String trackingNumber) {
        if (carrier == null || trackingNumber == null) {
            return null;
        }
        String normalized = carrier.toUpperCase(Locale.ROOT);
        return TRACKING_URLS.entrySet().stream()
                .filter(e -> normalized.contains(e.getKey().toUpperCase(Locale.ROOT)))
                .map(e -> e.getValue().formatted(URLEncoder.encode(trackingNumber.trim(), StandardCharsets.UTF_8)))
                .findFirst()
                .orElse(null);
    }
}
