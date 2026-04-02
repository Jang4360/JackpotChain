package ssatto.BE_ssatto.domain.wallet.service;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ssatto.BE_ssatto.domain.wallet.config.WalletActivitiesOverloadProperties;
import ssatto.BE_ssatto.domain.wallet.exception.WalletActivitiesOverloadedException;

import javax.sql.DataSource;
import java.sql.SQLException;

/**
 * Hikari 풀 상태를 기준으로 지갑 활동 조회 요청의 진입을 제한한다.
 */
@Component
@RequiredArgsConstructor
public class WalletActivitiesReadGuard {

    private static final String OVERLOAD_REJECTED_METRIC = "wallet.activities.overload.rejected";
    private static final String REJECTION_REASON = "hikari_active_pending_threshold";

    private final DataSource dataSource;
    private final WalletActivitiesOverloadProperties properties;
    private final MeterRegistry meterRegistry;

    public void assertRequestAllowed() {
        if (!properties.isEnabled()) {
            return;
        }

        HikariDataSource hikariDataSource = resolveHikariDataSource();
        if (hikariDataSource == null) {
            return;
        }

        HikariPoolMXBean pool = hikariDataSource.getHikariPoolMXBean();
        if (pool == null) {
            return;
        }

        int maxPoolSize = hikariDataSource.getMaximumPoolSize();
        if (maxPoolSize <= 0) {
            return;
        }

        int activeConnections = pool.getActiveConnections();
        int pendingConnections = pool.getThreadsAwaitingConnection();
        int activeThreshold = (int) Math.ceil(maxPoolSize * properties.getActiveThresholdRatio());

        if (activeConnections < activeThreshold || pendingConnections < properties.getPendingThreshold()) {
            return;
        }

        meterRegistry.counter(OVERLOAD_REJECTED_METRIC, "reason", REJECTION_REASON).increment();
        throw new WalletActivitiesOverloadedException(properties.getRetryAfterSeconds(), REJECTION_REASON);
    }

    private HikariDataSource resolveHikariDataSource() {
        if (dataSource instanceof HikariDataSource hikariDataSource) {
            return hikariDataSource;
        }

        try {
            return dataSource.unwrap(HikariDataSource.class);
        } catch (SQLException | RuntimeException exception) {
            return null;
        }
    }
}
