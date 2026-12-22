package com.dh.order.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.dh.order.domain.Order;
import com.dh.order.domain.OrderStatus;

/**
 * 관리자 주문 검색(gateway#329) 및 V20 pg_trgm GIN 인덱스(order.api#79) 통합 테스트.
 * Criteria 의 replace()·like·null 컬럼 처리, 페이징 건수, GIN 트라이그램 인덱스 존재 및 실행 계획은
 * 실제 Postgres 에서만 의미가 있어 Testcontainers 통합 테스트로 고정한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AdminOrderSearchIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withStartupTimeout(Duration.ofMinutes(3));

    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 10, 1, 0, 0);
    private static final PageRequest ALL = PageRequest.of(0, 50, Sort.by(Sort.Order.desc("createdAt")));

    private long kimId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM order_items");
        jdbcTemplate.update("DELETE FROM orders");
        kimId = insert("PAID", "김철수", "010-1234-5678", "kim@example.com", null, BASE.minusDays(1));
        insert("SHIPPED", "이영희", "01098765432", null, "guest_lee@example.com", BASE.minusDays(2));
        insert("REFUNDED", "박민수", "010-5555-0000", "park@example.com", null, BASE.minusDays(10));
        insert("PAID", "100%_할인", "010-0000-1111", "promo@example.com", null, BASE.minusDays(3));
    }

    @Test
    @DisplayName("조건이 없으면 전부, 최신순")
    void noFilter() {
        var page = orderRepository.findAll(new AdminOrderSearch(null, null, null, null).toSpecification(), ALL);

        assertThat(page.getTotalElements()).isEqualTo(4);
        assertThat(page.getContent()).extracting(Order::getOrdererName)
                .containsExactly("김철수", "이영희", "100%_할인", "박민수");
    }

    @Test
    @DisplayName("상태와 기간(하한 포함·상한 제외)으로 거른다")
    void statusAndPeriod() {
        assertThat(names(new AdminOrderSearch(OrderStatus.PAID, null, null, null)))
                .containsExactly("김철수", "100%_할인");
        assertThat(names(new AdminOrderSearch(null, BASE.minusDays(3), BASE.minusDays(1), null)))
                .containsExactly("이영희", "100%_할인");
    }

    @Test
    @DisplayName("연락처는 하이픈 유무와 상관없이 숫자로 찾는다")
    void phoneDigits() {
        assertThat(names(new AdminOrderSearch(null, null, null, "1234-5678"))).containsExactly("김철수");
        assertThat(names(new AdminOrderSearch(null, null, null, "9876-5432"))).containsExactly("이영희");
    }

    @Test
    @DisplayName("이름·회원 이메일·비회원 연락 이메일을 대소문자 없이 부분 일치로 찾는다")
    void nameAndEmails() {
        assertThat(names(new AdminOrderSearch(null, null, null, "철수"))).containsExactly("김철수");
        assertThat(names(new AdminOrderSearch(null, null, null, "PARK@"))).containsExactly("박민수");
        assertThat(names(new AdminOrderSearch(null, null, null, "guest_lee"))).containsExactly("이영희");
    }

    @Test
    @DisplayName("주문번호는 정확히 일치한다(# 를 붙여도 된다)")
    void orderId() {
        assertThat(names(new AdminOrderSearch(null, null, null, "#" + kimId))).contains("김철수");
        assertThat(orderRepository.findAll(new AdminOrderSearch(null, null, null, String.valueOf(kimId))
                .toSpecification(), ALL).getContent()).extracting(Order::getId).contains(kimId);
    }

    @Test
    @DisplayName("% 와 _ 는 와일드카드가 아니라 글자로 찾는다")
    void likeWildcardsAreEscaped() {
        assertThat(names(new AdminOrderSearch(null, null, null, "0%_"))).containsExactly("100%_할인");
        assertThat(names(new AdminOrderSearch(null, null, null, "_"))).containsExactly("이영희", "100%_할인");
    }

    @Test
    @DisplayName("페이지 단위로 자르고 전체 건수를 준다")
    void pages() {
        var spec = new AdminOrderSearch(null, null, null, null).toSpecification();
        var first = orderRepository.findAll(spec, PageRequest.of(0, 3, Sort.by(Sort.Order.desc("createdAt"))));
        var second = orderRepository.findAll(spec, PageRequest.of(1, 3, Sort.by(Sort.Order.desc("createdAt"))));

        assertThat(first.getContent()).hasSize(3);
        assertThat(first.getTotalElements()).isEqualTo(4);
        assertThat(first.getTotalPages()).isEqualTo(2);
        assertThat(second.getContent()).extracting(Order::getOrdererName).containsExactly("박민수");
    }

    @Test
    @DisplayName("빈 문자열·공백 키워드는 조건 없음과 동일하게 전체를 반환한다")
    void blankKeywordReturnsAll() {
        assertThat(names(new AdminOrderSearch(null, null, null, "")))
                .containsExactly("김철수", "이영희", "100%_할인", "박민수");
        assertThat(names(new AdminOrderSearch(null, null, null, "   ")))
                .containsExactly("김철수", "이영희", "100%_할인", "박민수");
    }

    @Test
    @DisplayName("영문 대소문자가 섞인 주문자 이름·이메일·비회원 이메일도 대소문자 없이 부분 일치한다")
    void caseInsensitivePartialMatchAcrossAllKeywordColumns() {
        insert("PAID", "HongGilDong", "010-2222-3333", "MixedCase@Example.COM", "GuestUser@Example.COM",
                BASE.minusHours(1));

        assertThat(names(new AdminOrderSearch(null, null, null, "gildong"))).containsExactly("HongGilDong");
        assertThat(names(new AdminOrderSearch(null, null, null, "MIXEDCASE"))).containsExactly("HongGilDong");
        assertThat(names(new AdminOrderSearch(null, null, null, "guestuser@"))).containsExactly("HongGilDong");
    }

    @Test
    @DisplayName("V20 마이그레이션으로 pg_trgm 확장과 관리자 검색 GIN 인덱스가 생성돼 있다")
    void pgTrgmExtensionAndGinIndexesExist() {
        Integer extCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_extension WHERE extname = 'pg_trgm'", Integer.class);
        assertThat(extCount).isEqualTo(1);

        List<String> ginIndexes = jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes "
                        + "WHERE schemaname = 'public' AND tablename = 'orders' "
                        + "AND indexdef LIKE '%USING gin%' AND indexdef LIKE '%gin_trgm_ops%' "
                        + "ORDER BY indexname",
                String.class);

        assertThat(ginIndexes).containsExactly(
                "idx_orders_customer_email_trgm",
                "idx_orders_guest_email_trgm",
                "idx_orders_orderer_name_trgm",
                "idx_orders_orderer_phone_digits_trgm");
    }

    @Test
    @DisplayName("키워드·연락처 검색 쿼리가 V20 pg_trgm GIN 인덱스를 실행 계획에 채택한다")
    void keywordAndPhoneQueriesUseTrigramGinIndexes() {
        // 테스트 테이블 행 수가 적어 기본값으로는 Seq Scan 이 더 싸므로, 인덱스 매칭 가능성만 분리 검증한다.
        String textPlan = explainWithoutSeqScan(
                "SELECT id FROM orders "
                        + "WHERE lower(orderer_name) LIKE '%홍길동%' ESCAPE '\\' "
                        + "OR lower(customer_email) LIKE '%홍길동%' ESCAPE '\\' "
                        + "OR lower(guest_email) LIKE '%홍길동%' ESCAPE '\\'");
        assertThat(textPlan)
                .contains("idx_orders_orderer_name_trgm")
                .contains("idx_orders_customer_email_trgm")
                .contains("idx_orders_guest_email_trgm");

        String phonePlan = explainWithoutSeqScan(
                "SELECT id FROM orders "
                        + "WHERE lower(orderer_name) LIKE '%1234-5678%' ESCAPE '\\' "
                        + "OR lower(customer_email) LIKE '%1234-5678%' ESCAPE '\\' "
                        + "OR lower(guest_email) LIKE '%1234-5678%' ESCAPE '\\' "
                        + "OR replace(replace(orderer_phone, '-', ''), ' ', '') LIKE '%12345678%' ESCAPE ''");
        assertThat(phonePlan)
                .contains("idx_orders_orderer_name_trgm")
                .contains("idx_orders_customer_email_trgm")
                .contains("idx_orders_guest_email_trgm")
                .contains("idx_orders_orderer_phone_digits_trgm");
    }

    private String explainWithoutSeqScan(String sql) {
        return jdbcTemplate.execute((Connection connection) -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET enable_seqscan = off");
                try (var rs = statement.executeQuery("EXPLAIN " + sql)) {
                    StringBuilder lines = new StringBuilder();
                    while (rs.next()) {
                        lines.append(rs.getString(1)).append('\n');
                    }
                    return lines.toString();
                } finally {
                    statement.execute("RESET enable_seqscan");
                }
            }
        });
    }

    private List<String> names(AdminOrderSearch search) {
        return orderRepository.findAll(search.toSpecification(), ALL).getContent().stream()
                .map(Order::getOrdererName).toList();
    }

    private long insert(String status, String name, String phone, String email, String guestEmail,
            LocalDateTime createdAt) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO orders (status, total_price, created_at, channel_id, customer_email, guest_email, "
                        + "orderer_name, orderer_phone, shipping_address, recipient_name, recipient_phone) "
                        + "VALUES (?, 1000, ?, 1, ?, ?, ?, ?, '주소', '수령인', '01000000000') RETURNING id",
                Long.class, status, createdAt, email, guestEmail, name, phone);
    }
}
