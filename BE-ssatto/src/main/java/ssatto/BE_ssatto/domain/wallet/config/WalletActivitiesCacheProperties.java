package ssatto.BE_ssatto.domain.wallet.config;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "wallet.activities.cache")
public class WalletActivitiesCacheProperties {

    private boolean enabled = false;
    private long ttlSeconds = 3L;
    private long lockTtlMillis = 3_000L;
    private long waitTimeoutMillis = 500L;
    private long pollIntervalMillis = 25L;

    @PostConstruct
    public void validate() {
        if (ttlSeconds < 1) {
            throw new IllegalStateException("wallet.activities.cache.ttl-seconds must be at least 1");
        }
        if (lockTtlMillis < 1) {
            throw new IllegalStateException("wallet.activities.cache.lock-ttl-millis must be at least 1");
        }
        if (waitTimeoutMillis < 0) {
            throw new IllegalStateException("wallet.activities.cache.wait-timeout-millis must be zero or greater");
        }
        if (pollIntervalMillis < 1) {
            throw new IllegalStateException("wallet.activities.cache.poll-interval-millis must be at least 1");
        }
    }
}
