-- 관리자 행위 감사 기록 (gateway#330).
-- 보존 기간: 개인정보보호법 안전성 확보조치 기준(접속기록 1년 이상, 5만명 이상 또는 민감정보 처리 시 2년 이상)에 따라
-- 2년(24개월) 보존을 표준으로 한다.
-- 개인정보 원문(주문자/수령인 이름·전화번호·이메일·주소·검색어 등)은 summary 에 절대 저장하지 않는다.
CREATE TABLE admin_audit_logs (
    id BIGSERIAL PRIMARY KEY,
    actor_sub VARCHAR(128) NOT NULL,
    actor_roles VARCHAR(255),
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(64) NOT NULL,
    target_id VARCHAR(128),
    summary TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_admin_audit_logs_created_at ON admin_audit_logs (created_at DESC);
CREATE INDEX idx_admin_audit_logs_target ON admin_audit_logs (target_type, target_id);
CREATE INDEX idx_admin_audit_logs_actor_created ON admin_audit_logs (actor_sub, created_at DESC);
