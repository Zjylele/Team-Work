package com.teamwork.backend;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import javax.sql.DataSource;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MultiTeamUpgradeTest {
    @ImportAutoConfiguration(DataSourceAutoConfiguration.class)
    static class DatabaseOnly {}

    @Test
    void existingTeamMemberAndProjectSurviveUpgradeAndAnotherTeamCanBeAdded() {
        try (var context = new SpringApplicationBuilder(DatabaseOnly.class)
                .web(WebApplicationType.NONE).registerShutdownHook(false).run()) {
            DataSource dataSource = context.getBean(DataSource.class);
            var db = new JdbcTemplate(dataSource);
            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                    .target("18").load().migrate();
            long owner = insertId(db, """
                    INSERT INTO account(username,password_hash,display_name,created_at)
                    VALUES ('owner18','synthetic','Original owner',NOW(3))
                    """);
            long firstTeam = insertId(db, """
                    INSERT INTO team(name,invite_code,created_by,created_at)
                    VALUES ('Existing team','OLD18',?,NOW(3))
                    """, owner);
            long firstMember = insertId(db, """
                    INSERT INTO team_member(team_id,account_id,role,created_at)
                    VALUES (?,?,'CREATOR',NOW(3))
                    """, firstTeam, owner);
            long firstProject = insertId(db, """
                    INSERT INTO project(team_id,name,created_at,visibility,owner_id)
                    VALUES (?,'Preserved project',NOW(3),'PRIVATE',?)
                    """, firstTeam, owner);

            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
            assertEquals(owner, db.queryForObject("SELECT created_by FROM team WHERE id=?", Long.class, firstTeam));
            assertEquals(owner, db.queryForObject("SELECT owner_id FROM team WHERE id=?", Long.class, firstTeam));
            assertEquals(Boolean.TRUE, db.queryForObject("SELECT legacy_agent_defaults FROM team WHERE id=?", Boolean.class, firstTeam));
            assertEquals("OLD18", db.queryForObject("SELECT invite_code FROM team WHERE id=?", String.class, firstTeam));
            assertEquals("CREATOR", db.queryForObject("SELECT role FROM team_member WHERE id=?", String.class, firstMember));
            assertEquals(firstTeam, db.queryForObject("SELECT team_id FROM project WHERE id=?", Long.class, firstProject));
            assertEquals(owner, db.queryForObject("SELECT owner_id FROM project WHERE id=?", Long.class, firstProject));
            assertEquals("PRIVATE", db.queryForObject("SELECT visibility FROM project WHERE id=?", String.class, firstProject));

            long secondOwner = insertId(db, """
                    INSERT INTO account(username,password_hash,display_name,created_at)
                    VALUES ('newowner','synthetic','New owner',NOW(3))
                    """);
            long secondTeam = insertId(db, """
                    INSERT INTO team(name,invite_code,created_by,owner_id,created_at)
                    VALUES ('New team','NEW19',?,?,NOW(3))
                    """, secondOwner, secondOwner);
            assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM team", Integer.class));
            assertEquals(Boolean.FALSE, db.queryForObject("SELECT legacy_agent_defaults FROM team WHERE id=?", Boolean.class, secondTeam));
            assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> db.update("""
                    INSERT INTO team_member(team_id,account_id,role,created_at)
                    VALUES (?,?,'MEMBER',NOW(3))
                    """, secondTeam, owner));
        }
    }

    private static long insertId(JdbcTemplate db, String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i=0; i<args.length; i++) statement.setObject(i+1, args[i]);
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }
}
