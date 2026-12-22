package com.dh.order.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** gateway#432 - 운영 로그에 이메일·휴대폰 번호가 평문으로 남지 않게 한다. */
class PersonalDataMaskerTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "550 5.1.1 <hong.gil+a@mail.example.co.kr>: rejected | 550 5.1.1 <***@mail.example.co.kr>: rejected",
            "Key (phone_number)=(+821099998888) already exists | Key (phone_number)=(***8888) already exists",
            "수신자: 01099998888, | 수신자: ***8888,",
            "010-9999-8888 | ***8888",
            "수신자: +819012345678 | 수신자: ***5678",
    })
    void 개인정보를_가린다(String raw, String masked) {
        assertThat(PersonalDataMasker.mask(raw)).isEqualTo(masked);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "sub=3f2a0101-2345-4678-9abc-010123456789",
            "trace 4bf92f3577b34da6a3ce01012345678e",
            "com.dh.Foo@1a2b3c",
            "2026-12-22T18:21:47.765+09:00",
            "orderId=20261222010123456789",
    })
    void 추적용_식별자는_그대로_둔다(String text) {
        assertThat(PersonalDataMasker.mask(text)).isEqualTo(text);
    }

    @Test
    void null은_그대로_돌려준다() {
        assertThat(PersonalDataMasker.mask(null)).isNull();
    }
}
