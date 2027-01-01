package com.tcleaner.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyFilterTest {
    private final ApiKeyFilter filter = new ApiKeyFilter("secret-key");

    private MockHttpServletResponse request(String path, String context, String key) throws Exception {
        var request = new MockHttpServletRequest("POST", path);
        request.setContextPath(context);
        if (key != null) request.addHeader("X-API-Key", key);
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        if (response.getStatus() == 200) assertThat(chain.getRequest()).isSameAs(request);
        else assertThat(chain.getRequest()).isNull();
        return response;
    }

    @Test
    void validKeyPasses() throws Exception {
        assertThat(request("/api/convert", "", "secret-key").getStatus()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-key", "x", "SECRET-KEY"})
    void invalidKeysAreRejected(String key) throws Exception {
        var response = request("/api/convert", "", key);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("invalid_api_key");
    }

    @Test
    void missingKeyAndContextPathAreRejected() throws Exception {
        assertThat(request("/api/convert", "", null).getStatus()).isEqualTo(401);
        assertThat(request("/app/api/convert", "/app", null).getStatus()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/health", "/index.html"})
    void publicPathsPassWithoutKey(String path) throws Exception {
        assertThat(request(path, "", null).getStatus()).isEqualTo(200);
    }

    @Test
    void emptyKeyFailsFast() {
        assertThatThrownBy(() -> new ApiKeyFilter("")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ApiKeyFilter(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failedAttemptsLogPathAndHeaderPresenceWithoutKey() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ApiKeyFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            request("/api/convert", "", "synthetic-secret-value");
            request("/api/convert", "", null);
            assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(2);
            assertThat(appender.list.get(0).getFormattedMessage()).contains("/api/convert", "header_present=true")
                    .doesNotContain("synthetic-secret-value");
            assertThat(appender.list.get(1).getFormattedMessage()).contains("header_present=false");
            for (var event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain("synthetic-secret-value", "secret-key");
                assertThat(event.getArgumentArray()).doesNotContain("synthetic-secret-value", "secret-key");
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
