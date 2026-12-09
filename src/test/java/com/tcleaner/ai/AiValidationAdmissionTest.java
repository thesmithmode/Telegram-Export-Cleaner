package com.tcleaner.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiValidationAdmissionTest {
    private StringRedisTemplate redis;
    private AiValidationAdmission admission;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        admission = new AiValidationAdmission(redis);
    }

    @Test
    void sharedScriptDenialsKeepDuplicateWaitSaturationAndCooldownDistinct() {
        assertStatus(1L, AiValidationAdmission.Status.ALREADY_RUNNING);
        assertStatus(2L, AiValidationAdmission.Status.WAIT);
        assertStatus(3L, AiValidationAdmission.Status.SATURATED);
        assertStatus(4L, AiValidationAdmission.Status.COOLDOWN);
    }

    @Test
    void admittedLeaseReleasesTheDistributedAccountAndCapacitySlots() {
        stubResult(0L);

        var decision = admission.acquire(42L, "openai");
        assertThat(decision.status()).isEqualTo(AiValidationAdmission.Status.ADMITTED);
        assertThat(decision.admitted()).isTrue();
        decision.lease().close();

        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void leaseReleaseFailureIsContainedByTheBoundedLeaseAndNonAdmittedDecisionsHaveNoLease() {
        stubResult(0L);
        var admitted = admission.acquire(42L, "openai");
        org.mockito.Mockito.doThrow(new IllegalStateException("redis unavailable"))
                .when(redis).execute(org.mockito.ArgumentMatchers.any(RedisScript.class), anyList(),
                        any(Object[].class));

        org.assertj.core.api.Assertions.assertThatCode(admitted.lease()::close).doesNotThrowAnyException();
        assertThat(admitted.admitted()).isTrue();
        stubResult(3L);
        var saturated = admission.acquire(42L, "openai");
        assertThat(saturated.admitted()).isFalse();
        assertThat(saturated.lease()).isNull();
    }

    @Test
    void redisFailureAndInvalidProviderFailClosedWithoutAProviderCall() {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("redis unavailable"));

        assertThat(admission.acquire(42L, "openai").status())
                .isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(42L, "bad:provider").status())
                .isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        verify(redis, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void invalidAccountsAndProvidersFailClosedBeforeRedis() {
        assertThat(admission.acquire(0L, "openai").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(-1L, "openai").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(42L, null).status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(42L, "UpperCase").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        assertThat(admission.acquire(42L, "provider-that-is-far-too-long-to-be-valid-for-the-admission-key")
                .status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        verify(redis, times(0)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void nullAndUnknownScriptResultsFailClosed() {
        assertThat(admission.acquire(42L, "openai").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
        stubResult(99L);
        assertThat(admission.acquire(42L, "openai").status()).isEqualTo(AiValidationAdmission.Status.UNAVAILABLE);
    }

    private void assertStatus(long scriptResult, AiValidationAdmission.Status expected) {
        stubResult(scriptResult);
        assertThat(admission.acquire(42L, "openai").status()).isEqualTo(expected);
    }

    private void stubResult(long value) {
        doReturn(value).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }
}
