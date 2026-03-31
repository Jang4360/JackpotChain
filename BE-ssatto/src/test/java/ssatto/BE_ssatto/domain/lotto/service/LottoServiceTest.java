package ssatto.BE_ssatto.domain.lotto.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import ssatto.BE_ssatto.domain.auth.util.WalletAuthCrypto;
import ssatto.BE_ssatto.domain.blockchain.entity.Block;
import ssatto.BE_ssatto.domain.blockchain.entity.Transaction;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainBalances;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainJackpotPool;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainLottoInfo;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainLottoResult;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainPoolUnspentOutput;
import ssatto.BE_ssatto.domain.blockchain.rpc.JackpotChainRpcClient;
import ssatto.BE_ssatto.domain.blockchain.service.BlockchainReadModelSyncService;
import ssatto.BE_ssatto.domain.lotto.dto.LottoClaimRequest;
import ssatto.BE_ssatto.domain.lotto.dto.LottoCommitRequest;
import ssatto.BE_ssatto.domain.lotto.entity.LottoEntry;
import ssatto.BE_ssatto.domain.lotto.entity.LottoEntryStatus;
import ssatto.BE_ssatto.domain.lotto.exception.InvalidLottoNumbersException;
import ssatto.BE_ssatto.domain.lotto.exception.LottoEntryNotFoundException;
import ssatto.BE_ssatto.domain.lotto.repository.LottoEntryRepository;
import ssatto.BE_ssatto.domain.wallet.entity.Wallet;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class LottoServiceTest {

    private static final String ADDRESS = "XB2T67yhoaXCMVvuEQFU4bGGbsACchbu82";

    @Mock
    private JackpotChainRpcClient jackpotChainRpcClient;

    @Mock
    private LottoEntryRepository lottoEntryRepository;

    @Mock
    private WalletAuthCrypto walletAuthCrypto;

    @Mock
    private BlockchainReadModelSyncService blockchainReadModelSyncService;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private LottoService lottoService;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    @DisplayName("getOverview combines RPC data")
    void getOverviewCombinesRpcData() {
        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(jackpotChainRpcClient.getBalances(ADDRESS))
            .willReturn(new JackpotChainBalances(12_500_000_000L, 300_000_000L));
        given(jackpotChainRpcClient.getJackpotPool())
            .willReturn(new JackpotChainJackpotPool(450_000_000_000L, 225_000_000_000L, 1_240L, 1_240L, 12L));
        given(jackpotChainRpcClient.getLottoInfo())
            .willReturn(new JackpotChainLottoInfo(450_000_000_000L, 225_000_000_000L, 1_240L, 3L));

        var response = lottoService.getOverview(ADDRESS);

        assertThat(response.jackBalance()).isEqualTo(12_500_000_000L);
        assertThat(response.poolBalanceJack()).isEqualTo(450_000_000_000L);
        assertThat(response.totalEntries()).isEqualTo(1_240L);
        assertThat(response.totalWinners()).isEqualTo(3L);
        assertThat(response.prizeTiers()).isEmpty();
    }

    @Test
    @DisplayName("commit submits signed transaction")
    void commitSubmitsSignedTransaction() {
        LottoCommitRequest request = new LottoCommitRequest(
            ADDRESS,
            List.of(10, 1, 15, 3, 4, 14),
            "0300000001abcd",
            "commit-idem-001"
        );

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(valueOperations.get("lotto:idem:commit-idem-001")).willReturn(null);
        given(jackpotChainRpcClient.sendRawTransaction("0300000001abcd")).willReturn("tx-001");

        lottoService.commit(request);

        verify(jackpotChainRpcClient).sendRawTransaction("0300000001abcd");
        verify(valueOperations).set("lotto:idem:commit-idem-001", "tx-001", 24L, TimeUnit.HOURS);
    }

    @Test
    @DisplayName("commit uses signedTxHex prefix when idempotencyKey is null")
    void commitIdempotencyKeyNullFallbackUsesSignedTxHexPrefix() {
        LottoCommitRequest request = new LottoCommitRequest(
            ADDRESS,
            List.of(10, 1, 15, 3, 4, 14),
            "0300000001abcdef9876",
            null
        );

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(valueOperations.get("lotto:idem:0300000001abcdef")).willReturn(null);
        given(jackpotChainRpcClient.sendRawTransaction("0300000001abcdef9876")).willReturn("tx-fallback-001");

        String txId = lottoService.commit(request);

        assertThat(txId).isEqualTo("tx-fallback-001");
        verify(valueOperations).get("lotto:idem:0300000001abcdef");
        verify(jackpotChainRpcClient).sendRawTransaction("0300000001abcdef9876");
        verify(valueOperations).set("lotto:idem:0300000001abcdef", "tx-fallback-001", 24L, TimeUnit.HOURS);
    }

    @Test
    @DisplayName("commit throws when number count is invalid")
    void commitThrowsWhenNumberCountInvalid() {
        LottoCommitRequest request = new LottoCommitRequest(
            ADDRESS,
            List.of(10, 1, 15),
            "0300000001abcd",
            "commit-idem-invalid"
        );

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);

        assertThatThrownBy(() -> lottoService.commit(request))
            .isInstanceOf(InvalidLottoNumbersException.class);
    }

    @Test
    @DisplayName("getResult maps winning status")
    void getResultMapsStatus() {
        LottoEntry entry = createEntry("commit-001", 4, 2_000_000_000_000L, LottoEntryStatus.WINNING);

        given(lottoEntryRepository.findByCommitTransactionTxId("commit-001")).willReturn(java.util.Optional.of(entry));
        given(jackpotChainRpcClient.getBlockCount()).willReturn(120L);

        var response = lottoService.getResult(ADDRESS, "commit-001");

        assertThat(response.status()).isEqualTo("WINNING");
        assertThat(response.isClaimable()).isTrue();
        assertThat(response.rewardJack()).isEqualTo(2_000_000_000_000L);
        verify(blockchainReadModelSyncService).syncToTip();
    }

    @Test
    @DisplayName("getResult returns expired when claim window passed")
    void getResultReturnsExpiredWhenClaimWindowPassed() {
        LottoEntry entry = createEntry("commit-002", 4, 2_000_000_000_000L, LottoEntryStatus.WINNING);

        given(lottoEntryRepository.findByCommitTransactionTxId("commit-002")).willReturn(java.util.Optional.of(entry));
        given(jackpotChainRpcClient.getBlockCount()).willReturn(151L);

        var response = lottoService.getResult(ADDRESS, "commit-002");

        assertThat(response.status()).isEqualTo("EXPIRED");
        assertThat(response.isClaimable()).isFalse();
        verify(blockchainReadModelSyncService).syncToTip();
    }

    @Test
    @DisplayName("getEntries returns claimable status")
    void getEntriesReturnsClaimableStatus() {
        LottoEntry entry = createEntry("commit-entries-001", 4, 2_000_000_000_000L, LottoEntryStatus.WINNING);
        ReflectionTestUtils.setField(entry, "id", 42L);

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(lottoEntryRepository.findByWalletAddressAndStatusOrderByCreatedAtDesc(ADDRESS, LottoEntryStatus.WINNING))
            .willReturn(List.of(entry));
        given(jackpotChainRpcClient.getBlockCount()).willReturn(120L);

        var response = lottoService.getEntries(ADDRESS, "WINNING");

        assertThat(response.entries()).hasSize(1);
        assertThat(response.entries().getFirst().isClaimable()).isTrue();
        assertThat(response.entries().getFirst().entryId()).isEqualTo(42L);
        verify(blockchainReadModelSyncService).syncToTip();
    }

    @Test
    @DisplayName("claim submits signed transaction for claimable entry")
    void claimSubmitsSignedTransactionForClaimableEntry() {
        LottoEntry entry = createEntry("commit-claim-001", 4, 2_000_000_000_000L, LottoEntryStatus.WINNING);
        LottoClaimRequest request = new LottoClaimRequest(
            ADDRESS,
            "commit-claim-001",
            "0500000001abcd"
        );

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(valueOperations.get("lotto:idem:claim:commit-claim-001")).willReturn(null);
        given(lottoEntryRepository.findByCommitTransactionTxId("commit-claim-001")).willReturn(java.util.Optional.of(entry));
        given(jackpotChainRpcClient.getBlockCount()).willReturn(120L);
        given(jackpotChainRpcClient.sendRawTransaction("0500000001abcd")).willReturn("claim-tx-001");

        var response = lottoService.claim(ADDRESS, request);

        assertThat(response.claimTxId()).isEqualTo("claim-tx-001");
        assertThat(response.matchCount()).isEqualTo(4);
        assertThat(response.rewardJack()).isEqualTo(2_000_000_000_000L);
        verify(blockchainReadModelSyncService).syncToTip();
        verify(jackpotChainRpcClient).sendRawTransaction("0500000001abcd");
        verify(valueOperations).set("lotto:idem:claim:commit-claim-001", "claim-tx-001", 24L, TimeUnit.HOURS);
    }

    @Test
    @DisplayName("claim returns cached txId and skips RPC for duplicate commitHash")
    void claimDuplicateCommitHashReturnsCachedTxIdWithoutRpc() {
        LottoEntry entry = createEntry("commit-claim-dup-001", 4, 2_000_000_000_000L, LottoEntryStatus.WINNING);
        LottoClaimRequest request = new LottoClaimRequest(
            ADDRESS,
            "commit-claim-dup-001",
            "0500000001abcd"
        );

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(valueOperations.get("lotto:idem:claim:commit-claim-dup-001")).willReturn("existing-claim-tx");
        given(lottoEntryRepository.findByCommitTransactionTxId("commit-claim-dup-001")).willReturn(java.util.Optional.of(entry));
        given(jackpotChainRpcClient.getBlockCount()).willReturn(120L);

        var response = lottoService.claim(ADDRESS, request);

        assertThat(response.claimTxId()).isEqualTo("existing-claim-tx");
        assertThat(response.matchCount()).isEqualTo(4);
        assertThat(response.rewardJack()).isEqualTo(2_000_000_000_000L);
        verify(blockchainReadModelSyncService).syncToTip();
        verify(valueOperations).get("lotto:idem:claim:commit-claim-dup-001");
        verify(jackpotChainRpcClient, never()).sendRawTransaction("0500000001abcd");
    }

    @Test
    @DisplayName("claim throws when entry is missing")
    void claimThrowsWhenEntryMissing() {
        LottoClaimRequest request = new LottoClaimRequest(
            ADDRESS,
            "missing-commit",
            "0500000001abcd"
        );

        given(walletAuthCrypto.isValidAddress(ADDRESS)).willReturn(true);
        given(valueOperations.get("lotto:idem:claim:missing-commit")).willReturn(null);
        given(lottoEntryRepository.findByCommitTransactionTxId("missing-commit")).willReturn(java.util.Optional.empty());

        assertThatThrownBy(() -> lottoService.claim(ADDRESS, request))
            .isInstanceOf(LottoEntryNotFoundException.class);
        verify(blockchainReadModelSyncService).syncToTip();
    }

    @Test
    @DisplayName("getClaimContext returns chain derived context")
    void getClaimContextReturnsChainDerivedContext() {
        LottoEntry entry = createEntry("commit-claim-ctx-001", 1, null, LottoEntryStatus.WINNING);

        given(lottoEntryRepository.findByCommitTransactionTxId("commit-claim-ctx-001")).willReturn(java.util.Optional.of(entry));
        given(jackpotChainRpcClient.getBlockCount()).willReturn(120L);
        given(jackpotChainRpcClient.checkLottoResult("commit-claim-ctx-001"))
            .willReturn(new JackpotChainLottoResult(
                true,
                List.of(10, 1, 15, 3, 4, 14),
                List.of(10, 5, 15, 3, 9, 14),
                1,
                null,
                100_000_000L,
                false,
                110L,
                true,
                "claimable"
            ));
        given(jackpotChainRpcClient.listPoolUnspent())
            .willReturn(List.of(new JackpotChainPoolUnspentOutput("pool-utxo-001", 0, 200_000_000_000L, 22)));

        var response = lottoService.getClaimContext(ADDRESS, "commit-claim-ctx-001");

        assertThat(response.commitHash()).isEqualTo("commit-claim-ctx-001");
        assertThat(response.matchCount()).isEqualTo(1);
        assertThat(response.rewardJack()).isNull();
        assertThat(response.rewardPot()).isEqualTo(100_000_000L);
        assertThat(response.claimable()).isTrue();
        assertThat(response.poolUtxos()).singleElement().satisfies(utxo -> {
            assertThat(utxo.txId()).isEqualTo("pool-utxo-001");
            assertThat(utxo.jackAmount()).isEqualTo(200_000_000_000L);
        });
        verify(blockchainReadModelSyncService).syncToTip();
        verify(jackpotChainRpcClient).checkLottoResult("commit-claim-ctx-001");
        verify(jackpotChainRpcClient).listPoolUnspent();
    }

    private LottoEntry createEntry(String commitTxId, Integer matchCount, Long rewardJack, LottoEntryStatus status) {
        Wallet wallet = Wallet.create(ADDRESS, "test-wallet", "BLUE", LocalDateTime.now());
        Block block = Block.create(
            10L,
            "block-001",
            "prev-001",
            "0x1",
            LocalDateTime.now(),
            12,
            "7.4T",
            1L,
            "miner",
            1L,
            0L,
            1,
            true
        );
        Transaction commitTransaction = Transaction.create(
            commitTxId,
            block,
            3,
            "from",
            "to",
            0L,
            100_000_000L,
            LocalDateTime.now()
        );
        return LottoEntry.create(
            commitTransaction,
            wallet,
            "10,1,15,3,4,14",
            1L,
            100L,
            "10,5,15,3,9,14",
            matchCount,
            status,
            rewardJack,
            null,
            110L,
            150L,
            LocalDateTime.of(2026, 3, 20, 10, 0),
            null
        );
    }
}
