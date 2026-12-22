package com.dh.order.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(
        classes = StructuredLoggingConfigTest.MinimalConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@ExtendWith(OutputCaptureExtension.class)
class StructuredLoggingConfigTest {

    @Configuration
    static class MinimalConfig {
    }

    private static final Logger logger = LoggerFactory.getLogger(StructuredLoggingConfigTest.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void 구조화_JSON_로깅이_필수_필드와_MDC_상관ID를_포함해_출력한다(CapturedOutput output) throws Exception {
        MDC.put("trace_id", "abcdef0123456789abcdef0123456789");
        MDC.put("span_id", "0123456789abcdef");
        MDC.put("requestId", "req-order-001");
        MDC.put("userId", "user-sub-order");
        try {
            logger.info("order-structured-logging-sentinel");
        } finally {
            MDC.clear();
        }

        String line = output.getOut().lines()
                .filter(l -> l.contains("order-structured-logging-sentinel"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("JSON log line not found in stdout:\n" + output.getOut()));

        Map<String, Object> parsed = objectMapper.readValue(line, new TypeReference<>() {});
        assertThat(parsed)
                .containsEntry("level", "INFO")
                .containsEntry("service", "order.api")
                .containsEntry("message", "order-structured-logging-sentinel")
                .containsEntry("traceId", "abcdef0123456789abcdef0123456789")
                .containsEntry("spanId", "0123456789abcdef")
                .containsEntry("requestId", "req-order-001")
                .containsEntry("userId", "user-sub-order")
                .containsKey("timestamp");
    }

    @Test
    void 예외_메시지의_이메일과_전화번호는_가리고_추적_필드는_유지한다(CapturedOutput output) throws Exception {
        MDC.put("trace_id", "abcdef0123456789abcdef0123456789");
        MDC.put("requestId", "req-pii-001");
        MDC.put("userId", "3f2a0101-2345-4678-9abc-010123456789");
        try {
            logger.error("pii-sentinel to=hong@example.com",
                    new IllegalStateException("outer", new RuntimeException("<hong@example.com> +821099998888")));
        } finally {
            MDC.clear();
        }

        String line = output.getOut().lines()
                .filter(l -> l.contains("pii-sentinel"))
                .findFirst()
                .orElseThrow();
        assertThat(line).doesNotContain("hong", "99998888");

        Map<String, Object> parsed = objectMapper.readValue(line, new TypeReference<>() {});
        assertThat(parsed)
                .containsEntry("message", "pii-sentinel to=***@example.com")
                .containsEntry("traceId", "abcdef0123456789abcdef0123456789")
                .containsEntry("requestId", "req-pii-001")
                .containsEntry("userId", "3f2a0101-2345-4678-9abc-010123456789");
        assertThat((String) parsed.get("stack_trace")).contains("<***@example.com> ***8888", "IllegalStateException");
    }
}
