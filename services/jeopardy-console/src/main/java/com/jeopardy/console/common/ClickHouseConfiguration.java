package com.jeopardy.console.common;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * ClickHouse for analytics reads (spec 005, FR-063): short timeouts and a circuit breaker so a slow ClickHouse never
 * holds the console. The console is same-origin with its UI, so there is no CORS configuration any more.
 */
@Configuration
public class ClickHouseConfiguration {

    @Bean(name = "clickhouseDataSource")
    public DataSource clickhouseDataSource(
            @Value("${jeopardy.datasources.clickhouse.url}") String url,
            @Value("${jeopardy.datasources.clickhouse.username}") String username,
            @Value("${jeopardy.datasources.clickhouse.password}") String password,
            @Value("${jeopardy.datasources.clickhouse.maximum-pool-size:10}") int maxPool) {
        String effectiveUrl = url != null ? url.trim() : "";
        effectiveUrl = appendQueryParamIfAbsent(effectiveUrl, "retry", "0");
        effectiveUrl = appendQueryParamIfAbsent(effectiveUrl, "failover", "0");
        effectiveUrl = appendQueryParamIfAbsent(effectiveUrl, "socket_timeout", "2500");
        effectiveUrl = appendQueryParamIfAbsent(effectiveUrl, "connect_timeout", "1500");
        effectiveUrl = appendQueryParamIfAbsent(effectiveUrl, "max_execution_time", "3");
        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("jeopardy-clickhouse-pool");
        cfg.setJdbcUrl(effectiveUrl);
        cfg.setUsername(username);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(maxPool);
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(1500L);
        cfg.setMaxLifetime(180_000L);
        cfg.setIdleTimeout(60_000L);
        cfg.setKeepaliveTime(45_000L);
        cfg.setInitializationFailTimeout(-1L);
        cfg.setConnectionTestQuery("SELECT 1");
        return new HikariDataSource(cfg);
    }

    private static String appendQueryParamIfAbsent(String url, String key, String value) {
        if (url.contains(key + "=")) {
            return url;
        }
        String separator = url.contains("?") ? "&" : "?";
        return url + separator + key + "=" + value;
    }

    @Bean(name = "clickhouseJdbc")
    public NamedParameterJdbcTemplate clickhouseJdbc(
            @Qualifier("clickhouseDataSource") DataSource ds) {
        return new NamedParameterJdbcTemplate(ds);
    }
}
