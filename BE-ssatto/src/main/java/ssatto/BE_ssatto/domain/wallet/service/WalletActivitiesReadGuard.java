package ssatto.BE_ssatto.domain.wallet.service;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import ssatto.BE_ssatto.domain.wallet.config.WalletActivitiesOverloadProperties;
import ssatto.BE_ssatto.domain.wallet.exception.WalletActivitiesOverloadedException;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Hikari 풀 상태를 기준으로 지갑 활동 조회 요청의 진입을 제한한다.
 */
@Component
public class WalletActivitiesReadGuard {

    private static final String OVERLOAD_REJECTED_METRIC = "wallet.activities.overload.rejected";
    private static final String REJECTION_REASON = "hikari_gate_open";

    private final DataSource dataSource;
    private final WalletActivitiesOverloadProperties properties;
    private final MeterRegistry meterRegistry;
    private final LongSupplier currentTimeMillisSupplier;
    private final AtomicBoolean gateOpen = new AtomicBoolean(false);

    private volatile long openUntilEpochMillis;

    @Autowired
    public WalletActivitiesReadGuard(
        DataSource dataSource,
        WalletActivitiesOverloadProperties properties,
        MeterRegistry meterRegistry
    ) {
        this(dataSource, properties, meterRegistry, System::currentTimeMillis);
    }

    WalletActivitiesReadGuard(
        DataSource dataSource,
        WalletActivitiesOverloadProperties properties,
        MeterRegistry meterRegistry,
        LongSupplier currentTimeMillisSupplier
    ) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
        this.currentTimeMillisSupplier = currentTimeMillisSupplier;
    }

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
        long now = currentTimeMillisSupplier.getAsLong();

        if (gateOpen.get()) {
            if (now < openUntilEpochMillis) {
                reject();
            }
            if (!isRecovered(activeConnections, pendingConnections, maxPoolSize)) {
                openUntilEpochMillis = now + properties.getMinOpenMillis();
                reject();
            }
            gateOpen.set(false);
            return;
        }

        if (isOverloaded(activeConnections, pendingConnections, maxPoolSize)) {
            gateOpen.set(true);
            openUntilEpochMillis = now + properties.getMinOpenMillis();
            reject();
        }
    }

    private boolean isOverloaded(int activeConnections, int pendingConnections, int maxPoolSize) {
        int activeThreshold = (int) Math.ceil(maxPoolSize * properties.getActiveThresholdRatio());
        return activeConnections >= activeThreshold
            && pendingConnections >= properties.getPendingThreshold();
    }

    private boolean isRecovered(int activeConnections, int pendingConnections, int maxPoolSize) {
        int closeActiveThreshold = (int) Math.floor(maxPoolSize * properties.getCloseActiveThresholdRatio());
        return activeConnections <= closeActiveThreshold
            && pendingConnections <= properties.getClosePendingThreshold();
    }

    private void reject() {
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
