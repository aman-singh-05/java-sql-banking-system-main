package com.banking.txn.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

public final class DatabaseConfig {
    private static HikariDataSource dataSource;

    private DatabaseConfig() {
    }

    public static synchronized DataSource getDataSource(String url, String user, String pass, int poolSize) {
        if (dataSource == null || dataSource.isClosed()) {
            HikariConfig cfg = new HikariConfig();
            cfg.setJdbcUrl(url);
            cfg.setUsername(user);
            cfg.setPassword(pass);
            cfg.setMaximumPoolSize(poolSize);
            cfg.setAutoCommit(false);
            cfg.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            dataSource = new HikariDataSource(cfg);
        }
        return dataSource;
    }

    public static synchronized void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}