package com.dh.order.controller;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.dh.order.audit.AdminAuditLogger;
import com.dh.order.config.AdminJwtVerifier;
import com.dh.order.config.AdminPrincipal;

/** 감사 기록 조회(gateway#416) - 실제 Postgres 와 실제 요청 경로(인가 포함)로 확인한다. */
@SpringBootTest
@Testcontainers
class AdminAuditLogControllerIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            "postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    private static final String URL = "/api/admin/audit-logs";

    @MockitoBean private AdminJwtVerifier verifier;
    @Autowired private WebApplicationContext context;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AdminAuditLogger auditLogger;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        jdbc.update("DELETE FROM admin_audit_logs");
        for (String role : Set.of(
                "SYSTEM_ADMIN", "PRODUCT_MANAGER", "ORDER_MANAGER", "MEMBER_MANAGER", "PARTNER")) {
            when(verifier.verify(role)).thenReturn(new AdminPrincipal("sub-" + role, role + "@x.test", Set.of(role)));
        }
    }

    private ResultActions search(String role, String query) throws Exception {
        var request = get(URL + query);
        if (role != null) {
            request.header("Authorization", "Bearer " + role);
        }
        return mvc.perform(request);
    }

    private void row(String createdAt, String actor, String action, String targetId, String summary) {
        jdbc.update("""
                INSERT INTO admin_audit_logs (actor_sub, actor_roles, action, target_type, target_id, summary, created_at)
                VALUES (?, 'ROLE', ?, 'THING', ?, ?, ?::timestamptz)""", actor, action, targetId, summary, createdAt);
    }

    @Test
    @DisplayName("SYSTEM_ADMIN 만 통과하고 그 외 역할과 무토큰은 403")
    void onlySystemAdmin() throws Exception {
        for (String role : new String[] { "PRODUCT_MANAGER", "ORDER_MANAGER", "MEMBER_MANAGER", "PARTNER", null }) {
            search(role, "").andExpect(status().isForbidden());
        }
        search("SYSTEM_ADMIN", "").andExpect(status().isOk());
    }

    @Test
    @DisplayName("방금 기록한 관리 행위가 바로 조회된다")
    void recordedActionIsVisible() throws Exception {
        auditLogger.record(new AdminPrincipal("staff-1", "s@x.test", Set.of("PRODUCT_MANAGER")),
                "THING_UPDATE", "THING", "42", "status=DONE");
        search("SYSTEM_ADMIN", "").andExpect(jsonPath("$.totalCount").value(1))
                .andExpect(jsonPath("$.items[0].actorSub").value("staff-1"))
                .andExpect(jsonPath("$.items[0].actorRoles").value("PRODUCT_MANAGER"))
                .andExpect(jsonPath("$.items[0].action").value("THING_UPDATE"))
                .andExpect(jsonPath("$.items[0].targetId").value("42"))
                .andExpect(jsonPath("$.items[0].summary").value("status=DONE"));
    }

    @Test
    @DisplayName("기간은 한국 날짜로 양끝을 포함하고 최신순이며, 행위자·행위·대상으로 거른다")
    void filters() throws Exception {
        row("2026-12-20T14:59:59Z", "a", "X", "1", "20일 23:59 KST");
        row("2026-12-20T15:00:00Z", "a", "Y", "2", "21일 00:00 KST");
        row("2026-12-21T14:59:59Z", "b", "X", "3", "21일 23:59 KST");
        row("2026-12-21T15:00:00Z", "b", "Y", "4", "22일 00:00 KST");

        search("SYSTEM_ADMIN", "?from=2026-12-21&to=2026-12-21").andExpect(jsonPath("$.items[*].targetId", contains("3", "2")));
        search("SYSTEM_ADMIN", "?actor=a").andExpect(jsonPath("$.items[*].targetId", contains("2", "1")));
        search("SYSTEM_ADMIN", "?action=X").andExpect(jsonPath("$.items[*].targetId", contains("3", "1")));
        search("SYSTEM_ADMIN", "?targetType=THING&targetId=4").andExpect(jsonPath("$.items[*].targetId", contains("4")));
        search("SYSTEM_ADMIN", "?targetType=OTHER").andExpect(jsonPath("$.totalCount").value(0));
        search("SYSTEM_ADMIN", "?from=not-a-date").andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("페이지 크기는 100을 넘지 못하고 범위를 벗어난 값도 오류가 나지 않는다")
    void pagingIsBounded() throws Exception {
        jdbc.update("""
                INSERT INTO admin_audit_logs (actor_sub, action, target_type)
                SELECT 'a', 'X', 'THING' FROM generate_series(1, 105)""");
        search("SYSTEM_ADMIN", "?size=5000").andExpect(jsonPath("$.items", hasSize(100)))
                .andExpect(jsonPath("$.size").value(100)).andExpect(jsonPath("$.totalCount").value(105));
        search("SYSTEM_ADMIN", "?size=100&page=1").andExpect(jsonPath("$.items", hasSize(5)));
        search("SYSTEM_ADMIN", "?size=0&page=-1").andExpect(jsonPath("$.items", hasSize(1)));
        search("SYSTEM_ADMIN", "?page=2147483647").andExpect(status().isOk());
    }

    @Test
    @DisplayName("이메일과 휴대전화 번호는 가리고 주문번호·날짜 같은 숫자는 그대로 둔다")
    void masksPersonalData() throws Exception {
        row("2026-12-21T00:00:00Z", "ops@posselect.com", "X", "019b4000-0000-7000-8000-000000000001",
                "reason=hong@example.com 010-1234-5678 01098765432, orderId=20261221000123, from=2026-12-21");
        search("SYSTEM_ADMIN", "")
                .andExpect(content().string(not(containsString("@"))))
                .andExpect(jsonPath("$.items[0].targetId").value("019b4000-0000-7000-8000-000000000001"))
                .andExpect(jsonPath("$.items[0].summary").value(
                        "reason=(이메일 가림) 010-****-5678 010-****-5432, orderId=20261221000123, from=2026-12-21"));
    }

    @Test
    @DisplayName("삭제 요청은 받지 않는다")
    void appendOnly() throws Exception {
        mvc.perform(delete(URL).header("Authorization", "Bearer SYSTEM_ADMIN")).andExpect(status().is4xxClientError());
    }
}
