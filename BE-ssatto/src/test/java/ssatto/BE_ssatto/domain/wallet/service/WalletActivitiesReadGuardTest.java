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
        properties.setActiveThresholdRatio(0.95d);
        properties.setPendingThreshold(1);
        properties.setRetryAfterSeconds(2L);
        properties.validate();

        given(hikariDataSource.getHikariPoolMXBean()).willReturn(hikariPoolMXBean);
        given(hikariDataSource.getMaximumPoolSize()).willReturn(90);
        given(hikariPoolMXBean.getActiveConnections()).willReturn(86);
        given(hikariPoolMXBean.getThreadsAwaitingConnection()).willReturn(3);

        WalletActivitiesReadGuard guard = new WalletActivitiesReadGuard(
            hikariDataSource,
            properties,
            new SimpleMeterRegistry()
        );

        assertThatThrownBy(guard::assertRequestAllowed)
            .isInstanceOf(WalletActivitiesOverloadedException.class)
            .hasMessage("현재 요청이 많아 활동 내역 조회를 잠시 제한합니다. 잠시 후 다시 시도해 주세요.");
    }

    @Test
    @DisplayName("pending이 없으면 active가 높아도 요청을 통과시킨다")
    void allowsWhenNoPendingConnectionsExist() {
        WalletActivitiesOverloadProperties properties = new WalletActivitiesOverloadProperties();
        properties.setActiveThresholdRatio(0.95d);
        properties.setPendingThreshold(1);
        properties.setRetryAfterSeconds(1L);
        properties.validate();

        given(hikariDataSource.getHikariPoolMXBean()).willReturn(hikariPoolMXBean);
        given(hikariDataSource.getMaximumPoolSize()).willReturn(90);
        given(hikariPoolMXBean.getActiveConnections()).willReturn(86);
        given(hikariPoolMXBean.getThreadsAwaitingConnection()).willReturn(0);

        WalletActivitiesReadGuard guard = new WalletActivitiesReadGuard(
            hikariDataSource,
            properties,
            new SimpleMeterRegistry()
        );

        assertThatNoException().isThrownBy(guard::assertRequestAllowed);
    }
}
