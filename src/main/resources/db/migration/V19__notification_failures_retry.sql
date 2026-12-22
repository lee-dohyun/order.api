-- 고객 통지 실패의 자동 재시도(order.api#80). V15 는 "미발송 기록"일 뿐이라 일시적인 SMTP 오류로 실패한
-- 메일도 사람이 볼 때까지 방치됐다. 이제 이 테이블이 재시도 큐를 겸한다.
--
-- status
--   PENDING   : 재시도 대기. next_retry_at 이 지나면 워커가 집는다.
--   RESOLVED  : 재시도로 보냈거나, 받을 대상이 없어져 더 할 일이 없다.
--   EXHAUSTED : 상한을 넘겨 자동으로는 더 보내지 않는다. 운영자가 판단한다.
-- 기본값이 EXHAUSTED 인 이유: 이 버전 이전에 남은 행(과 배포가 겹치는 동안 옛 파드가 넣는 행)은 본문을
-- 다시 만들 값(params)이 없고, 오래된 안내가 고객에게 한꺼번에 나가면 안 된다. 새 코드는 항상 PENDING 을 명시한다.
ALTER TABLE notification_failures
    ADD COLUMN status        VARCHAR(20) NOT NULL DEFAULT 'EXHAUSTED',
    ADD COLUMN attempts      INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN next_retry_at TIMESTAMP(6),
    -- 주문에서 다시 읽을 수 없는 본문 값(운송장, 환불 금액·사유)의 JSON. 수신자 주소는 여전히 넣지 않는다.
    ADD COLUMN params        TEXT,
    ADD COLUMN resolved_at   TIMESTAMP(6),
    ADD CONSTRAINT notification_failures_status_check
        CHECK (status IN ('PENDING', 'RESOLVED', 'EXHAUSTED')),
    -- 재시도 시각이 없는 PENDING 은 아무도 집지 못한 채 남는다.
    ADD CONSTRAINT notification_failures_pending_due_check
        CHECK (status <> 'PENDING' OR next_retry_at IS NOT NULL);

-- 워커와 메트릭은 미해결 행만 본다. RESOLVED 는 계속 쌓이므로 인덱스에서 뺀다.
CREATE INDEX idx_notification_failures_open
    ON notification_failures (status, next_retry_at)
    WHERE status <> 'RESOLVED';
