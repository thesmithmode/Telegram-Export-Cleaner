package com.tcleaner.dashboard.auth.telegram;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TelegramMiniAppAuthVerifierTest {

    private static final String BOT_TOKEN = "123456:TEST_BOT_TOKEN";

    private TelegramMiniAppLoginData validData(long authDate) throws Exception {
        String initData = TelegramAuthTestUtils.buildMiniAppInitData(
                BOT_TOKEN, 111L, "John", "johnny", authDate);
        return TelegramMiniAppLoginData.parse(initData);
    }

    @Test
    void validHashAndFreshAuthDatePasses() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);

        assertThatCode(() -> verifier.verify(validData(1_000_000L))).doesNotThrowAnyException();
    }

    @Test
    void emptyBotTokenRejectsForgedInitData() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier("", clock);
        String forgedInitData = TelegramAuthTestUtils.buildMiniAppInitData(
                "", 999L, "Mallory", "mallory", 1_000_000L);
        TelegramMiniAppLoginData forged = TelegramMiniAppLoginData.parse(forgedInitData);

        assertThatThrownBy(() -> verifier.verify(forged))
                .isInstanceOf(TelegramAuthenticationException.class)
                .hasMessageContaining("bot token");
    }

    @Test
    void tamperedDataHashThrows() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);
        TelegramMiniAppLoginData original = validData(1_000_000L);
        TreeMap<String, String> tamperedParams = new TreeMap<>(original.params());
        tamperedParams.put("first_name", "HACKED");
        String tamperedInitData = tamperedParams.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("&"));
        TelegramMiniAppLoginData tampered = TelegramMiniAppLoginData.parse(tamperedInitData);

        assertThatThrownBy(() -> verifier.verify(tampered))
                .isInstanceOf(TelegramAuthenticationException.class)
                .hasMessageContaining("hash");
    }

    @Test
    void expiredAuthDateThrows() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_001_000L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);

        assertThatThrownBy(() -> verifier.verify(validData(1_000_000L)))
                .isInstanceOf(TelegramAuthenticationException.class)
                .hasMessageContaining("auth_date");
    }

    @Test
    void futureAuthDateThrows() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);

        assertThatThrownBy(() -> verifier.verify(validData(1_000_700L)))
                .isInstanceOf(TelegramAuthenticationException.class)
                .hasMessageContaining("auth_date");
    }

    @Test
    void missingHashThrows() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);
        TelegramMiniAppLoginData data = TelegramMiniAppLoginData.parse("auth_date=1000000&id=111");

        assertThatThrownBy(() -> verifier.verify(data))
                .isInstanceOf(TelegramAuthenticationException.class);
    }

    @Test
    void malformedHexHashThrows() throws Exception {
        // Атакующий шлёт hash, но не hex-строку — decodeHexOrNull вернёт null,
        // verify должен отклонить, не упасть на NPE.
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);
        TelegramMiniAppLoginData data = TelegramMiniAppLoginData.parse(
                "auth_date=1000000&id=111&hash=NOT_A_VALID_HEX_STRING");

        assertThatThrownBy(() -> verifier.verify(data))
                .isInstanceOf(TelegramAuthenticationException.class)
                .hasMessageContaining("hash");
    }

    @Test
    void wrongBotTokenThrows() throws Exception {
        // Hash вычислен для одного бота, проверяется другим — провал.
        // Защищает от ситуации, когда атакующий получил initData из другого бота
        // и подсовывает её на login.
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        TelegramMiniAppAuthVerifier verifier = new TelegramMiniAppAuthVerifier(
                "999999:OTHER_BOT_TOKEN", clock);

        assertThatThrownBy(() -> verifier.verify(validData(1_000_000L)))
                .isInstanceOf(TelegramAuthenticationException.class)
                .hasMessageContaining("hash");
    }

    @Test
    void missingBotTokenAndBlankSignatureFailClosed() throws Exception {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);
        var disabled = new TelegramMiniAppAuthVerifier(null, clock);
        var enabled = new TelegramMiniAppAuthVerifier(BOT_TOKEN, clock);
        assertThatThrownBy(() -> disabled.verify(validData(1_000_000L)))
                .isInstanceOf(TelegramAuthenticationException.class).hasMessageContaining("bot token");
        var unsigned = TelegramMiniAppLoginData.parse("auth_date=1000000&user=%7B%22id%22%3A111%7D&hash=+");
        assertThatThrownBy(() -> enabled.verify(unsigned))
                .isInstanceOf(TelegramAuthenticationException.class).hasMessageContaining("hash");
    }
}
