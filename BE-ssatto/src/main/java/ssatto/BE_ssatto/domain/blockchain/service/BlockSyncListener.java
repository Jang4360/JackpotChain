package ssatto.BE_ssatto.domain.blockchain.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.cache.annotation.Caching;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.stereotype.Component;
import ssatto.BE_ssatto.global.config.RabbitMQConfig;

/**
 * Node가 발행한 node.block.created 이벤트를 소비해 Read-Model 동기화를 트리거한다.
 *
 * <p>block.sync.queue → syncToTip() 호출.
 * 처리 실패 시 Spring AMQP가 자동으로 block.sync.queue.dlq로 라우팅한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BlockSyncListener {

    private final BlockchainReadModelSyncService syncService;

    /**
     * 새 블록 확정 시 지갑 잔액 캐시 전체를 무효화한다.
     *
     * <p>블록 내 TX가 어떤 주소 잔액에 영향을 줬는지 알 수 없으므로 {@code allEntries=true}로 전체 삭제한다.
     * 다음 조회 시 {@code getBalances} RPC가 재호출돼 최신 잔액을 캐시에 적재한다.
     */
    @Caching(evict = {
        @CacheEvict(value = "wallet-balance", allEntries = true),
        @CacheEvict(value = "wallet-activities", allEntries = true)
    })
    @RabbitListener(queues = RabbitMQConfig.QUEUE_BLOCK_SYNC, containerFactory = "blockSyncContainerFactory")
    public void onBlockCreated(Message message) {
        String payload = new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
        log.info("[BlockSyncListener] node.block.created 수신 — wallet-balance 캐시 evict + syncToTip 트리거. payload={}", payload);
        syncService.syncToTip();
    }
}
