package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BotQueueDeliveryTest extends ExportJobProducerRedisFixture {
    @Test
    void optionalPositionReadFailureDoesNotLoseAnAlreadyAcceptedExport() {
        String task = producer.enqueue(userId, userId, "@fixture");
        taskIds.add(task);
        String username = "tec_test_" + namespace;
        String password = UUID.randomUUID().toString();
        redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL",
                bytes("SETUSER"), bytes(username), bytes("reset"), bytes("on"), bytes(">" + password),
                bytes("~*"), bytes("+@all"), bytes("-eval"), bytes("-evalsha")));
        try {
            var config = new RedisStandaloneConfiguration(System.getenv("TEC_TEST_REDIS_HOST"),
                    Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")));
            config.setUsername(username);
            config.setPassword(password);
            var deniedFactory = new LettuceConnectionFactory(config);
            deniedFactory.afterPropertiesSet();
            try {
                var deniedRedis = new StringRedisTemplate(deniedFactory);
                deniedRedis.afterPropertiesSet();
                var deniedProducer = producer(deniedRedis, queueName, statsStreamKey);
                assertThatThrownBy(() -> deniedProducer.getUserQueuePosition(task)).isInstanceOf(DataAccessException.class);
                var session = new UserSession();
                session.setState(UserSession.State.AWAITING_DATE_CHOICE);
                session.setChatId("@fixture");
                session.setChatDisplay("@fixture");
                var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
                String queueInfo = AcceptedExport.queueInfo(session, task, deniedProducer,
                        new QueueDisplayBuilder(i18n), BotLanguage.EN);
                assertThat(queueInfo).isEmpty();
                assertThat(session.getState()).isEqualTo(UserSession.State.IDLE);
                assertThat(i18n.msg(BotLanguage.EN, "bot.task.accepted", task, "@fixture", "", queueInfo))
                        .contains(task);
                assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(task);
                assertThat(redis.opsForList().size(queueName)).isEqualTo(1);
                var client = new OkHttpTelegramClient("test-token", new TelegramUrl("http", "127.0.0.1", 1, false));
                var messenger = new BotMessenger(client, "test-token");
                ExportBotCommandHandler.registerQueueCard(producer, messenger, task, userId, 7);
                assertThat(producer.getQueueMessageRef(task))
                        .isEqualTo(new ExportJobProducer.QueueMessageRef(userId, 7));
                assertThat(session.getState()).isEqualTo(UserSession.State.IDLE);
            } finally {
                deniedFactory.destroy();
            }
        } finally {
            redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL", bytes("DELUSER"), bytes(username)));
        }
    }
}
