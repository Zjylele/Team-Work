package com.teamwork.backend;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.net.URI;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

/** Test classpath only. Isolate even contexts whose tests intentionally commit transactions. */
public final class IsolatedMySql implements ApplicationContextInitializer<GenericApplicationContext> {
    @Override
    public void initialize(GenericApplicationContext context) {
        var env = context.getEnvironment();
        String input = env.getRequiredProperty("spring.datasource.url");
        String username = env.getRequiredProperty("spring.datasource.username");
        String password = env.getRequiredProperty("spring.datasource.password");
        String schema = "teamwork_it_" + UUID.randomUUID().toString().replace("-", "");
        String server = jdbcUrl(input, "");
        String target = jdbcUrl(input, schema);

        // Exclusive creation: never claim or clean up a database that was already there.
        try {
            execute(server, username, password, "CREATE DATABASE " + schema + " CHARACTER SET utf8mb4");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot create an isolated MySQL test database. "
                    + "Check test credentials and grants on teamwork_it_*; not falling back to a shared database.", e);
        }
        // Registered before the pools, so Spring closes them first, including on failed refresh.
        context.getDefaultListableBeanFactory().registerDisposableBean(schema,
                () -> execute(server, username, password, "DROP DATABASE " + schema));
        env.getPropertySources().addFirst(new MapPropertySource("isolatedMySql", Map.ofEntries(
                Map.entry("spring.datasource.url", target),
                Map.entry("spring.datasource.hikari.jdbc-url", target),
                Map.entry("spring.datasource.hikari.catalog", schema),
                Map.entry("spring.datasource.hikari.schema", schema),
                Map.entry("spring.datasource.hikari.connection-init-sql", ""),
                Map.entry("spring.datasource.hikari.minimum-idle", 1),
                Map.entry("spring.flyway.url", target),
                Map.entry("spring.flyway.user", username),
                Map.entry("spring.flyway.password", password),
                Map.entry("spring.flyway.default-schema", schema),
                Map.entry("spring.flyway.schemas", schema),
                Map.entry("spring.flyway.init-sqls", ""))));
    }

    private static String jdbcUrl(String input, String schema) {
        if (!input.startsWith("jdbc:mysql://")) {
            throw new IllegalArgumentException("Tests require a single-host jdbc:mysql:// URL");
        }
        URI uri = URI.create(input.substring("jdbc:".length()));
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Use one MySQL host and configure test credentials separately");
        }
        // Match the project's UTC+8 clock on both sides, even on a UTC/PST server with no zone tables.
        var url = new StringBuilder("jdbc:mysql://").append(uri.getRawAuthority()).append('/').append(schema)
                .append("?connectionTimeZone=%2B08:00&forceConnectionTimeZoneToSession=true");
        String query = uri.getRawQuery();
        if (query != null && !query.isEmpty()) {
            for (String option : query.split("&")) {
                if (option.matches("(?i)(serverTimezone|connectionTimeZone|forceConnectionTimeZoneToSession"
                        + "|createDatabaseIfNotExist)=.*")) {
                    continue;
                }
                // Never forward alternate database, user, init SQL or driver configuration overrides.
                if (!option.matches("(?i)(characterEncoding|useUnicode|useSSL|sslMode|requireSSL"
                        + "|verifyServerCertificate|allowPublicKeyRetrieval|socketTimeout|connectTimeout"
                        + "|rewriteBatchedStatements)=.*")) {
                    throw new IllegalArgumentException("Unsupported MySQL test URL option; see the backend README");
                }
                url.append('&').append(option);
            }
        }
        return url.toString();
    }

    private static void execute(String url, String user, String password, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
