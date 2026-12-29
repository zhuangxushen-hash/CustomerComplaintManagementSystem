package com.tencent.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.tencent.config.FinanceArchiveDbProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * 会话内容存储（MySQL）数据源装配。
 * <p>仅在 {@code wework.finance.archive-db.enabled=true} 时装配 DataSource 与 JdbcTemplate，
 * 未启用时这些 Bean 不存在，现有基于文件的敏感词告警 / SLA 完全不受影响。</p>
 */
@Configuration
@RequiredArgsConstructor
@EnableConfigurationProperties(FinanceArchiveDbProperties.class)
@ConditionalOnProperty(prefix = "wework.finance.archive-db", name = "enabled", havingValue = "true")
public class ArchiveDbConfig {

    private final FinanceArchiveDbProperties properties;

    @Bean
    public DataSource archiveDataSource() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("archive-mysql");
        config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        config.setJdbcUrl(properties.getUrl());
        config.setUsername(properties.getUsername());
        config.setPassword(properties.getPassword());
        config.setMinimumIdle(properties.getInitialSize());
        config.setMaximumPoolSize(properties.getMaxPoolSize());
        config.setConnectionTimeout(5_000);
        config.setValidationTimeout(3_000);
        config.setIdleTimeout(60_000);
        config.setMaxLifetime(1_800_000);
        config.setInitializationFailTimeout(1);
        return new HikariDataSource(config);
    }

    @Bean
    public JdbcTemplate archiveJdbcTemplate(DataSource archiveDataSource) {
        return new JdbcTemplate(archiveDataSource);
    }
}