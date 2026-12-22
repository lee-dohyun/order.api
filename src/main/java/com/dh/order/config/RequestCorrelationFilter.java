package com.dh.order.config;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 게이트웨이가 발급·전파한 {@code X-Request-Id}와 인증된 {@code X-User-Id}(Keycloak sub)를
 * SLF4J MDC({@code requestId}, {@code userId})에 바인딩하고 응답 헤더로 {@code X-Request-Id}를
 * 반사한다(posselect-shell#20).
 *
 * <p>OTel javaagent가 관리하는 {@code trace_id}/{@code span_id} MDC 키를 지우지 않도록
 * {@code MDC.clear()} 대신 자신이 기록한 키만 {@code finally}에서 원복/제거한다.
 */
@Component
public class RequestCorrelationFilter extends OncePerRequestFilter implements Ordered {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String USER_ID_HEADER = "X-User-Id";
    public static final String MDC_REQUEST_ID = "requestId";
    public static final String MDC_USER_ID = "userId";

    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final int MAX_USER_ID_LENGTH = 128;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String requestId = resolveRequestId(request.getHeader(REQUEST_ID_HEADER));
        String userId = sanitizeUserId(request.getHeader(USER_ID_HEADER));

        request.setAttribute(MDC_REQUEST_ID, requestId);
        response.setHeader(REQUEST_ID_HEADER, requestId);

        String prevRequestId = MDC.get(MDC_REQUEST_ID);
        String prevUserId = MDC.get(MDC_USER_ID);
        MDC.put(MDC_REQUEST_ID, requestId);
        if (userId != null) {
            MDC.put(MDC_USER_ID, userId);
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            restoreMdc(MDC_REQUEST_ID, prevRequestId);
            restoreMdc(MDC_USER_ID, prevUserId);
        }
    }

    /** 서비스 간 내부 HTTP 호출에 현재 요청의 {@code X-Request-Id}를 전파한다. */
    public static HttpRequest.Builder withCorrelationHeader(HttpRequest.Builder builder) {
        String requestId = MDC.get(MDC_REQUEST_ID);
        if (requestId != null && !requestId.isBlank()) {
            builder.header(REQUEST_ID_HEADER, requestId);
        }
        return builder;
    }

    static String resolveRequestId(String incoming) {
        if (incoming != null) {
            String trimmed = incoming.trim();
            if (SAFE_REQUEST_ID.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString();
    }

    static String sanitizeUserId(String incoming) {
        if (incoming == null) {
            return null;
        }
        String trimmed = incoming.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_USER_ID_LENGTH) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return null;
            }
        }
        return trimmed;
    }

    private static void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
