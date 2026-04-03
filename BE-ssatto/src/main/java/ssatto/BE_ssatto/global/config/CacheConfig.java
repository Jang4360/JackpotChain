package ssatto.BE_ssatto.global.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;
import java.util.Map;

@EnableCaching
@Configuration
public class CacheConfig {

    @Value("${wallet.activities.cache.ttl-seconds:3}")
    private long walletActivitiesCacheTtlSeconds;

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory) {
        ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .activateDefaultTyping(
                LaissezFaireSubTypeValidator.instance,
                ObjectMapper.DefaultTyping.EVERYTHING,
                JsonTypeInfo.As.PROPERTY
            );

        GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer(objectMapper);

        RedisCacheConfiguration base = RedisCacheConfiguration.defaultCacheConfig()
            .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
            .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(serializer))
            .disableCachingNullValues();

        return RedisCacheManager.builder(connectionFactory)
            .cacheDefaults(base)
            .withInitialCacheConfigurations(Map.of(
                "blockHash",      base.entryTtl(Duration.ofMinutes(10)),
                "block",          base.entryTtl(Duration.ofMinutes(10)),
                "dashboard",      base.entryTtl(Duration.ofSeconds(3)),
                // 로또 overview: 잭팟풀·통계 TTL-only (블록 주기 30~60초 기준 45초)
                "lotto-overview", base.entryTtl(Duration.ofSeconds(45)),
                // 지갑 잔액: BlockSyncListener 새 블록 이벤트에서 allEntries evict,
                // RabbitMQ 장애 시 최대 60초 stale 후 TTL 만료로 자동 갱신
                "wallet-balance", base.entryTtl(Duration.ofSeconds(60)),
                "wallet-activities", base.entryTtl(Duration.ofSeconds(walletActivitiesCacheTtlSeconds)),
                // 1000VU 튜닝 추가 캐시
                "exchangeInfo",   base.entryTtl(Duration.ofHours(1)),
                "mempool",        base.entryTtl(Duration.ofSeconds(3))
            ))
            .build();
    }
}
