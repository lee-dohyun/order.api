package com.dh.order.audit;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.criteria.Predicate;

/**
 * 감사 기록 조회(gateway#416). 감사 기록은 추가만 되므로 수정·삭제 기능을 두지 않는다.
 *
 * <p>auth.api·product.api·order.api 의 같은 이름 클래스는 요청·응답 규격이 같아야 한다 - admin.front 가
 * 한 화면에서 세 곳을 같은 방식으로 읽는다.
 */
@Service
public class AdminAuditLogQueryService {

    static final int MAX_SIZE = 100;
    private static final int MAX_PAGE = 100_000;
    /** 화면의 날짜는 한국 날짜다. 파드는 UTC 라 명시하지 않으면 하루 경계가 9시간 밀린다. */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+\\.)+[A-Za-z]{2,}");
    private static final Pattern MOBILE =
            Pattern.compile("(?<![\\w-])(01[016789])[- .]?\\d{3,4}[- .]?(\\d{4})(?![\\w-])");

    private final AdminAuditLogRepository repository;

    public AdminAuditLogQueryService(AdminAuditLogRepository repository) {
        this.repository = repository;
    }

    /** 조회 조건. 빈 값은 그 조건을 걸지 않는다. 날짜는 한국 날짜이고 양끝을 포함한다. */
    public record Filter(
            LocalDate from, LocalDate to, String actor, String action, String targetType, String targetId) {
    }

    public record Entry(
            Long id, Instant createdAt, String actorSub, String actorRoles,
            String action, String targetType, String targetId, String summary) {
    }

    public record Result(List<Entry> items, long totalCount, int page, int size) {
    }

    @Transactional(readOnly = true)
    public Result search(Filter filter, int page, int size) {
        PageRequest pageable = PageRequest.of(Math.clamp(page, 0, MAX_PAGE), Math.clamp(size, 1, MAX_SIZE),
                Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        Page<AdminAuditLog> found = repository.findAll(matching(filter), pageable);
        return new Result(found.getContent().stream().map(AdminAuditLogQueryService::toEntry).toList(),
                found.getTotalElements(), pageable.getPageNumber(), pageable.getPageSize());
    }

    private static Specification<AdminAuditLog> matching(Filter f) {
        return (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            if (f.from() != null) {
                where.add(cb.greaterThanOrEqualTo(root.get("createdAt"), f.from().atStartOfDay(KST).toInstant()));
            }
            if (f.to() != null) {
                where.add(cb.lessThan(root.get("createdAt"), f.to().plusDays(1).atStartOfDay(KST).toInstant()));
            }
            addEquals(where, cb, root.get("actorSub"), f.actor());
            addEquals(where, cb, root.get("action"), f.action());
            addEquals(where, cb, root.get("targetType"), f.targetType());
            addEquals(where, cb, root.get("targetId"), f.targetId());
            return cb.and(where.toArray(Predicate[]::new));
        };
    }

    private static void addEquals(List<Predicate> where, jakarta.persistence.criteria.CriteriaBuilder cb,
            jakarta.persistence.criteria.Path<String> column, String value) {
        if (value != null && !value.isBlank()) {
            where.add(cb.equal(column, value.trim()));
        }
    }

    private static Entry toEntry(AdminAuditLog log) {
        return new Entry(log.getId(), log.getCreatedAt(), mask(log.getActorSub()), log.getActorRoles(),
                log.getAction(), log.getTargetType(), mask(log.getTargetId()), mask(log.getSummary()));
    }

    /**
     * 이메일과 휴대전화 번호를 가린다. 기록하는 쪽이 원문을 남기지 않는 것이 원칙이지만, 직원이 직접 적은
     * 사유나 sub 가 없는 토큰의 이메일 대체값처럼 섞여 들어올 수 있는 자리가 있다.
     */
    static String mask(String value) {
        if (value == null) {
            return null;
        }
        String masked = EMAIL.matcher(value).replaceAll("(이메일 가림)");
        return MOBILE.matcher(masked).replaceAll("$1-****-$2");
    }
}
