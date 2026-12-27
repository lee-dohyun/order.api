package com.dh.order.config;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;

/**
 * Keycloak JWKS 공개키 조회 + 캐시(product.api#78 패턴 전파, gateway#443).
 *
 * <p><b>재조회 최소 간격</b>: 캐시에 없는 kid 가 올 때마다 JWKS 를 HTTP 로 다시 받으면, 서명
 * 검증 전 단계에서 임의 kid 를 넣은 토큰으로 Keycloak 을 반복 호출하게 만들 수 있다.
 * 조회에 성공한 뒤에만 {@code minRefetchInterval}(기본 30초) 동안 재조회를 제한하고,
 * 일시적 실패 시에는 짧은 {@code minFailureRetryInterval}(기본 1초) 백오프만 적용해
 * 연속 요청 폭주를 막으면서도 복구 직후 정상 로그인을 허용한다.
 *
 * @author antigravity
 * @since 2026-12-27
 * @see <a href="https://github.com/lee-dohyun/gateway/issues/456">gateway#456</a>
 */
public class JwksKeyResolver {

    static final Duration DEFAULT_MIN_REFETCH_INTERVAL = Duration.ofSeconds(30);
    static final Duration DEFAULT_MIN_FAILURE_RETRY_INTERVAL = Duration.ofSeconds(1);

    private final Supplier<JWKSet> fetcher;
    private final Duration minRefetchInterval;
    private final Duration minFailureRetryInterval;
    private final Supplier<Instant> clock;
    private final Map<String, RSAKey> keyCache = new ConcurrentHashMap<>();
    private volatile Instant nextAllowedFetch = Instant.MIN;

    public JwksKeyResolver(Supplier<JWKSet> fetcher, Duration minRefetchInterval, Supplier<Instant> clock) {
        this(fetcher, minRefetchInterval, DEFAULT_MIN_FAILURE_RETRY_INTERVAL, clock);
    }

    public JwksKeyResolver(
            Supplier<JWKSet> fetcher,
            Duration minRefetchInterval,
            Duration minFailureRetryInterval,
            Supplier<Instant> clock) {
        this.fetcher = fetcher;
        this.minRefetchInterval = minRefetchInterval;
        this.minFailureRetryInterval = minFailureRetryInterval;
        this.clock = clock;
    }

    /** 운영용: realm 의 JWKS URI 를 HTTP 로 조회한다. */
    public static JwksKeyResolver forUri(String jwksUri) {
        return forUri(jwksUri, HttpClient.newHttpClient());
    }

    /** 테스트/커스텀 클라이언트 주입용: HttpClient 를 받아 JWKS URI 를 조회한다. */
    public static JwksKeyResolver forUri(String jwksUri, HttpClient httpClient) {
        return new JwksKeyResolver(() -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(jwksUri))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("JWKS HTTP 오류: " + response.statusCode());
                }
                return JWKSet.parse(response.body());
            } catch (Exception e) {
                throw new IllegalStateException("JWKS 조회 실패: " + jwksUri, e);
            }
        }, DEFAULT_MIN_REFETCH_INTERVAL, DEFAULT_MIN_FAILURE_RETRY_INTERVAL, Instant::now);
    }

    /** kid 에 해당하는 공개키. 모르는 kid 이고 재조회 제한 구간이면 조회 없이 null. */
    public RSAKey resolve(String kid) {
        if (kid == null) {
            return null;
        }
        RSAKey cached = keyCache.get(kid);
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            cached = keyCache.get(kid);
            if (cached != null) {
                return cached;
            }
            Instant now = clock.get();
            if (now.isBefore(nextAllowedFetch)) {
                return null;
            }
            boolean succeeded = false;
            try {
                // 한 번 받을 때 세트 전체를 캐시한다 - 키가 여러 개인 realm 에서 kid 마다 다시 받지 않게.
                for (JWK jwk : fetcher.get().getKeys()) {
                    if (jwk instanceof RSAKey rsa && rsa.getKeyID() != null) {
                        keyCache.put(rsa.getKeyID(), rsa);
                    }
                }
                succeeded = true;
            } finally {
                // 실패 시 30초 쿨다운으로 정상 로그인이 막히지 않도록 성공/실패 간격을 분리한다(gateway#456).
                Duration backoff = succeeded ? minRefetchInterval : minFailureRetryInterval;
                nextAllowedFetch = clock.get().plus(backoff);
            }
            return keyCache.get(kid);
        }
    }
}
