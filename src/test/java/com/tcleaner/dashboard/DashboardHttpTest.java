package com.tcleaner.dashboard;

import org.springframework.boot.test.context.SpringBootTest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "telegram.bot.token=",
        "spring.data.redis.host=${TEC_TEST_REDIS_HOST}",
        "spring.data.redis.port=${TEC_TEST_REDIS_PORT}",
        "spring.data.redis.database=13"})
public @interface DashboardHttpTest {
}
