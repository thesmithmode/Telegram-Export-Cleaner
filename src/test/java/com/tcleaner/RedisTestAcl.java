package com.tcleaner;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;

import static org.assertj.core.api.Assertions.assertThat;

public final class RedisTestAcl {
    private RedisTestAcl() { }

    public static void deleteUser(String username) {
        var client = RedisClient.create(RedisURI.create(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT"))));
        try (var connection = client.connect()) {
            assertThat(connection.sync().aclDeluser(username)).isEqualTo(1L);
        } finally {
            client.shutdown();
        }
    }
}
