package ssatto.BE_ssatto.domain.wallet.config;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 지갑 활동 조회 API의 과부하 제어 임계값을 관리한다.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "wallet.activities.overload")
public class WalletActivitiesOverloadProperties {

    private boolean enabled = true;
    private double activeThresholdRatio = 1.0d;
    private int pendingThreshold = 100;
    private double closeActiveThresholdRatio = 0.85d;
    private int closePendingThreshold = 20;
    private long minOpenMillis = 1_000L;
    private long retryAfterSeconds = 1L;

    @PostConstruct
    public void validate() {
        if (activeThresholdRatio <= 0 || activeThresholdRatio > 1) {
            throw new IllegalStateException("wallet.activities.overload.active-threshold-ratio must be between 0 and 1");
        }
        if (pendingThreshold < 1) {
            throw new IllegalStateException("wallet.activities.overload.pending-threshold must be at least 1");
        }
        if (closeActiveThresholdRatio <= 0 || closeActiveThresholdRatio > 1) {
            throw new IllegalStateException("wallet.activities.overload.close-active-threshold-ratio must be between 0 and 1");
        }
        if (closePendingThreshold < 0) {
            throw new IllegalStateException("wallet.activities.overload.close-pending-threshold must be zero or greater");
        }
        if (minOpenMillis < 1) {
            throw new IllegalStateException("wallet.activities.overload.min-open-millis must be at least 1");
        }
        if (retryAfterSeconds < 1) {
            throw new IllegalStateException("wallet.activities.overload.retry-after-seconds must be at least 1");
        }
    }
}
