package ssatto.BE_ssatto.domain.wallet.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import ssatto.BE_ssatto.domain.auth.util.WalletAuthCrypto;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainBalances;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainOnboardingReward;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainRpcClient;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainUnspentOutput;
import ssatto.BE_ssatto.domain.wallet.dto.CreateWalletRequest;
import ssatto.BE_ssatto.domain.wallet.dto.WalletListResponse;
import ssatto.BE_ssatto.domain.wallet.entity.Wallet;
import ssatto.BE_ssatto.domain.wallet.entity.WalletActivityType;
import ssatto.BE_ssatto.domain.wallet.exception.InvalidWalletRequestException;
import ssatto.BE_ssatto.domain.wallet.exception.WalletAddressDuplicatedException;
import ssatto.BE_ssatto.domain.wallet.repository.WalletActivityRepository;
import ssatto.BE_ssatto.domain.wallet.repository.WalletActivityView;
import ssatto.BE_ssatto.domain.wallet.repository.WalletRepository;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class WalletServiceTest {

    private static final String ADDRESS = "XB2T67yhoaXCMVvuEQFU4bGGbsACchbu82";

    @Mock
    private WalletRepository walletRepository;

    @Mock
    private JackpotChainRpcClient jackpotChainRpcClient;

    @Mock
    private WalletActivityRepository walletActivityRepository;

    @Mock
    private WalletAuthCrypto walletAuthCrypto;

    @Mock
    private WalletActivitiesReadGuard walletActivitiesReadGuard;

    @Mock
    private WalletActivitiesCacheService walletActivitiesCacheService;

    @InjectMocks
    private WalletService walletService;

    @Test
    @DisplayName("createWallet stores wallet metadata")
    void createWalletSavesMetadata() {
        CreateWalletRequest request = new CreateWalletRequest(ADDRESS, "wallet", "BLUE", false);
        Wallet wallet = Wallet.create(ADDRESS, "wallet", "BLUE", LocalDateTime.of(2026, 3, 20, 9, 0));

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(walletRepository.findByAddress(ADDRESS)).willReturn(Optional.empty());
        given(walletRepository.save(any(Wallet.class))).willReturn(wallet);

        var response = walletService.createWallet(request);

        assertThat(response.address()).isEqualTo(ADDRESS);
        assertThat(response.walletColor()).isEqualTo("BLUE");
        assertThat(response.onboardingRewardGranted()).isFalse();
        verify(walletRepository).save(any(Wallet.class));
    }

    @Test
    @DisplayName("createWallet grants onboarding reward when requested")
    void createWalletGrantsOnboardingRewardWhenRequested() {
        CreateWalletRequest request = new CreateWalletRequest(ADDRESS, "wallet", "BLUE", true);
        Wallet wallet = Wallet.create(ADDRESS, "wallet", "BLUE", LocalDateTime.of(2026, 3, 20, 9, 0));

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(walletRepository.findByAddress(ADDRESS)).willReturn(Optional.empty());
        given(walletRepository.save(any(Wallet.class))).willReturn(wallet);
        given(jackpotChainRpcClient.grantOnboardingPotReward(ADDRESS))
            .willReturn(new JackpotChainOnboardingReward("reward-tx-001", 100_000_000L));

        var response = walletService.createWallet(request);

        assertThat(response.onboardingRewardGranted()).isTrue();
        assertThat(response.onboardingRewardTxId()).isEqualTo("reward-tx-001");
        assertThat(response.onboardingRewardPotAmount()).isEqualTo(100_000_000L);
    }

    @Test
    @DisplayName("createWallet throws for duplicate address")
    void createWalletThrowsWhenDuplicated() {
        CreateWalletRequest request = new CreateWalletRequest(ADDRESS, "wallet", "BLUE", false);

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(walletRepository.findByAddress(ADDRESS))
            .willReturn(Optional.of(Wallet.create(ADDRESS, "wallet", "BLUE", LocalDateTime.now())));

        assertThatThrownBy(() -> walletService.createWallet(request))
            .isInstanceOf(WalletAddressDuplicatedException.class);
    }

    @Test
    @DisplayName("createWallet throws when address format is invalid")
    void createWalletThrowsWhenAddressFormatInvalid() {
        CreateWalletRequest request = new CreateWalletRequest("invalid-address", "wallet", "BLUE", false);
        given(walletAuthCrypto.isValidAddress("invalid-address")).willReturn(false);

        assertThatThrownBy(() -> walletService.createWallet(request))
            .isInstanceOf(InvalidWalletRequestException.class);
    }

    @Test
    @DisplayName("getWallets returns balances")
    void getWalletsReturnsBalances() {
        Wallet wallet = Wallet.create(ADDRESS, "wallet", "BLUE", LocalDateTime.of(2026, 3, 20, 9, 0));

        given(walletRepository.findByAddress(ADDRESS)).willReturn(Optional.of(wallet));
        given(jackpotChainRpcClient.getBalances(ADDRESS))
            .willReturn(new JackpotChainBalances(12_500_000_000L, 300_000_000L));

        WalletListResponse response = walletService.getWallets(ADDRESS);

        assertThat(response.wallets()).hasSize(1);
        assertThat(response.wallets().getFirst().jackBalance()).isEqualTo(12_500_000_000L);
        assertThat(response.wallets().getFirst().potBalance()).isEqualTo(300_000_000L);
    }

    @Test
    @DisplayName("getActivities returns cursor page from projection slice")
    void getActivitiesReturnsCursorPage() {
        WalletActivityView activity = new WalletActivityView() {
            @Override
            public Long getActivityId() {
                return 20L;
            }

            @Override
            public WalletActivityType getType() {
                return WalletActivityType.LOTTO_COMMIT;
            }

            @Override
            public String getDescription() {
                return "lotto commit";
            }

            @Override
            public String getTxId() {
                return "tx-001";
            }

            @Override
            public Long getJackAmount() {
                return null;
            }

            @Override
            public Long getPotAmount() {
                return -100_000_000L;
            }

            @Override
            public LocalDateTime getCreatedAt() {
                return LocalDateTime.of(2026, 3, 20, 9, 30);
            }
        };

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(walletRepository.existsByAddress(ADDRESS)).willReturn(true);
        given(walletActivitiesCacheService.getOrLoad(any(), any(), any(), anyInt(), any(), any()))
            .willAnswer(invocation -> {
                Supplier<?> loader = invocation.getArgument(5);
                return loader.get();
            });
        given(walletActivityRepository.findSliceByWalletAddressAndTypeOrderByCreatedAtDesc(
            ADDRESS,
            WalletActivityType.LOTTO_COMMIT,
            PageRequest.of(0, 2)
        )).willReturn(new SliceImpl<>(java.util.List.of(activity), PageRequest.of(0, 2), true));

        var response = walletService.getActivities(ADDRESS, ADDRESS, null, 2, "LOTTO_COMMIT");

        assertThat(response.hasNext()).isTrue();
        assertThat(response.nextCursor()).isEqualTo(20L);
        assertThat(response.activities()).hasSize(1);
        assertThat(response.activities().getFirst().txId()).isEqualTo("tx-001");
        assertThat(response.activities().getFirst().potAmount()).isEqualTo(-100_000_000L);
        verify(walletActivitiesReadGuard).assertRequestAllowed();
    }

    @Test
    @DisplayName("getActivities throws when wallet subject differs")
    void getActivitiesThrowsWhenWalletSubjectDiffers() {
        assertThatThrownBy(() -> walletService.getActivities("wallet-a", "wallet-b", null, 20, null))
            .isInstanceOf(ssatto.BE_ssatto.global.exception.BusinessException.class);
    }

    @Test
    @DisplayName("getUtxos returns mapped items")
    void getUtxosReturnsMappedItems() {
        Wallet wallet = Wallet.create(ADDRESS, "wallet", "BLUE", LocalDateTime.of(2026, 3, 20, 9, 0));

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(walletRepository.findByAddress(ADDRESS)).willReturn(Optional.of(wallet));
        given(jackpotChainRpcClient.listUnspent(ADDRESS))
            .willReturn(java.util.List.of(
                new JackpotChainUnspentOutput(
                    "tx-001",
                    1,
                    ADDRESS,
                    100_000_000L,
                    Map.of("POT", 200_000_000L),
                    12,
                    false
                )
            ));

        var response = walletService.getUtxos(ADDRESS, ADDRESS);

        assertThat(response.utxos()).hasSize(1);
        assertThat(response.utxos().getFirst().txId()).isEqualTo("tx-001");
        assertThat(response.utxos().getFirst().jackAmount()).isEqualTo(100_000_000L);
        assertThat(response.utxos().getFirst().assets()).containsEntry("POT", 200_000_000L);
        assertThat(response.utxos().getFirst().coinbase()).isFalse();
    }
}
