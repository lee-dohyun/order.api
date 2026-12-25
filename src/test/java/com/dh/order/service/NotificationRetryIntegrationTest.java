package com.dh.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.dh.order.claim.ClaimReason;
import com.dh.order.config.AuthApiClient;
import com.dh.order.domain.Order;
import com.dh.order.domain.OrderItem;
import com.dh.order.domain.OrderStatus;
import com.dh.order.repository.ChannelRepository;
import com.dh.order.repository.OrderRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 고객 통지 재시도(#80)를 실제 Postgres 로 실측한다 — 중복 발송 방지·백오프·소진은 모두 "어느 UPDATE 가 그 행을
 * 얻었는가"라서 목으로는 증명할 수 없다. 메일 서버와 auth.api 만 목이고, 시간은 행의 시각을 과거로 밀어 흘린다.
 */
// 메일 헬스체크 자동설정은 JavaMailSenderImpl 을 요구해 목으로 바꾸면 컨텍스트가 뜨지 않는다.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "management.health.mail.enabled=false")
@Testcontainers
class NotificationRetryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    @MockitoBean
    private JavaMailSender mailSender;
    @MockitoBean
    private AuthApiClient authApiClient;

    @Autowired
    private OrderNotificationService notificationService;
    @Autowired
    private NotificationRetryWorker worker;
    @Autowired
    private NotificationFailureStore store;
    @Autowired
    private BacklogMetrics backlogMetrics;
    @Autowired
    private MeterRegistry registry;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ChannelRepository channelRepository;
    @Autowired
    private JdbcTemplate jdbc;

    private Order order;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM notification_failures");
        jdbc.update("DELETE FROM inventory_compensations");
        orderRepository.deleteAll();
        order = newOrder();
    }

    private Order newOrder() {
        Order o = new Order();
        o.setChannel(channelRepository.findById(1L).orElseThrow());
        o.setCustomerId("sub-1");
        o.setCustomerEmail("a@test");
        o.setCustomerLocale("en");
        o.setOrdererName("홍길동");
        o.setOrdererPhone("010-1234-5678");
        o.setShippingAddress("서울시 강남구 테헤란로 1");
        o.setStatus(OrderStatus.PAID);
        OrderItem item = new OrderItem();
        item.setProductId(100L);
        item.setVariantId(200L);
        item.setProductName("상품");
        item.setPrice(BigDecimal.valueOf(1000));
        item.setQuantity(3);
        item.setSellerId(1L);
        item.setSellerName("포스셀렉트");
        o.addItem(item);
        o.setTotalPrice(BigDecimal.valueOf(3000));
        return orderRepository.saveAndFlush(o);
    }

    private void smtpDown() {
        willThrow(new MailSendException("smtp down")).given(mailSender).send(any(SimpleMailMessage.class));
    }

    private void smtpUp() {
        willDoNothing().given(mailSender).send(any(SimpleMailMessage.class));
    }

    private void verifyMails(int count) {
        verify(mailSender, times(count)).send(any(SimpleMailMessage.class));
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM notification_failures");
    }

    /** 다음 재시도 시각이 된 것처럼 만든다. */
    private void makeDue() {
        jdbc.update("UPDATE notification_failures SET next_retry_at = created_at");
    }

    private long secondsUntilRetry() {
        // 앱과 같은 시계(JVM 로컬 시각)로 잰다 - DB now() 는 타임존이 달라 어긋난다.
        return jdbc.queryForObject("SELECT extract(epoch FROM next_retry_at - ?::timestamp)::bigint "
                + "FROM notification_failures", Long.class, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()));
    }

    @Test
    @DisplayName("실패한 메일은 때가 되면 같은 내용으로 다시 보내고, 성공하면 다시 보내지 않는다")
    void resendsOnceThenResolves() {
        smtpDown();
        notificationService.notifyShipped(order.getId(), "CJ대한통운", "123456789");
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("attempts", 0)
                .containsEntry("kind", "SHIPPED");
        smtpUp();

        worker.sweep(); // 아직 때가 아니다.
        verifyMails(1);

        makeDue();
        worker.sweep();
        makeDue();
        worker.sweep();

        ArgumentCaptor<SimpleMailMessage> mails = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, times(2)).send(mails.capture());
        assertThat(mails.getAllValues().get(1)).as("재발송 본문은 첫 발송과 같다").isEqualTo(mails.getAllValues().get(0));
        assertThat(row()).containsEntry("status", "RESOLVED").containsEntry("attempts", 1);
        assertThat(row().get("resolved_at")).isNotNull();
    }

    @Test
    @DisplayName("환불 금액과 클레임 사유는 저장했다가 그대로 되살린다")
    void restoresRefundParams() {
        smtpDown();
        notificationService.notifyClaimRefunded(order.getId(), new BigDecimal("12000.00"), ClaimReason.DEFECTIVE);
        smtpUp();
        makeDue();
        worker.sweep();

        ArgumentCaptor<SimpleMailMessage> mails = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, times(2)).send(mails.capture());
        assertThat(mails.getAllValues().get(1).getText()).contains("12,000", "Defective or damaged item");
    }

    @Test
    @DisplayName("재시도 간격은 두 배씩 늘고 상한에서 멈추며, 횟수를 다 쓰면 EXHAUSTED 로 끝난다")
    void backsOffThenExhausts() {
        smtpDown();
        notificationService.notifyRefunded(order.getId(), BigDecimal.TEN, null);
        assertThat(secondsUntilRetry()).isCloseTo(60, within(10L));

        long[] minutes = { 2, 4, 8, 16, 32, 64, 128, 256, 360 };
        for (int i = 0; i < minutes.length; i++) {
            makeDue();
            worker.sweep();
            assertThat(row()).containsEntry("status", "PENDING").containsEntry("attempts", i + 1);
            assertThat(secondsUntilRetry()).isCloseTo(minutes[i] * 60, within(10L));
        }

        makeDue();
        worker.sweep();
        assertThat(row()).containsEntry("status", "EXHAUSTED").containsEntry("attempts", 10);
        assertThat((String) row().get("last_error")).contains("smtp down");

        makeDue();
        worker.sweep();
        verifyMails(1 + 10);
    }

    @Test
    @DisplayName("워커 둘이 동시에 돌아도 한 번만 보내고, 발송은 트랜잭션 밖에서 한다")
    void concurrentWorkersSendOnce() throws Exception {
        smtpDown();
        notificationService.notifyShipped(order.getId(), "CJ", "1");
        makeDue();

        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean inTransaction = new AtomicBoolean();
        willAnswer(call -> {
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            sending.countDown();
            release.await(30, TimeUnit.SECONDS);
            return null;
        }).given(mailSender).send(any(SimpleMailMessage.class));

        CompletableFuture<Void> first = CompletableFuture.runAsync(worker::sweep);
        try {
            assertThat(sending.await(30, TimeUnit.SECONDS)).isTrue();
            worker.sweep(); // 첫 워커가 보내는 중이다 - 여기서 집으면 발송이 한 번 더 기록된다.
        } finally {
            release.countDown();
        }
        first.get(30, TimeUnit.SECONDS);

        verifyMails(1 + 1);
        assertThat(inTransaction).isFalse();
        assertThat(row()).containsEntry("status", "RESOLVED");
    }

    @Test
    @DisplayName("행이 여러 개일 때 두 워커가 같은 행을 집지 않는다")
    void concurrentClaimsAreDisjoint() throws Exception {
        int rows = 40;
        for (int i = 0; i < rows; i++) {
            store.record(order.getId(), NotificationKind.SHIPPED, NotificationFailureStore.Params.NONE, "x");
        }
        makeDue();
        var claimed = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
        AtomicBoolean duplicated = new AtomicBoolean();
        Runnable drain = () -> {
            // 다른 쪽이 잠근 행을 건너뛰어 잠깐 비어 보일 수 있으므로 빈 결과가 아니라 총 건수로 끝낸다.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (claimed.size() < rows && System.nanoTime() < deadline) {
                store.claimNext().ifPresent(task -> {
                    if (!claimed.add(task.id())) {
                        duplicated.set(true);
                    }
                });
            }
        };
        CompletableFuture.allOf(CompletableFuture.runAsync(drain), CompletableFuture.runAsync(drain),
                CompletableFuture.runAsync(drain)).get(60, TimeUnit.SECONDS);

        assertThat(claimed).hasSize(rows);
        assertThat(duplicated).isFalse();
    }

    @Test
    @DisplayName("발송 중 죽은 시도는 임대가 끝난 뒤 이어지고, 마지막 시도였다면 소진으로 닫힌다")
    void crashedAttemptIsBounded() {
        smtpDown();
        notificationService.notifyShipped(order.getId(), "CJ", "1");
        smtpUp();
        makeDue();
        assertThat(store.claimNext()).isPresent(); // 집은 뒤 파드가 죽었다.

        worker.sweep(); // 임대가 살아 있다.
        verifyMails(1);

        jdbc.update("UPDATE notification_failures SET attempts = 10");
        makeDue();
        worker.sweep();
        verifyMails(1);
        assertThat(row()).containsEntry("status", "EXHAUSTED");
    }

    @Test
    @DisplayName("임대가 지난 뒤 늦게 온 실패는 다음 시도의 상태를 덮지 않는다")
    void lateFailureDoesNotOverwrite() {
        store.record(order.getId(), NotificationKind.SHIPPED, NotificationFailureStore.Params.NONE, "x");
        makeDue();
        var stale = store.claimNext().orElseThrow();
        makeDue();
        var current = store.claimNext().orElseThrow();

        store.markFailed(stale, "late");

        assertThat(row()).containsEntry("attempts", current.attempts()).containsEntry("last_error", "x");
        assertThat(secondsUntilRetry()).as("임대가 그대로다").isGreaterThan(500);
    }

    @Test
    @DisplayName("오래된 행과 이 기능 이전의 행은 고객에게 보내지 않는다")
    void oldRowsAreNeverSent() {
        store.record(order.getId(), NotificationKind.SHIPPED, NotificationFailureStore.Params.NONE, "x");
        jdbc.update("UPDATE notification_failures SET created_at = created_at - interval '25 hours'");
        makeDue();
        // V15 시절의 INSERT - 새 컬럼을 모른다.
        jdbc.update("INSERT INTO notification_failures (order_id, kind, created_at) VALUES (?, 'SHIPPED', now())",
                order.getId());

        worker.sweep();

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM notification_failures", String.class))
                .containsExactly("EXHAUSTED");
    }

    @Test
    @DisplayName("해석할 수 없는 행 하나가 뒤의 재시도를 막지 않는다")
    void unreadableRowDoesNotBlockQueue() {
        smtpDown();
        notificationService.notifyShipped(order.getId(), "CJ", "1");
        smtpUp();
        jdbc.update("""
                INSERT INTO notification_failures (order_id, kind, status, next_retry_at, created_at)
                SELECT order_id, 'UNKNOWN', 'PENDING', next_retry_at - interval '1 hour', created_at
                  FROM notification_failures
                """);
        makeDue();

        worker.sweep();

        verifyMails(1 + 1);
        assertThat(jdbc.queryForObject("SELECT status FROM notification_failures WHERE kind = 'UNKNOWN'", String.class))
                .isEqualTo("PENDING");
    }

    @Test
    @DisplayName("신규 인앱 알림 종류(ORDER_EXPIRED 등)도 실패 기록 후 재시도하면 RESOLVED 로 닫힌다 (order.api#94)")
    void retriesNewInboxKinds() {
        given(authApiClient.sendNotification(any())).willThrow(new IllegalStateException("auth.api down"));
        notificationService.notifyOrderExpired(order.getId());
        assertThat(row()).containsEntry("kind", "ORDER_EXPIRED").containsEntry("status", "PENDING");

        org.mockito.BDDMockito.willReturn(true).given(authApiClient).sendNotification(any());
        makeDue();
        worker.sweep();

        verify(authApiClient, times(2)).sendNotification(any());
        assertThat(row()).containsEntry("status", "RESOLVED").containsEntry("attempts", 1);
    }

    @Test
    @DisplayName("결제 완료는 실패한 쪽(알림함)만 재시도한다 — 이미 나간 메일은 다시 보내지 않는다")
    void retriesOnlyFailedChannelOfPaid() {
        given(authApiClient.sendNotification(any())).willThrow(new IllegalStateException("auth.api down"));
        notificationService.notifyPaid(order);
        assertThat(row()).containsEntry("kind", "PAID_INBOX").containsEntry("status", "PENDING");

        org.mockito.BDDMockito.willReturn(true).given(authApiClient).sendNotification(any());
        makeDue();
        worker.sweep();

        verify(authApiClient, times(2)).sendNotification(any());
        verifyMails(1);
        assertThat(row()).containsEntry("status", "RESOLVED");
    }

    @Test
    @DisplayName("그 사이 받을 주소가 없어졌으면 보내지 않고 닫는다")
    void closesWhenRecipientIsGone() {
        smtpDown();
        notificationService.notifyShipped(order.getId(), "CJ", "1");
        smtpUp();
        jdbc.update("UPDATE orders SET customer_email = NULL WHERE id = ?", order.getId());
        makeDue();

        worker.sweep();

        verifyMails(1);
        assertThat(row()).containsEntry("status", "RESOLVED");
    }

    @Test
    @DisplayName("미해결 건수 게이지는 DB 의 현재 상태를 따라간다")
    void gaugesFollowDatabase() {
        store.record(order.getId(), NotificationKind.SHIPPED, NotificationFailureStore.Params.NONE, "x");
        jdbc.update("INSERT INTO notification_failures (order_id, kind, created_at) VALUES (?, 'SHIPPED', now())",
                order.getId());
        jdbc.update("""
                INSERT INTO inventory_compensations (order_id, kind, status, touched_at, created_at)
                VALUES (?, 'REFUND', 'RESTORING', now(), now()), (?, 'PAYMENT', 'DONE', now(), now())
                """, order.getId(), order.getId());

        backlogMetrics.refresh();
        assertThat(gauge(BacklogMetrics.NOTIFICATIONS, "PENDING")).isEqualTo(1);
        assertThat(gauge(BacklogMetrics.NOTIFICATIONS, "EXHAUSTED")).isEqualTo(1);
        assertThat(gauge(BacklogMetrics.COMPENSATIONS, "RESTORING")).isEqualTo(1);
        assertThat(gauge(BacklogMetrics.COMPENSATIONS, "WATCHING")).isZero();

        jdbc.update("UPDATE notification_failures SET status = 'RESOLVED'");
        jdbc.update("UPDATE inventory_compensations SET status = 'DONE'");
        backlogMetrics.refresh();
        assertThat(gauge(BacklogMetrics.NOTIFICATIONS, "PENDING")).isZero();
        assertThat(gauge(BacklogMetrics.COMPENSATIONS, "RESTORING")).isZero();
    }

    private double gauge(String name, String status) {
        return registry.get(name).tag("status", status).gauge().value();
    }
}
