package com.teamwork.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;

class MySqlIsolationTest {
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    static class DatabaseOnly {}

    @Test
    void anExistingTeamIsNeitherReusedNorDeleted() {
        try (var fixture = start()) {
            var existing = new JdbcTemplate(fixture.getBean(DataSource.class));
            String initial = existing.queryForObject("SELECT DATABASE()", String.class);
            // Do not seed anything if the test bootstrap is absent or misconfigured.
            assertTrue(initial.matches("teamwork_it_[0-9a-f]{32}"), "Expected a disposable schema");
            existing.update("""
                    INSERT INTO account (username, password_hash, display_name, created_at)
                    VALUES ('seedowner', 'synthetic', 'Owner', NOW(3))
                    """);
            existing.update("""
                    INSERT INTO team (name, invite_code, created_by, owner_id, created_at)
                    SELECT 'Existing team', 'A1234', id, id, NOW(3) FROM account WHERE username = 'seedowner'
                    """);

            String url = fixture.getEnvironment().getRequiredProperty("spring.datasource.url");
            String isolated;
            try (var run = start("--spring.datasource.url=" + url, "--spring.datasource.hikari.jdbc-url=" + url,
                    "--spring.flyway.url=" + url, "--spring.flyway.default-schema=" + initial,
                    "--spring.flyway.schemas=" + initial, "--spring.flyway.init-sqls=USE " + initial,
                    "--spring.datasource.hikari.schema=" + initial,
                    "--spring.datasource.hikari.connection-init-sql=USE " + initial)) {
                var fresh = new JdbcTemplate(run.getBean(DataSource.class));
                isolated = fresh.queryForObject("SELECT DATABASE()", String.class);
                assertNotEquals(initial, isolated);
                assertEquals(0, fresh.queryForObject("SELECT COUNT(*) FROM team", Integer.class));
            }

            assertEquals("Existing team", existing.queryForObject("SELECT name FROM team", String.class));
            assertEquals(0, existing.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = ?", Integer.class, isolated));
        }
    }

    private ConfigurableApplicationContext start(String... args) {
        return new SpringApplicationBuilder(DatabaseOnly.class).web(WebApplicationType.NONE)
                .registerShutdownHook(false).run(args);
    }
}
