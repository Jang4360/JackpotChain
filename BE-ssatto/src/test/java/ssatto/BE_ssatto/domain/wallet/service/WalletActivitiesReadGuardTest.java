package ssatto.BE_ssatto.domain.wallet.service;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ssatto.BE_ssatto.domain.wallet.config.WalletActivitiesOverloadProperties;
import ssatto.BE_ssatto.domain.wallet.exception.WalletActivitiesOverloadedException;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class WalletActivitiesReadGuardTest {

    @Mock
    private HikariDataSource hikariDataSource;

    @Mock
    private HikariPoolMXBean hikariPoolMXBean;

    @Test
    @DisplayName("active와 pending이 임계치를 넘으면 활동 조회를 즉시 거절한다")
    void rejectsWhenPoolIsSaturated() {
        WalletActivitiesOverloadProperties properties = new WalletActivitiesOverloadProperties();
        properties.setActiveThresholdRatio(1.0d);
        properties.setPendingThreshold(100);
        properties.setCloseActiveThresholdRatio(0.85d);
        properties.setClosePendingThreshold(20);
        properties.setMinOpenMillis(1_000L);
        properties.setRetryAfterSeconds(2L);
        properties.validate();

        given(hikariDataSource.getHikariPoolMXBean()).willReturn(hikariPoolMXBean);
        given(hikariDataSource.getMaximumPoolSize()).willReturn(90);
        given(hikariPoolMXBean.getActiveConnections()).willReturn(90);
        given(hikariPoolMXBean.getThreadsAwaitingConnection()).willReturn(120);

        WalletActivitiesReadGuard guard = new WalletActivitiesReadGuard(
            hikariDataSource,
            properties,
            new SimpleMeterRegistry(),
            () -> 1_000L
        );

        assertThatThrownBy(guard::assertRequestAllowed)
            .isInstanceOf(WalletActivitiesOverloadedException.class)
            .hasMessage("현재 요청이 많아 활동 내역 조회를 잠시 제한합니다. 잠시 후 다시 시도해 주세요.");
    }

    @Test
    @DisplayName("pending이 없으면 active가 높아도 요청을 통과시킨다")
    void allowsWhenNoPendingConnectionsExist() {
        WalletActivitiesOverloadProperties properties = new WalletActivitiesOverloadProperties();
        properties.setActiveThresholdRatio(1.0d);
        properties.setPendingThreshold(100);
        properties.setCloseActiveThresholdRatio(0.85d);
        properties.setClosePendingThreshold(20);
        properties.setMinOpenMillis(1_000L);
        properties.setRetryAfterSeconds(1L);
        properties.validate();

        given(hikariDataSource.getHikariPoolMXBean()).willReturn(hikariPoolMXBean);
        given(hikariDataSource.getMaximumPoolSize()).willReturn(90);
        given(hikariPoolMXBean.getActiveConnections()).willReturn(90);
        given(hikariPoolMXBean.getThreadsAwaitingConnection()).willReturn(0);

        WalletActivitiesReadGuard guard = new WalletActivitiesReadGuard(
            hikariDataSource,
            properties,
            new SimpleMeterRegistry(),
            () -> 1_000L
        );

        assertThatNoException().isThrownBy(guard::assertRequestAllowed);
    }

    @Test
    @DisplayName("gate가 열린 뒤 cooldown이 지나고 회복 기준을 만족하면 다시 요청을 통과시킨다")
    void reopensAfterCooldownWhenPoolRecovers() {
        WalletActivitiesOverloadProperties properties = new WalletActivitiesOverloadProperties();
        properties.setActiveThresholdRatio(1.0d);
        properties.setPendingThreshold(100);
        properties.setCloseActiveThresholdRatio(0.85d);
        properties.setClosePendingThreshold(20);
        properties.setMinOpenMillis(1_000L);
        properties.setRetryAfterSeconds(1L);
        properties.validate();

        long[] now = {1_000L};
        given(hikariDataSource.getHikariPoolMXBean()).willReturn(hikariPoolMXBean);
        given(hikariDataSource.getMaximumPoolSize()).willReturn(90);
        given(hikariPoolMXBean.getActiveConnections()).willReturn(90, 90, 70);
        given(hikariPoolMXBean.getThreadsAwaitingConnection()).willReturn(120, 120, 10);

        WalletActivitiesReadGuard guard = new WalletActivitiesReadGuard(
            hikariDataSource,
            properties,
            new SimpleMeterRegistry(),
            () -> now[0]
        );

        assertThatThrownBy(guard::assertRequestAllowed).isInstanceOf(WalletActivitiesOverloadedException.class);

        now[0] = 1_500L;
        assertThatThrownBy(guard::assertRequestAllowed).isInstanceOf(WalletActivitiesOverloadedException.class);

        now[0] = 2_100L;
        assertThatNoException().isThrownBy(guard::assertRequestAllowed);
    }
}
