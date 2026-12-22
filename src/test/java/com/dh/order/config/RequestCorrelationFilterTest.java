package com.dh.order.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestCorrelationFilterTest {

    private final RequestCorrelationFilter filter = new RequestCorrelationFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 전달된_상관ID와_사용자ID를_MDC에_채우고_종료후_외부_OTel_키는_유지한다() throws Exception {
        MDC.put("trace_id", "0123456789abcdef0123456789abcdef");

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/orders");
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "gw-req-order-01");
        request.addHeader(RequestCorrelationFilter.USER_ID_HEADER, "sub-member-300");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> seenRequestId = new AtomicReference<>();
        AtomicReference<String> seenUserId = new AtomicReference<>();
        AtomicReference<String> seenTraceId = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            seenRequestId.set(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID));
            seenUserId.set(MDC.get(RequestCorrelationFilter.MDC_USER_ID));
            seenTraceId.set(MDC.get("trace_id"));
        });

        assertThat(seenRequestId.get()).isEqualTo("gw-req-order-01");
        assertThat(seenUserId.get()).isEqualTo("sub-member-300");
        assertThat(seenTraceId.get()).isEqualTo("0123456789abcdef0123456789abcdef");
        assertThat(response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER)).isEqualTo("gw-req-order-01");
        assertThat(request.getAttribute(RequestCorrelationFilter.MDC_REQUEST_ID)).isEqualTo("gw-req-order-01");

        assertThat(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_USER_ID)).isNull();
        assertThat(MDC.get("trace_id")).isEqualTo("0123456789abcdef0123456789abcdef");
    }

    @Test
    void 요청ID가_없거나_형식이_잘못되면_새_UUID를_발급한다() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/orders");
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "bad\r\nid");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> seenRequestId = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> seenRequestId.set(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)));

        assertThat(seenRequestId.get()).matches("^[0-9a-f-]{36}$");
        assertThat(response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER)).isEqualTo(seenRequestId.get());
    }

    @Test
    void 다운스트림_예외가_발생해도_MDC를_반드시_정리한다() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/orders");
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "req-err-order");
        request.addHeader(RequestCorrelationFilter.USER_ID_HEADER, "sub-err-order");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_USER_ID)).isNull();
    }

    @Test
    void 아웃바운드_HTTP_요청에_MDC_requestId를_전파한다() {
        MDC.put(RequestCorrelationFilter.MDC_REQUEST_ID, "req-s2s-999");
        HttpRequest req = RequestCorrelationFilter.withCorrelationHeader(
                HttpRequest.newBuilder(URI.create("http://localhost:8080/internal/test"))).build();
        assertThat(req.headers().firstValue(RequestCorrelationFilter.REQUEST_ID_HEADER)).contains("req-s2s-999");
    }
}
