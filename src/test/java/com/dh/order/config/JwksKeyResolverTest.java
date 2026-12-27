package com.dh.order.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;

/**
 * gateway#443 (product.api#78 패턴 전파) - 모르는 kid 가 올 때마다 JWKS 를 다시 받으면
 * 임의 kid 를 박은 토큰으로 Keycloak 을 두드리게 할 수 있다. 재조회는 최소 간격을 둔다.
 */
class JwksKeyResolverTest {

    private final AtomicInteger fetches = new AtomicInteger();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-24T00:00:00Z"));

    private JwksKeyResolver resolver(JWKSet set) {
        return new JwksKeyResolver(() -> {
            fetches.incrementAndGet();
            return set;
        }, Duration.ofSeconds(30), now::get);
    }

    private static RSAKey key(String kid) throws Exception {
        return new RSAKeyGenerator(2048).keyID(kid).generate().toPublicJWK();
    }

    @Test
    void knownKidIsServedFromCacheWithoutRefetch() throws Exception {
        JwksKeyResolver r = resolver(new JWKSet(key("a")));

        assertThat(r.resolve("a")).isNotNull();
        assertThat(r.resolve("a")).isNotNull();
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void unknownKidsWithinCooldownDoNotRefetch() throws Exception {
        JwksKeyResolver r = resolver(new JWKSet(key("a")));
        r.resolve("a");

        for (int i = 0; i < 100; i++) {
            assertThat(r.resolve("forged-" + i)).isNull();
        }
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void unknownKidAfterCooldownRefetchesOnce() throws Exception {
        JwksKeyResolver r = resolver(new JWKSet(key("a")));
        r.resolve("a");

        now.set(now.get().plusSeconds(31));
        assertThat(r.resolve("rotated")).isNull();
        assertThat(r.resolve("rotated")).isNull();
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    void refetchCachesEveryKeyInTheSet() throws Exception {
        JwksKeyResolver r = resolver(new JWKSet(List.of(key("a"), key("b"))));

        r.resolve("a");
        assertThat(r.resolve("b")).isNotNull();
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void nullKidReturnsNullWithoutFetching() throws Exception {
        JwksKeyResolver r = resolver(new JWKSet(key("a")));

        assertThat(r.resolve(null)).isNull();
        assertThat(fetches.get()).isEqualTo(0);
    }

    @Test
    void failedFetchRetriesAfterOneSecondAndReturnsKey() throws Exception {
        JWKSet set = new JWKSet(key("a"));
        JwksKeyResolver r = new JwksKeyResolver(() -> {
            if (fetches.incrementAndGet() == 1) {
                throw new IllegalStateException("JWKS fetch failed");
            }
            return set;
        }, Duration.ofSeconds(30), now::get);

        assertThatThrownBy(() -> r.resolve("a")).isInstanceOf(IllegalStateException.class);
        assertThat(fetches.get()).isEqualTo(1);

        now.set(now.get().plusMillis(500));
        assertThat(r.resolve("a")).isNull();
        assertThat(fetches.get()).isEqualTo(1);

        now.set(now.get().plusMillis(500));
        assertThat(r.resolve("a")).isNotNull();
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    void failedFetchDoesNotRefetchWithinFailureBackoff() throws Exception {
        JwksKeyResolver r = new JwksKeyResolver(() -> {
            fetches.incrementAndGet();
            throw new IllegalStateException("JWKS fetch failed");
        }, Duration.ofSeconds(30), now::get);

        assertThatThrownBy(() -> r.resolve("a")).isInstanceOf(IllegalStateException.class);
        assertThat(fetches.get()).isEqualTo(1);

        now.set(now.get().plusMillis(500));
        for (int i = 0; i < 10; i++) {
            assertThat(r.resolve("a")).isNull();
        }
        assertThat(fetches.get()).isEqualTo(1);
    }
}
