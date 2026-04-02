package ssatto.BE_ssatto.domain.wallet.exception;

import lombok.Getter;
import ssatto.BE_ssatto.global.exception.BusinessException;
import ssatto.BE_ssatto.global.exception.ErrorCode;

/**
 * 지갑 활동 조회가 서버 과부하로 거절되었음을 나타낸다.
 */
@Getter
public class WalletActivitiesOverloadedException extends BusinessException {

    private final long retryAfterSeconds;
    private final String rejectionReason;

    public WalletActivitiesOverloadedException(long retryAfterSeconds, String rejectionReason) {
        super(ErrorCode.COMMON_SERVICE_UNAVAILABLE, "현재 요청이 많아 활동 내역 조회를 잠시 제한합니다. 잠시 후 다시 시도해 주세요.");
        this.retryAfterSeconds = retryAfterSeconds;
        this.rejectionReason = rejectionReason;
    }
}
