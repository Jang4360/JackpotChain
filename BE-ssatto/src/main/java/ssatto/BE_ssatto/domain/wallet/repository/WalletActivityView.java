package ssatto.BE_ssatto.domain.wallet.repository;

import ssatto.BE_ssatto.domain.wallet.entity.WalletActivityType;

import java.time.LocalDateTime;

/**
 * 지갑 활동 조회 전용 읽기 projection.
 */
public interface WalletActivityView {

    Long getActivityId();

    WalletActivityType getType();

    String getDescription();

    String getTxId();

    Long getJackAmount();

    Long getPotAmount();

    LocalDateTime getCreatedAt();
}
