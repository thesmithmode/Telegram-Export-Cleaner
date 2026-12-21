package com.tcleaner.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExportJobProducerTimestampTest {
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void interactiveAndSubscriptionPayloadsCarryEnqueueTime() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(),
                eq("3600"), eq("604800"), eq("1000"))).thenReturn(1L);
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), eq("3600"))).thenReturn(1L);
        ObjectMapper mapper = new ObjectMapper();
        ExportJobProducer producer = new ExportJobProducer(redis, mapper, "queue",
                mock(ObjectProvider.class), mock(BotUserUpserter.class), mock(ExportAccess.class));
        long before = System.currentTimeMillis();
        producer.enqueue(1L, 1L, 123L);
        producer.enqueueSubscription(1L, 1L, "@fixture", "2026-01-01", "2026-01-02", 7L);
        long after = System.currentTimeMillis();
        ArgumentCaptor<String> interactive = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> subscription = ArgumentCaptor.forClass(String.class);
        verify(redis).execute(any(RedisScript.class), anyList(), anyString(), interactive.capture(),
                eq("3600"), eq("604800"), eq("1000"));
        verify(redis).execute(any(RedisScript.class), anyList(), subscription.capture(), eq("3600"));
        for (String payload : new String[]{interactive.getValue(), subscription.getValue()}) {
            JsonNode timestamp = mapper.readTree(payload).path("enqueued_at_ms");
            assertThat(timestamp.isIntegralNumber()).isTrue();
            assertThat(timestamp.asLong()).isBetween(before, after);
        }
    }
}
