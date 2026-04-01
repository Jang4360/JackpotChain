package ssatto.BE_ssatto.domain.blockchain.rpc;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.cache.annotation.Cacheable;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import ssatto.BE_ssatto.global.config.JackpotChainRpcProperties;
import ssatto.BE_ssatto.global.exception.BusinessException;
import ssatto.BE_ssatto.global.exception.ErrorCode;
import ssatto.BE_ssatto.global.logging.LoggingEventType;
import ssatto.BE_ssatto.global.logging.LoggingFields;
import ssatto.BE_ssatto.global.logging.LoggingUtils;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import ssatto.BE_ssatto.global.config.RpcCircuitBreakerConfig;

import java.net.URI;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * HTTP 기반 JackpotChain JSON-RPC 클라이언트 구현체다.
 */
@Slf4j
@Component
public class JackpotChainHttpRpcClient implements JackpotChainRpcClient {

    private static final long RPC_WARN_THRESHOLD_MS = 1_000L;
    private static final String RPC_DURATION_METRIC = "jackpotchain.rpc.duration";
    private static final String RPC_FALLBACK_METRIC = "jackpotchain.rpc.fallback";
    private static final String FALLBACK_PREFIX = "rpc:fallback:";
    private static final long FALLBACK_TTL_MINUTES = 10L;

    private final RestClient restClient;
    private final String rpcEndpoint;
    private final MeterRegistry meterRegistry;
    private final CircuitBreaker cbRead;
    private final CircuitBreaker cbWrite;
    private final StringRedisTemplate redisTemplate;
    private final int readRetryCount;

    /**
     * JSON-RPC 호출용 HTTP 클라이언트를 생성한다.
     *
     * @param builder 스프링이 제공하는 RestClient 빌더
     * @param properties RPC 엔드포인트 설정
     */
    @Autowired
    public JackpotChainHttpRpcClient(RestClient.Builder builder, JackpotChainRpcProperties properties,
                                     MeterRegistry meterRegistry, CircuitBreakerRegistry circuitBreakerRegistry,
                                     StringRedisTemplate redisTemplate) {
        CloseableHttpClient httpClient = HttpClients.custom()
            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(200)
                .setMaxConnPerRoute(200)
                .build())
            .setDefaultRequestConfig(RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(properties.getConnectTimeoutMs()))
                .setResponseTimeout(Timeout.ofMilliseconds(properties.getReadTimeoutMs()))
                .build())
            .build();
        HttpComponentsClientHttpRequestFactory requestFactory = new HttpComponentsClientHttpRequestFactory(httpClient);
        String normalizedBaseUrl = normalizeBaseUrl(properties.getUrl());

        this.restClient = builder
            .baseUrl(normalizedBaseUrl)
            .requestFactory(requestFactory)
            .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
            .build();
        this.rpcEndpoint = normalizedBaseUrl;
        this.meterRegistry = meterRegistry;
        this.cbRead  = circuitBreakerRegistry.circuitBreaker(RpcCircuitBreakerConfig.CB_READ);
        this.cbWrite = circuitBreakerRegistry.circuitBreaker(RpcCircuitBreakerConfig.CB_WRITE);
        this.redisTemplate = redisTemplate;
        this.readRetryCount = properties.getReadRetryCount();
    }

    /**
     * 테스트 전용 RestClient를 직접 주입해 클라이언트를 생성한다.
     *
     * @param restClient 미리 구성된 RestClient
     */
    private JackpotChainHttpRpcClient(RestClient restClient) {
        this.restClient = restClient;
        this.rpcEndpoint = "test";
        this.meterRegistry = new SimpleMeterRegistry();
        this.cbRead  = CircuitBreaker.ofDefaults(RpcCircuitBreakerConfig.CB_READ);
        this.cbWrite = CircuitBreaker.ofDefaults(RpcCircuitBreakerConfig.CB_WRITE);
        this.redisTemplate = null;
        this.readRetryCount = 0;
    }

    static JackpotChainHttpRpcClient createForTest(RestClient restClient) {
        return new JackpotChainHttpRpcClient(restClient);
    }

    /**
     * 현재 블록 높이를 조회한다.
     *
     * @return 현재 블록 높이
     */
    @Override
    public long getBlockCount() {
        try {
            JsonNode resultNode = invokeRead("getblockcount", List.of());
            long count = asRequiredLong(resultNode, "result");
            cacheReadResult("getblockcount", String.valueOf(count));
            return count;
        } catch (CallNotPermittedException | BusinessException e) {
            return Long.parseLong(getFromCacheOrThrow("getblockcount", e));
        }
    }

    /**
     * 블록체인 요약 정보를 조회한다.
     *
     * @return 블록체인 요약 정보
     */
    @Override
    public JackpotChainBlockchainInfo getBlockchainInfo() {
        JsonNode resultNode = invokeRead("getblockchaininfo", List.of());
        return new JackpotChainBlockchainInfo(
            asRequiredText(resultNode, "chain"),
            asRequiredLong(resultNode, "blocks"),
            asRequiredText(resultNode, "bestblockhash"),
            asRequiredLong(resultNode, "difficulty")
        );
    }

    /**
     * 주소 기준 JACK/POT 잔액을 조회한다.
     *
     * <p>[캐시 정책 — wallet-balance]
     * <ul>
     *   <li>TTL: 60초 (RabbitMQ 장애 시 fallback. 정상 경로는 BlockSyncListener evict)</li>
     *   <li>evict: BlockSyncListener.onBlockCreated — 새 블록 확정 시 allEntries=true 전체 무효화</li>
     *   <li>잔액은 블록 채굴 확정 후 체인에 반영되므로, commit/claim 직후 evict는 적용하지 않는다</li>
     * </ul>
     *
     * @param address 지갑 주소
     * @return 잔액 정보
     */
    @Cacheable(value = "wallet-balance", key = "#address")
    @Override
    public JackpotChainBalances getBalances(String address) {
        JsonNode resultNode = invokeRead("getbalances", List.of(address));
        return new JackpotChainBalances(
            asRequiredLong(resultNode, "jack_satoshi"),
            asRequiredLong(resultNode, "pot_satoshi")
        );
    }

    /**
     * 주소 기준 UTXO 목록을 조회한다.
     *
     * @param address 지갑 주소
     * @return UTXO 목록
     */
    @Override
    public List<JackpotChainUnspentOutput> listUnspent(String address) {
        JsonNode responseNode = invokeRead("listunspent", List.of(address));
        JsonNode resultNode = responseNode.path("result");
        if (!resultNode.isArray()) {
            throw invalidResponse();
        }

        List<JackpotChainUnspentOutput> outputs = new ArrayList<>();
        for (JsonNode item : resultNode) {
            outputs.add(new JackpotChainUnspentOutput(
                asRequiredText(item, "txid", false),
                asRequiredInt(item, "vout", false),
                asRequiredText(item, "address", false),
                asCoinDecimalToSatoshi(item, "amount"),
                asAssetMap(item.path("assets")),
                asRequiredInt(item, "confirmations", false),
                item.path("is_coinbase").asBoolean(false)
            ));
        }
        return outputs;
    }

    /**
     * 잭팟 풀 기준 UTXO 목록을 조회한다.
     *
     * @return 잭팟 풀 UTXO 목록
     */
    @Override
    public List<JackpotChainPoolUnspentOutput> listPoolUnspent() {
        JsonNode responseNode = invokeRead("listpoolunspent", List.of());
        JsonNode resultNode = responseNode.path("result");
        if (!resultNode.isArray()) {
            throw invalidResponse();
        }

        List<JackpotChainPoolUnspentOutput> outputs = new ArrayList<>();
        for (JsonNode item : resultNode) {
            outputs.add(new JackpotChainPoolUnspentOutput(
                asRequiredText(item, "txid", false),
                asRequiredInt(item, "vout", false),
                asRequiredLong(item, "jack_satoshi", false),
                asRequiredInt(item, "confirmations", false)
            ));
        }
        return outputs;
    }

    /**
     * 블록 높이 기준 해시를 조회한다.
     *
     * @param height 블록 높이
     * @return 블록 해시
     */
    @Cacheable(value = "blockHash", key = "#height")
    @Override
    public String getBlockHash(long height) {
        JsonNode resultNode = invokeRead("getblockhash", List.of(height));
        return asRequiredText(resultNode, "result");
    }

    /**
     * 블록 해시 기준 상세 정보를 조회한다.
     *
     * @param blockHash 블록 해시
     * @return 블록 상세 정보
     */
    @Cacheable(value = "block", key = "#blockHash")
    @Override
    public JackpotChainBlock getBlock(String blockHash) {
        JsonNode resultNode = invokeRead("getblock", List.of(blockHash, 1));
        return new JackpotChainBlock(
            asRequiredText(resultNode, "hash"),
            asRequiredInt(resultNode, "confirmations"),
            asRequiredLong(resultNode, "height"),
            asRequiredInt(resultNode, "version"),
            asRequiredText(resultNode, "versionHex"),
            asRequiredText(resultNode, "merkleroot"),
            asRequiredLong(resultNode, "time"),
            asRequiredLong(resultNode, "nonce"),
            asRequiredLong(resultNode, "difficulty"),
            asRequiredText(resultNode, "difficultyDisplay"),
            asRequiredInt(resultNode, "nTx"),
            asRequiredText(resultNode, "previousblockhash"),
            asRequiredLong(resultNode, "rewardJack"),
            asRequiredLong(resultNode, "feeRewardJack"),
            asOptionalText(resultNode, "minerAddress"),
            asRequiredBoolean(resultNode, "isMainChain")
        );
    }

    /**
     * 블록 해시 기준으로 인덱싱용 상세 블록 정보를 조회한다.
     *
     * @param blockHash 블록 해시
     * @return 인덱싱용 상세 블록 DTO
     */
    @Override
    public JackpotChainIndexedBlock getIndexedBlock(String blockHash) {
        JsonNode resultNode = invokeRead("getblock", List.of(blockHash, 2));
        JsonNode payload = resultNode.path("result");
        JsonNode transactionsNode = payload.path("tx");
        if (!transactionsNode.isArray()) {
            throw invalidResponse();
        }

        List<JackpotChainIndexedTransaction> transactions = new ArrayList<>();
        for (JsonNode transactionNode : transactionsNode) {
            JsonNode inputsNode = transactionNode.path("inputs");
            JsonNode outputsNode = transactionNode.path("outputs");
            if (!inputsNode.isArray() || !outputsNode.isArray()) {
                throw invalidResponse();
            }

            List<JackpotChainBlockTransactionInput> inputs = new ArrayList<>();
            for (JsonNode inputNode : inputsNode) {
                inputs.add(new JackpotChainBlockTransactionInput(
                    asRequiredText(inputNode, "txid", false),
                    asRequiredLong(inputNode, "vout", false)
                ));
            }

            List<JackpotChainBlockTransactionOutput> outputs = new ArrayList<>();
            for (JsonNode outputNode : outputsNode) {
                outputs.add(new JackpotChainBlockTransactionOutput(
                    asRequiredInt(outputNode, "n", false),
                    asRequiredLong(outputNode, "jack_value", false),
                    asAssetMap(outputNode.path("assets")),
                    asRequiredText(outputNode, "script_pubkey_hex", false),
                    asOptionalText(outputNode, "address", false)
                ));
            }

            transactions.add(new JackpotChainIndexedTransaction(
                asRequiredText(transactionNode, "txid", false),
                asRequiredInt(transactionNode, "version", false),
                List.copyOf(inputs),
                List.copyOf(outputs)
            ));
        }

        return new JackpotChainIndexedBlock(
            asRequiredText(payload, "hash", false),
            asRequiredInt(payload, "confirmations", false),
            asRequiredLong(payload, "height", false),
            asRequiredText(payload, "versionHex", false),
            asRequiredLong(payload, "time", false),
            asRequiredLong(payload, "nonce", false),
            asRequiredText(payload, "difficultyDisplay", false),
            asRequiredText(payload, "previousblockhash", false),
            asRequiredLong(payload, "rewardJack", false),
            asRequiredLong(payload, "feeRewardJack", false),
            asOptionalText(payload, "minerAddress", false),
            asRequiredBoolean(payload, "isMainChain", false),
            List.copyOf(transactions)
        );
    }

    /**
     * 로또 개요 정보를 조회한다.
     *
     * @return 로또 개요 정보
     */
    @Override
    public JackpotChainLottoInfo getLottoInfo() {
        try {
            JsonNode resultNode = invokeRead("getlottoinfo", List.of());
            JackpotChainLottoInfo info = new JackpotChainLottoInfo(
                asRequiredLong(resultNode, "pool_balance_satoshi"),
                asCoinToSatoshi(resultNode, "next_jackpot"),
                asRequiredLong(resultNode, "total_entries"),
                asRequiredLong(resultNode, "payout_count")
            );
            cacheReadResult("getlottoinfo", resultNode.path("result").toString());
            return info;
        } catch (CallNotPermittedException | BusinessException e) {
            String cached = getFromCacheOrThrow("getlottoinfo", e);
            try {
                JsonNode cachedNode = new com.fasterxml.jackson.databind.ObjectMapper().readTree(cached);
                return new JackpotChainLottoInfo(
                    cachedNode.path("pool_balance_satoshi").asLong(0),
                    cachedNode.path("next_jackpot_satoshi").asLong(0),
                    cachedNode.path("total_entries").asLong(0),
                    cachedNode.path("payout_count").asLong(0)
                );
            } catch (Exception ex) {
                throw new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED);
            }
        }
    }

    /**
     * 잭팟 풀 상태를 조회한다.
     *
     * @return 잭팟 풀 상태
     */
    @Override
    public JackpotChainJackpotPool getJackpotPool() {
        try {
            JsonNode resultNode = invokeRead("getjackpotpool", List.of());
            JackpotChainJackpotPool pool = new JackpotChainJackpotPool(
                asRequiredLong(resultNode, "balance_satoshi"),
                asRequiredLong(resultNode, "next_jackpot_satoshi"),
                asLongOrZero(resultNode, "total_entries"),
                asCoinToSatoshi(resultNode, "total_collected"),
                asLongOrZero(resultNode, "snapshot_count")
            );
            cacheReadResult("getjackpotpool", resultNode.path("result").toString());
            return pool;
        } catch (CallNotPermittedException | BusinessException e) {
            String cached = getFromCacheOrThrow("getjackpotpool", e);
            try {
                JsonNode cachedNode = new com.fasterxml.jackson.databind.ObjectMapper().readTree(cached);
                return new JackpotChainJackpotPool(
                    cachedNode.path("balance_satoshi").asLong(0),
                    cachedNode.path("next_jackpot_satoshi").asLong(0),
                    cachedNode.path("total_entries").asLong(0),
                    cachedNode.path("total_collected").asLong(0),
                    cachedNode.path("snapshot_count").asLong(0)
                );
            } catch (Exception ex) {
                throw new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED);
            }
        }
    }

    /**
     * 노드가 연결한 피어 정보를 조회한다.
     *
     * @return 피어 목록
     */
    @Override
    public List<JackpotChainPeerInfo> getPeerInfo() {
        JsonNode responseNode = invokeRead("getpeerinfo", List.of());
        JsonNode resultNode = responseNode.path("result");
        if (!resultNode.isArray()) {
            throw invalidResponse();
        }

        return resultNode.findValuesAsText("addr").stream()
            .map(address -> {
                JsonNode peerNode = findPeerNode(resultNode, address);
                return new JackpotChainPeerInfo(
                    address,
                    peerNode.path("version").asInt(0),
                    peerNode.path("subver").asText(""),
                    peerNode.path("inbound").asBoolean(false)
                );
            })
            .toList();
    }

    /**
     * mempool 트랜잭션 수를 조회한다.
     *
     * @return mempool 트랜잭션 수
     */
    @Cacheable(value = "mempool", key = "'count'")
    @Override
    public int getMempoolTransactionCount() {
        JsonNode resultNode = invokeRead("getmempoolinfo", List.of());
        return resultNode.path("size").asInt(0);
    }

    /**
     * 로또 결과를 조회한다.
     *
     * @param commitHash 커밋 트랜잭션 해시
     * @return 로또 결과
     */
    @Override
    public JackpotChainLottoResult checkLottoResult(String commitHash) {
        JsonNode resultNode = invokeRead("lottocheckresult", List.of(commitHash));
        JsonNode payload = resultNode.path("result");

        return new JackpotChainLottoResult(
            payload.path("success").asBoolean(false),
            asOptionalIntegerList(payload, "chosen_numbers"),
            asOptionalIntegerList(payload, "result_digits"),
            asOptionalInteger(payload, "matches"),
            asOptionalCoinToSatoshi(payload, "payout_jack"),
            asOptionalCoinToSatoshi(payload, "payout_pot"),
            payload.path("paid").asBoolean(false),
            asOptionalLong(payload, "claimable_height"),
            payload.path("claimable").asBoolean(false),
            payload.path("status").asText("")
        );
    }

    /**
     * 교환 규칙을 조회한다.
     *
     * @return 교환 정보
     */
    @Cacheable(value = "exchangeInfo", key = "'all'")
    @Override
    public JackpotChainExchangeInfo getExchangeInfo() {
        JsonNode resultNode = invokeRead("getexchangeinfo", List.of());
        return new JackpotChainExchangeInfo(
            asRequiredInt(resultNode, "jack_per_pot"),
            asRequiredInt(resultNode, "min_jack")
        );
    }

    /**
     * mempool 트랜잭션 상세 목록을 조회한다.
     *
     * @return txId → 항목 맵
     */
    @Cacheable(value = "mempool", key = "'raw'")
    @Override
    public Map<String, MempoolTransactionEntry> getRawMempool() {
        JsonNode responseNode = invokeRead("getrawmempool", List.of(true));
        JsonNode resultNode = responseNode.path("result");
        if (!resultNode.isObject()) {
            return Map.of();
        }

        Map<String, MempoolTransactionEntry> entries = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = resultNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode entryNode = field.getValue();
            entries.put(field.getKey(), new MempoolTransactionEntry(
                entryNode.path("fee").asLong(0),
                entryNode.path("size").asInt(0),
                entryNode.path("time").asLong(0)
            ));
        }
        return entries;
    }

    /**
     * 신규 지갑 onboarding 용 1 POT 지급을 수행한다.
     *
     * @param address 지급 대상 지갑 주소
     * @return 지급 결과
     */
    @Override
    public JackpotChainOnboardingReward grantOnboardingPotReward(String address) {
        JsonNode resultNode = invokeWrite("grantonboardingreward", List.of(address));
        return new JackpotChainOnboardingReward(
            asRequiredText(resultNode, "tx_id"),
            asCoinToSatoshi(resultNode, "pot_amount")
        );
    }

    /**
     * 서명된 원시 트랜잭션을 제출한다.
     *
     * @param signedTxHex 서명된 트랜잭션 hex
     * @return 제출된 txId
     */
    @Override
    public String sendRawTransaction(String signedTxHex) {
        if (!StringUtils.hasText(signedTxHex)) {
            throw new BusinessException(ErrorCode.COMMON_INVALID_REQUEST);
        }

        JsonNode resultNode = invokeWrite("sendrawtransaction", List.of(signedTxHex));
        return asRequiredText(resultNode, "result");
    }

    private JsonNode invoke(String method, List<Object> params) {
        long startedAt = System.currentTimeMillis();
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "success";
        try {
            JsonNode responseNode = restClient.post()
                .uri(URI.create("/"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(new JsonRpcRequest("2.0", method, method, params))
                .retrieve()
                .body(JsonNode.class);

            if (responseNode == null || responseNode.isNull()) {
                outcome = "rpc_error";
                logRpcFailure(method, startedAt, "response body is empty", null);
                throw invalidResponse();
            }

            if (responseNode.hasNonNull("error")) {
                outcome = "rpc_error";
                JsonNode errorNode = responseNode.path("error");
                String message = errorNode.path("message").asText("unknown rpc error");
                logRpcFailure(method, startedAt, message, null);
                throw mapRpcError(message);
            }

            logSlowRpcIfNeeded(method, startedAt);
            return responseNode;
        } catch (BusinessException exception) {
            if ("success".equals(outcome)) {
                outcome = "rpc_error";
            }
            throw exception;
        } catch (RestClientException exception) {
            outcome = "http_error";
            logRpcFailure(method, startedAt, exception.getMessage(), exception);
            throw new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED, exception);
        } catch (IllegalArgumentException exception) {
            outcome = "http_error";
            logRpcFailure(method, startedAt, exception.getMessage(), exception);
            throw new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED, exception);
        } finally {
            sample.stop(Timer.builder(RPC_DURATION_METRIC)
                .description("JackpotChain RPC call duration")
                .tag("method", method)
                .tag("outcome", outcome)
                .register(meterRegistry));
        }
    }

    /**
     * 조회성 RPC를 Circuit Breaker(rpc-read)로 감싸고 최대 readRetryCount회 재시도한다.
     * BLOCKCHAIN_RPC_FAILED(네트워크/HTTP 오류)일 때만 재시도하며, 논리적 오류는 즉시 전파한다.
     */
    private JsonNode invokeRead(String method, List<Object> params) {
        return cbRead.executeSupplier(() -> invokeWithRetry(method, params));
    }

    /**
     * 쓰기성 RPC를 Circuit Breaker(rpc-write)로 감싼다. 재시도 없음.
     * CB OPEN 시 CallNotPermittedException → 호출부에서 503으로 매핑한다.
     */
    private JsonNode invokeWrite(String method, List<Object> params) {
        return cbWrite.executeSupplier(() -> invoke(method, params));
    }

    /**
     * 조회성 RPC를 최대 readRetryCount회 재시도한다.
     * BLOCKCHAIN_RPC_FAILED(네트워크 장애)일 때만 재시도하며, 첫 번째 이후 재시도는 500ms 대기한다.
     */
    private JsonNode invokeWithRetry(String method, List<Object> params) {
        BusinessException lastException = null;
        for (int attempt = 0; attempt <= readRetryCount; attempt++) {
            try {
                if (attempt > 0) {
                    Thread.sleep(500L);
                }
                return invoke(method, params);
            } catch (BusinessException e) {
                if (e.getErrorCode() != ErrorCode.BLOCKCHAIN_RPC_FAILED) {
                    throw e;
                }
                lastException = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw lastException != null ? lastException : new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED);
    }

    /**
     * 정보성 조회 성공값을 Redis에 10분간 캐싱한다.
     */
    private void cacheReadResult(String method, String value) {
        if (redisTemplate == null) return;
        redisTemplate.opsForValue().set(FALLBACK_PREFIX + method, value, FALLBACK_TTL_MINUTES, TimeUnit.MINUTES);
    }

    /**
     * CB OPEN 또는 재시도 소진 시 Redis 마지막 성공값을 반환한다.
     * 캐시 미스 시 원본 예외를 다시 던진다.
     */
    private String getFromCacheOrThrow(String method, RuntimeException original) {
        if (redisTemplate != null) {
            String cached = redisTemplate.opsForValue().get(FALLBACK_PREFIX + method);
            if (cached != null) {
                meterRegistry.counter(RPC_FALLBACK_METRIC, "method", method).increment();
                log.warn("jackpotchain rpc fallback: serving stale cache for method={}", method);
                return cached;
            }
        }
        throw original;
    }

    private void logSlowRpcIfNeeded(String method, long startedAt) {
        long latencyMs = System.currentTimeMillis() - startedAt;
        if (latencyMs < RPC_WARN_THRESHOLD_MS) {
            return;
        }

        LoggingUtils.withFields(LoggingUtils.fields(
            LoggingFields.EVENT_TYPE, LoggingEventType.JACKPOTCHAIN_RPC_SLOW.name(),
            LoggingFields.RPC_METHOD, method,
            LoggingFields.RPC_ENDPOINT, rpcEndpoint,
            LoggingFields.LATENCY_MS, latencyMs
        ), () -> log.warn("jackpotchain rpc latency exceeded threshold"));
    }

    private void logRpcFailure(String method, long startedAt, String message, Exception exception) {
        long latencyMs = System.currentTimeMillis() - startedAt;
        LoggingUtils.withFields(LoggingUtils.fields(
            LoggingFields.EVENT_TYPE, LoggingEventType.JACKPOTCHAIN_RPC_FAILURE.name(),
            LoggingFields.RPC_METHOD, method,
            LoggingFields.RPC_ENDPOINT, rpcEndpoint,
            LoggingFields.LATENCY_MS, latencyMs
        ), () -> {
            if (exception == null) {
                log.error("jackpotchain rpc failure: {}", message);
                return;
            }
            log.error("jackpotchain rpc failure: {}", message, exception);
        });
    }

    private BusinessException invalidResponse() {
        return new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED);
    }

    private BusinessException mapRpcError(String message) {
        String normalizedMessage = message == null ? "" : message.toLowerCase();
        if (normalizedMessage.contains("block not found")) {
            return new BusinessException(ErrorCode.BLOCKCHAIN_BLOCK_NOT_FOUND);
        }
        if (normalizedMessage.contains("transaction not found")) {
            return new BusinessException(ErrorCode.BLOCKCHAIN_TX_NOT_FOUND);
        }
        // POT UTXO 이중 지출 또는 잔액 부족: "Double spend: ..." / "Invalid TX: ... insufficient funds ..."
        if (normalizedMessage.contains("double spend") || normalizedMessage.contains("insufficient funds")) {
            return new BusinessException(ErrorCode.LOTTO_INSUFFICIENT_POT);
        }
        return new BusinessException(ErrorCode.BLOCKCHAIN_RPC_FAILED);
    }

    private String normalizeBaseUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return "http://localhost:8332";
        }

        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private String asRequiredText(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = "result".equals(fieldName) ? resultNode : resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isTextual()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asText();
    }

    private String asRequiredText(JsonNode node, String fieldName, boolean nestedResult) {
        JsonNode fieldNode = nestedResult ? node.path("result").path(fieldName) : node.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isTextual()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asText();
    }

    private long asRequiredLong(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = "result".equals(fieldName) ? resultNode : resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.canConvertToLong()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asLong();
    }

    private long asRequiredLong(JsonNode node, String fieldName, boolean nestedResult) {
        JsonNode fieldNode = nestedResult ? node.path("result").path(fieldName) : node.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.canConvertToLong()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asLong();
    }

    private int asRequiredInt(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.canConvertToInt()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asInt();
    }

    private int asRequiredInt(JsonNode node, String fieldName, boolean nestedResult) {
        JsonNode fieldNode = nestedResult ? node.path("result").path(fieldName) : node.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.canConvertToInt()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asInt();
    }

    private boolean asRequiredBoolean(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isBoolean()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asBoolean();
    }

    private boolean asRequiredBoolean(JsonNode node, String fieldName, boolean nestedResult) {
        JsonNode fieldNode = nestedResult ? node.path("result").path(fieldName) : node.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isBoolean()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asBoolean();
    }

    private String asOptionalText(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull()) {
            return null;
        }
        if (!fieldNode.isTextual()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asText();
    }

    private String asOptionalText(JsonNode node, String fieldName, boolean nestedResult) {
        JsonNode fieldNode = nestedResult ? node.path("result").path(fieldName) : node.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull()) {
            return null;
        }
        if (!fieldNode.isTextual()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return fieldNode.asText();
    }

    private JsonNode findPeerNode(JsonNode resultNode, String address) {
        for (JsonNode peerNode : resultNode) {
            if (address.equals(peerNode.path("addr").asText())) {
                return peerNode;
            }
        }

        log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", "addr", "peer entry is invalid");
        throw invalidResponse();
    }

    private long asCoinToSatoshi(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isNumber()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return BigDecimal.valueOf(fieldNode.asDouble())
            .multiply(BigDecimal.valueOf(100_000_000L))
            .setScale(0, RoundingMode.HALF_UP)
            .longValue();
    }

    private long asCoinDecimalToSatoshi(JsonNode node, String fieldName) {
        JsonNode fieldNode = node.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isNumber()) {
            log.error("JACKPOTCHAIN_RPC_FAILURE field={} message={}", fieldName, "response field is invalid");
            throw invalidResponse();
        }
        return BigDecimal.valueOf(fieldNode.asDouble())
            .multiply(BigDecimal.valueOf(100_000_000L))
            .setScale(0, RoundingMode.HALF_UP)
            .longValue();
    }

    private Long asOptionalCoinToSatoshi(JsonNode resultNode, String fieldName) {
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isNumber()) {
            return null;
        }
        return BigDecimal.valueOf(fieldNode.asDouble())
            .multiply(BigDecimal.valueOf(100_000_000L))
            .setScale(0, RoundingMode.HALF_UP)
            .longValue();
    }

    private long asLongOrZero(JsonNode responseNode, String fieldName) {
        JsonNode resultNode = responseNode.path("result");
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isNumber()) {
            return 0L;
        }
        return fieldNode.asLong();
    }

    private Long asOptionalLong(JsonNode resultNode, String fieldName) {
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isNumber()) {
            return null;
        }
        return fieldNode.asLong();
    }

    private Integer asOptionalInteger(JsonNode resultNode, String fieldName) {
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isNumber()) {
            return null;
        }
        return fieldNode.asInt();
    }

    private List<Integer> asOptionalIntegerList(JsonNode resultNode, String fieldName) {
        JsonNode fieldNode = resultNode.path(fieldName);
        if (fieldNode.isMissingNode() || fieldNode.isNull() || !fieldNode.isArray()) {
            return List.of();
        }
        List<Integer> values = new ArrayList<>();
        for (JsonNode elementNode : fieldNode) {
            values.add(elementNode.asInt());
        }
        return values;
    }

    private Map<String, Long> asAssetMap(JsonNode assetsNode) {
        if (assetsNode.isMissingNode() || assetsNode.isNull()) {
            return Map.of();
        }
        if (!assetsNode.isObject()) {
            throw invalidResponse();
        }

        Map<String, Long> assets = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = assetsNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!field.getValue().canConvertToLong()) {
                throw invalidResponse();
            }
            assets.put(field.getKey(), field.getValue().asLong());
        }
        return Map.copyOf(assets);
    }

    private record JsonRpcRequest(
        String jsonrpc,
        String id,
        String method,
        List<Object> params
    ) {
    }
}
