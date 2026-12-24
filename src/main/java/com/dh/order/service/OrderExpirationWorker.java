package com.dh.order.service;

import java.time.Duration;
import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 미결제 주문 만료 워커(order.api#91). 주기적으로 {@link OrderExpirationService#expireBatch} 를
 * 남은 만료 건이 묶음 크기보다 작아질 때까지 반복 호출한다.
 */
@Component
public class OrderExpirationWorker {

    private static final Logger log = LoggerFactory.getLogger(OrderExpirationWorker.class);

    private final OrderExpirationService expirationService;
    private final Duration unpaidExpiration;
    private final int batchSize;

    public OrderExpirationWorker(
            OrderExpirationService expirationService,
            @Value("${app.order.unpaid-expiration-minutes:30}") long unpaidExpirationMinutes,
            @Value("${app.order.expiration-batch-size:100}") int batchSize) {
        this.expirationService = expirationService;
        this.unpaidExpiration = Duration.ofMinutes(unpaidExpirationMinutes);
        this.batchSize = batchSize;
    }

    @Scheduled(
            fixedDelayString = "${app.order.expiration-sweep-interval-ms:60000}",
            initialDelayString = "${app.order.expiration-sweep-initial-delay-ms:60000}")
    public void sweep() {
        int total = 0;
        try {
            while (true) {
                int expired = expirationService.expireBatch(LocalDateTime.now(), unpaidExpiration, batchSize);
                total += expired;
                if (expired < batchSize) {
                    break;
                }
            }
            if (total > 0) {
                log.info("미결제 유효기간이 지난 주문 {}건을 만료 처리했다", total);
            }
        } catch (RuntimeException e) {
            log.error("미결제 주문 만료 처리 실패 - 다음 주기에 다시 본다", e);
        }
    }
}
