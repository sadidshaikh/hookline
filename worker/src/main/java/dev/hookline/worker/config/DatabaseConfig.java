package dev.hookline.worker.config;

import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The database transaction manager, declared explicitly: Spring Boot only creates one when no other transaction
 * manager exists, and the worker also has a Kafka one for fan-out. Primary, so database work never picks up the
 * Kafka manager by accident.
 */
@Configuration
public class DatabaseConfig {

    @Bean
    @Primary
    JdbcTransactionManager transactionManager(DataSource dataSource) {
        return new JdbcTransactionManager(dataSource);
    }

    @Bean
    TransactionTemplate transactionTemplate(JdbcTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }
}
