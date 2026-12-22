package com.dh.order.controller;

import java.time.LocalDate;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.dh.order.audit.AdminAuditLogQueryService;
import com.dh.order.audit.AdminAuditLogQueryService.Filter;
import com.dh.order.audit.AdminAuditLogQueryService.Result;
import com.dh.order.config.AdminJwtVerifier;
import com.dh.order.config.AdminPrincipal;

/**
 * 감사 기록 조회(gateway#416). SYSTEM_ADMIN 만 볼 수 있다 - 이 저장소에는 관리자 인터셉터가 없어 여기서 직접
 * 검사한다. ORDER_MANAGER 도 거부한다: 자기 행위 기록을 스스로 열람하면 감시 대상과 감시자가 같아진다.
 */
@RestController
@RequestMapping("/api/admin/audit-logs")
public class AdminAuditLogController {

    private final AdminAuditLogQueryService service;
    private final AdminJwtVerifier adminJwtVerifier;

    public AdminAuditLogController(AdminAuditLogQueryService service, AdminJwtVerifier adminJwtVerifier) {
        this.service = service;
        this.adminJwtVerifier = adminJwtVerifier;
    }

    @GetMapping
    public ResponseEntity<Result> search(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        String token = authHeader != null && authHeader.startsWith("Bearer ")
                ? authHeader.substring("Bearer ".length())
                : null;
        AdminPrincipal admin = adminJwtVerifier.verify(token);
        if (admin == null || !admin.hasAnyRole(AdminPrincipal.SYSTEM_ADMIN)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(
                service.search(new Filter(from, to, actor, action, targetType, targetId), page, size));
    }
}
