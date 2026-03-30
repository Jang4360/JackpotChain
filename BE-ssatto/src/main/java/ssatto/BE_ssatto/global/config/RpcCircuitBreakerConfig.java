package ssatto.BE_ssatto.global.config;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClientException;
import ssatto.BE_ssatto.global.exception.BusinessException;

import java.time.Duration;

/**
 * JackpotChain RPC용 Circuit Breaker 설정.
 *
 * <p>조회용(rpc-read)과 쓰기용(rpc-write)을 분리한다.
 *
 * <pre>
 * rpc-read  : 10회 슬라이딩 윈도우, 50% 실패율 → OPEN, 30s 후 HALF-OPEN, 2회 프로브 성공 시 CLOSE
 * rpc-write : 5회 슬라이딩 윈도우,  40% 실패율 → OPEN, 60s 후 HALF-OPEN, 1회 프로브 성공 시 CLOSE
 * </pre>
 *
 * <p>Half-open 전략:
 * - rpc-read : 실제 조회 요청 2회가 프로브 역할
 * - rpc-write: 60s 대기 후 getBlockCount(조회)로 health probe 수행.
 *   사용자의 실제 쓰기 요청이 프로브 희생양이 되지 않도록 1회만 허용.
 */
@Configuration
public class RpcCircuitBreakerConfig {

    public static final String CB_READ  = "rpc-read";
    public static final String CB_WRITE = "rpc-write";

    @Bean
    public CircuitBreakerRegistry circuitBreakerRegistry() {
        CircuitBreakerConfig readConfig = CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(10)
            .failureRateThreshold(50)
            .slowCallDurationThreshold(Duration.ofSeconds(3))
            .slowCallRateThreshold(80)
            .waitDurationInOpenState(Duration.ofSeconds(30))
            .permittedNumberOfCallsInHalfOpenState(2)
            .recordExceptions(BusinessException.class, RestClientException.class, IllegalArgumentException.class)
            .build();

        CircuitBreakerConfig writeConfig = CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(5)
            .failureRateThreshold(40)
            .waitDurationInOpenState(Duration.ofSeconds(60))
            .permittedNumberOfCallsInHalfOpenState(1)
            .recordExceptions(BusinessException.class, RestClientException.class, IllegalArgumentException.class)
            .build();

        return CircuitBreakerRegistry.of(java.util.Map.of(
            CB_READ,  readConfig,
            CB_WRITE, writeConfig
        ));
    }
}
