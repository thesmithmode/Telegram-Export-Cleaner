package com.tcleaner.bot;

import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import java.nio.file.Path;
import java.util.Map;
import java.time.Instant;

/** Real SQLite access and the production JPA user repository for producer tests. */
final class ExportJobProducerTestDatabase implements AutoCloseable {
    final JdbcTemplate jdbc;
    final ExportAccess access;
    final BotUserUpserter users;
    private final LocalContainerEntityManagerFactoryBean entityManagerFactory;

    ExportJobProducerTestDatabase(Path folder) {
        jdbc = RecapPassesTest.database(folder);
        access = new ExportAccess(jdbc);
        entityManagerFactory = new LocalContainerEntityManagerFactoryBean();
        entityManagerFactory.setDataSource(jdbc.getDataSource());
        entityManagerFactory.setManagedTypes(PersistenceManagedTypes.of(BotUser.class.getName(),
                com.tcleaner.dashboard.domain.Chat.class.getName(),
                com.tcleaner.dashboard.domain.ExportEvent.class.getName(),
                com.tcleaner.dashboard.domain.ChatSubscription.class.getName()));
        entityManagerFactory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        entityManagerFactory.setJpaPropertyMap(Map.of(
                "hibernate.dialect", "org.hibernate.community.dialect.SQLiteDialect",
                "hibernate.hbm2ddl.auto", "create"));
        entityManagerFactory.afterPropertiesSet();
        var entityManager = SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory.getObject());
        users = new BotUserUpserter(new JpaRepositoryFactory(entityManager).getRepository(BotUserRepository.class));
    }

    com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService ingestion() {
        var manager = entityManagerFactory.getObject();
        var entityManager = SharedEntityManagerCreator.createSharedEntityManager(manager);
        var repositories = new JpaRepositoryFactory(entityManager);
        var chats = new com.tcleaner.dashboard.service.ingestion.ChatUpserter(
                repositories.getRepository(com.tcleaner.dashboard.repository.ChatRepository.class));
        var subscriptions = new com.tcleaner.dashboard.service.subscription.SubscriptionService(
                repositories.getRepository(com.tcleaner.dashboard.repository.ChatSubscriptionRepository.class));
        var target = new com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService(
                repositories.getRepository(com.tcleaner.dashboard.repository.ExportEventRepository.class),
                users, chats, subscriptions,
                new com.tcleaner.dashboard.service.stats.StatsCacheInvalidator(
                        new org.springframework.cache.concurrent.ConcurrentMapCacheManager()));
        var proxy = new org.springframework.aop.framework.ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                new org.springframework.orm.jpa.JpaTransactionManager(manager),
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return (com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService) proxy.getProxy();
    }

    void setPreferences(long userId, String language, boolean preserveLinks) {
        var entityManager = entityManagerFactory.getObject().createEntityManager();
        try {
            entityManager.getTransaction().begin();
            entityManager.persist(BotUser.builder().botUserId(userId).firstSeen(Instant.now())
                    .lastSeen(Instant.now()).language(language).preserveLinks(preserveLinks).build());
            entityManager.getTransaction().commit();
        } finally {
            entityManager.close();
        }
    }

    void grantHistory(long userId) {
        jdbc.update("INSERT INTO export_premium(owner, actor) VALUES (?, ?)", userId, "test");
    }

    @Override
    public void close() {
        entityManagerFactory.destroy();
    }
}
