package com.dh.order.config;

import java.util.regex.Pattern;

import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * 운영 JSON 로그의 {@code message}·{@code stack_trace} 에 든 이메일과 휴대폰 번호를 가린다(gateway#432).
 *
 * <p>호출부가 안 찍어도 예외 메시지로 새어 나온다 — SMTP 거절 응답에는 수신 주소가, 유니크 제약 위반에는
 * {@code Key (phone_number)=(...)} 가 들어 있고 Tomcat·Hibernate 도 그 예외를 찍는다. 이름은 패턴으로
 * 찾을 수 없으므로 <b>이름은 애초에 로그에 넘기지 말 것.</b>
 *
 * <p>{@code application.yml} 의 {@code logging.structured.json.customizer} 가 이 클래스를 등록한다.
 * requestId·traceId·userId 같은 추적 필드는 건드리지 않는다. auth.api·product.api·order.api 에 같은 파일이 있다.
 */
public class PersonalDataMasker implements StructuredLoggingJsonMembersCustomizer<Object> {

    private static final Pattern EMAIL = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]++@([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+)");
    /** 국내 휴대폰 번호와 E.164 국제형(+국가번호). 앞뒤가 영숫자·하이픈이면 UUID 나 주문 번호의 일부일 수 있어 제외한다. */
    private static final Pattern MOBILE = Pattern.compile(
            "(?<![A-Za-z0-9-])(?:(?:\\+82[- ]?|0)1[016789][- ]?\\d{3,4}[- ]?|\\+[1-9]\\d{3,10})(\\d{4})(?![A-Za-z0-9-])");

    @Override
    public void customize(JsonWriter.Members<Object> members) {
        members.applyingValueProcessor(JsonWriter.ValueProcessor.of(String.class, PersonalDataMasker::mask)
                .whenHasPath(path -> "message".equals(path.name()) || "stack_trace".equals(path.name())));
    }

    /** 이메일은 도메인만, 휴대폰 번호는 뒤 4자리만 남긴다. */
    public static String mask(String text) {
        if (text == null) {
            return null;
        }
        return MOBILE.matcher(EMAIL.matcher(text).replaceAll("***@$1")).replaceAll("***$1");
    }
}
