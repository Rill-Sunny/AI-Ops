package com.agentops.aiopsagent.api;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@Profile("api")
public class ApiConfiguration implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer {
    @Override
    public void configureContentNegotiation(org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer config) {
        config.defaultContentType(org.springframework.http.MediaType.APPLICATION_JSON);
    }
    @Bean(destroyMethod = "close")
    HikariDataSource agentDataSource(Environment env) {
        var config = new HikariConfig();
        config.setJdbcUrl(env.getRequiredProperty("agent.database.url"));
        config.setUsername(env.getRequiredProperty("agent.database.username"));
        config.setPassword(env.getRequiredProperty("agent.database.password"));
        config.setMaximumPoolSize(8);
        config.setConnectionTimeout(5000);
        var source = new HikariDataSource(config);
        try {
            Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .cleanDisabled(true).load().migrate();
            return source;
        } catch (RuntimeException failure) {
            source.close();
            throw failure;
        }
    }

    @Bean JdbcTemplate agentJdbc(HikariDataSource source) { return new JdbcTemplate(source); }
    @Bean TransactionTemplate agentTransactions(HikariDataSource source) {
        var template = new TransactionTemplate(new DataSourceTransactionManager(source));
        template.setIsolationLevelName("ISOLATION_READ_COMMITTED");
        template.setTimeout(10);
        return template;
    }
    @Bean JsonMapper apiJsonMapper() {
        var factory = JsonFactory.builder().streamReadConstraints(StreamReadConstraints.builder()
                .maxDocumentLength(2_000_000).maxStringLength(1_000_000).maxNestingDepth(40).build()).build();
        return JsonMapper.builder(factory).enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    }
}
