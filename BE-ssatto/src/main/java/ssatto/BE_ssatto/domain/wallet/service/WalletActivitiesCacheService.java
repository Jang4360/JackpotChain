package ssatto.BE_ssatto.domain.wallet.service;

import lombok.RequiredArgsConstructor;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import ssatto.BE_ssatto.domain.wallet.config.WalletActivitiesCacheProperties;
import ssatto.BE_ssatto.domain.wallet.dto.WalletActivityCursorResponse;

import java.time.Duration;
import java.util.Collections;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
public class WalletActivitiesCacheService {

    static final String CACHE_NAME = "wallet-activities";
    private static final String LOCK_PREFIX = "wallet-activities:lock:";

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
        """
        if redis.call('get', KEYS[1]) == ARGV[1] then
          return redis.call('del', KEYS[1])
        end
        return 0
        """,
        Long.class
    );

    private final CacheManager cacheManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final WalletActivitiesCacheProperties properties;

    public WalletActivityCursorResponse getOrLoad(
        String authenticatedWalletAddress,
        String address,
        Long cursor,
        int size,
        String type,
        Supplier<WalletActivityCursorResponse> loader
    ) {
        if (!properties.isEnabled()) {
            return loader.get();
        }

        Cache cache = Objects.requireNonNull(cacheManager.getCache(CACHE_NAME), "wallet activities cache is missing");
        String cacheKey = buildCacheKey(authenticatedWalletAddress, address, cursor, size, type);

        WalletActivityCursorResponse cached = cache.get(cacheKey, WalletActivityCursorResponse.class);
        if (cached != null) {
            return cached;
        }

        String lockKey = LOCK_PREFIX + cacheKey;
        String token = UUID.randomUUID().toString();
        if (tryAcquireLock(lockKey, token)) {
            try {
                WalletActivityCursorResponse secondRead = cache.get(cacheKey, WalletActivityCursorResponse.class);
                if (secondRead != null) {
                    return secondRead;
                }

                WalletActivityCursorResponse loaded = loader.get();
                cache.put(cacheKey, loaded);
                return loaded;
            } finally {
                releaseLock(lockKey, token);
            }
        }

        long deadline = System.currentTimeMillis() + properties.getWaitTimeoutMillis();
        while (System.currentTimeMillis() < deadline) {
            sleep(properties.getPollIntervalMillis());
            WalletActivityCursorResponse delayedHit = cache.get(cacheKey, WalletActivityCursorResponse.class);
            if (delayedHit != null) {
                return delayedHit;
            }
        }

        WalletActivityCursorResponse loaded = loader.get();
        cache.put(cacheKey, loaded);
        return loaded;
    }

    private boolean tryAcquireLock(String lockKey, String token) {
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(
            lockKey,
            token,
            Duration.ofMillis(properties.getLockTtlMillis())
        );
        return Boolean.TRUE.equals(acquired);
    }

    private void releaseLock(String lockKey, String token) {
        stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(lockKey), token);
    }

    private String buildCacheKey(String authenticatedWalletAddress, String address, Long cursor, int size, String type) {
        String normalizedType = StringUtils.hasText(type) ? type.trim().toUpperCase() : "ALL";
        String normalizedCursor = cursor == null ? "first" : String.valueOf(cursor);
        return authenticatedWalletAddress + ":" + address + ":" + normalizedCursor + ":" + size + ":" + normalizedType;
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }
}
