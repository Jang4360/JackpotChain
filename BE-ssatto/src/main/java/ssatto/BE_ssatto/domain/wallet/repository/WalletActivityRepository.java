package ssatto.BE_ssatto.domain.wallet.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import ssatto.BE_ssatto.domain.wallet.entity.WalletActivity;
import ssatto.BE_ssatto.domain.wallet.entity.WalletActivityType;

/**
 * 지갑 활동 이력 저장소다.
 */
public interface WalletActivityRepository extends JpaRepository<WalletActivity, Long> {

    /**
     * 지갑 주소 기준으로 활동 이력을 최신순 조회한다.
     *
     * @param walletAddress 지갑 주소
     * @param pageable 페이지 정보
     * @return 최신순 지갑 활동 페이지
     */
    @Query("""
        select
            wa.id as activityId,
            wa.type as type,
            wa.description as description,
            tx.txId as txId,
            wa.jackAmount as jackAmount,
            wa.potAmount as potAmount,
            wa.createdAt as createdAt
        from WalletActivity wa
        left join wa.transaction tx
        where wa.wallet.address = :walletAddress
        order by wa.createdAt desc
        """)
    Slice<WalletActivityView> findSliceByWalletAddressOrderByCreatedAtDesc(
        @Param("walletAddress") String walletAddress,
        Pageable pageable
    );

    /**
     * 지갑 주소와 활동 타입 기준으로 활동 이력을 최신순 조회한다.
     *
     * @param walletAddress 지갑 주소
     * @param type 활동 타입
     * @param pageable 페이지 정보
     * @return 최신순 지갑 활동 페이지
     */
    @Query("""
        select
            wa.id as activityId,
            wa.type as type,
            wa.description as description,
            tx.txId as txId,
            wa.jackAmount as jackAmount,
            wa.potAmount as potAmount,
            wa.createdAt as createdAt
        from WalletActivity wa
        left join wa.transaction tx
        where wa.wallet.address = :walletAddress
          and wa.type = :type
        order by wa.createdAt desc
        """)
    Slice<WalletActivityView> findSliceByWalletAddressAndTypeOrderByCreatedAtDesc(
        @Param("walletAddress") String walletAddress,
        @Param("type") WalletActivityType type,
        Pageable pageable
    );

    /**
     * 지갑 주소와 커서 기준으로 활동 이력을 최신순 조회한다.
     *
     * @param walletAddress 지갑 주소
     * @param id 마지막으로 확인한 활동 ID
     * @param pageable 페이지 정보
     * @return 최신순 지갑 활동 페이지
     */
    @Query("""
        select
            wa.id as activityId,
            wa.type as type,
            wa.description as description,
            tx.txId as txId,
            wa.jackAmount as jackAmount,
            wa.potAmount as potAmount,
            wa.createdAt as createdAt
        from WalletActivity wa
        left join wa.transaction tx
        where wa.wallet.address = :walletAddress
          and wa.id < :id
        order by wa.createdAt desc
        """)
    Slice<WalletActivityView> findSliceByWalletAddressAndIdLessThanOrderByCreatedAtDesc(
        @Param("walletAddress") String walletAddress,
        @Param("id") Long id,
        Pageable pageable
    );

    /**
     * 지갑 주소, 활동 타입, 커서 기준으로 활동 이력을 최신순 조회한다.
     *
     * @param walletAddress 지갑 주소
     * @param type 활동 타입
     * @param id 마지막으로 확인한 활동 ID
     * @param pageable 페이지 정보
     * @return 최신순 지갑 활동 페이지
     */
    @Query("""
        select
            wa.id as activityId,
            wa.type as type,
            wa.description as description,
            tx.txId as txId,
            wa.jackAmount as jackAmount,
            wa.potAmount as potAmount,
            wa.createdAt as createdAt
        from WalletActivity wa
        left join wa.transaction tx
        where wa.wallet.address = :walletAddress
          and wa.type = :type
          and wa.id < :id
        order by wa.createdAt desc
        """)
    Slice<WalletActivityView> findSliceByWalletAddressAndTypeAndIdLessThanOrderByCreatedAtDesc(
        @Param("walletAddress") String walletAddress,
        @Param("type") WalletActivityType type,
        @Param("id") Long id,
        Pageable pageable
    );

    /**
     * 지갑 주소와 연관 트랜잭션 조합의 중복 여부를 조회한다.
     *
     * @param walletAddress 지갑 주소
     * @param txId 연관 트랜잭션 해시
     * @return 이미 저장된 경우 true
     */
    boolean existsByWalletAddressAndTransactionTxId(String walletAddress, String txId);
}
