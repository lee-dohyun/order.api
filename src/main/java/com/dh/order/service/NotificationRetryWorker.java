package com.dh.order.service;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.dh.order.service.NotificationFailureStore.Task;

/**
 * 실패한 고객 통지를 다시 보낸다. 발송(SMTP·HTTP)은 트랜잭션 밖이다: 집기 커밋 → 발송 → 결과 커밋.
 *
 * <p>메일은 적어도 한 번(at-least-once)이다. 메일 서버가 받은 직후 결과 커밋 전에 파드가 죽으면 임대가 끝난
 * 뒤 한 번 더 나간다 — SMTP 에는 멱등성 키가 없어 이 창은 없앨 수 없고, 안내가 빠지는 쪽보다 낫다고 본다.
 *
 * @author leedohyun
 * @since 2026-12-22
 * @see <a href="https://github.com/lee-dohyun/order.api/issues/80">order.api#80</a>
 */
@Component
public class NotificationRetryWorker {

    private static final Logger log = LoggerFactory.getLogger(NotificationRetryWorker.class);

    private final NotificationFailureStore store;
    private final OrderNotificationService notificationService;
    private final int batchSize;

    public NotificationRetryWorker(
            NotificationFailureStore store,
            OrderNotificationService notificationService,
            @Value("${app.notification-retry.batch-size:20}") int batchSize) {
        this.store = store;
        this.notificationService = notificationService;
        this.batchSize = batchSize;
    }

    /** 한 번에 하나씩 집는다 — 묶음으로 집으면 뒤쪽 행이 앞 행의 발송을 기다리다 임대가 끝날 수 있다. */
    @Scheduled(
            fixedDelayString = "${app.notification-retry.poll-interval:60s}",
            initialDelayString = "${app.notification-retry.initial-delay:30s}")
    public void sweep() {
        try {
            int overdue = store.exhaustOverdue();
            if (overdue > 0) {
                log.error("고객 통지 {}건을 보내지 못한 채 재시도를 끝냈다 - notification_failures 확인 필요", overdue);
            }
            for (int i = 0; i < batchSize; i++) {
                Optional<Task> task = store.claimNext();
                if (task.isEmpty()) {
                    return;
                }
                process(task.get());
            }
        } catch (RuntimeException e) {
            log.error("통지 재시도 처리 실패 - 다음 주기에 다시 본다", e);
        }
    }

    private void process(Task task) {
        try {
            notificationService.resend(
                    task.orderId(), NotificationKind.valueOf(task.kind()), store.parseParams(task.params()));
        } catch (RuntimeException e) {
            if (store.markFailed(task, e.toString())) {
                log.error("고객 통지 재시도 소진 - 더 보내지 않는다 (id={}, orderId={}, kind={}, 재시도 {}회)",
                        task.id(), task.orderId(), task.kind(), task.attempts(), e);
            } else {
                log.warn("고객 통지 재시도 실패 (id={}, orderId={}, kind={}, 재시도 {}회째)",
                        task.id(), task.orderId(), task.kind(), task.attempts(), e);
            }
            return;
        }
        // 발송의 try 밖이다 — 이미 나간 메일을 "실패"로 적으면 다음 주기에 또 보낸다.
        store.markResolved(task.id());
        log.info("고객 통지 재시도 완료 (id={}, orderId={}, kind={}, 재시도 {}회째)",
                task.id(), task.orderId(), task.kind(), task.attempts());
    }
}
