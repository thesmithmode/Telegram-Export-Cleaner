package com.tcleaner.bot;

import okhttp3.MediaType;
import okhttp3.RequestBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DeadlineTelegramClientBodyTest {
    @Test
    void outgoingBodyRetainsContentAndIsNeverReplayable() throws Exception {
        var original = RequestBody.create("fixture", MediaType.get("text/plain"));
        var body = DeadlineTelegramClient.oneShot(original);
        var buffer = new Buffer();
        body.writeTo(buffer);
        assertThat(body.isOneShot()).isTrue();
        assertThat(body.contentLength()).isEqualTo(original.contentLength());
        assertThat(body.contentType()).isEqualTo(original.contentType());
        assertThat(buffer.readUtf8()).isEqualTo("fixture");
    }
}
