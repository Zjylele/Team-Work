package com.teamwork.backend.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "team-work.agent.endpoint=https://fixture.invalid/v1",
        "team-work.agent.model=legacy-local-fixture",
        "team-work.agent.api-key=synthetic-test-only",
        "TEAM_WORK_DRAFT_APPROVED=true", "TEAM_WORK_DRAFT_EXTERNAL=true"
})
@AutoConfigureMockMvc
@Transactional
class ModelTeamIsolationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired CurrentAccount account;
    @Autowired ModelSettings settings;
    @Autowired ObjectMapper json;

    @Test
    void newTeamDoesNotInheritTheDeploymentModelOrExternalConsent() throws Exception {
        var owner = newTeam("newmodeltenant");
        mvc.perform(get("/api/agent/settings").session(owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.legacy").value(false))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.documentAvailable").value(false))
                .andExpect(jsonPath("$.draftApproved").value(false))
                .andExpect(jsonPath("$.draftExternal").value(false));
    }

    @Test
    void migratedTeamRetainsItsLegacyModelAndPolicy() throws Exception {
        var owner = newTeam("oldmodeltenant");
        db.update("UPDATE team SET legacy_agent_defaults=TRUE WHERE name=?", "oldmodeltenant");
        mvc.perform(get("/api/agent/settings").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.legacy").value(true))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.draftApproved").value(true))
                .andExpect(jsonPath("$.draftExternal").value(true));
    }

    @Test
    void aNewMembershipForTheSameAccountAndTeamCannotUseAnOlderCallScope() throws Exception {
        String username = "sameownernewmembership";
        newTeam(username);
        authorize(username, () -> {
            var member = account.requireMember();
            var original = AgentMembershipScope.capture(member);
            db.update("UPDATE team SET legacy_agent_defaults=TRUE WHERE id=?", member.getTeamId());
            db.update("DELETE FROM team_member WHERE id=?", member.getId());
            db.update("INSERT INTO team_member (team_id,account_id,role,created_at) VALUES (?,?,'CREATOR',NOW(3))",
                    member.getTeamId(),member.getAccountId());
            assertEquals(409, assertThrows(ApiException.class,
                    () -> original.call(() -> settings.forCall("DOCUMENT"))).getStatus());
        });
    }

    @Test
    void telemetryForAnAlreadyStartedCallStaysWithItsOriginAfterATeamChange() throws Exception {
        String username = "oldmodelcall";
        newTeam(username);
        newTeam("newmodelcall");
        long otherTeam = db.queryForObject("SELECT id FROM team WHERE name='newmodelcall'", Long.class);
        authorize(username, () -> {
            var member = account.requireMember();
            var original = AgentMembershipScope.capture(member);
            db.update("UPDATE team_member SET team_id=?,role='MEMBER' WHERE id=?", otherTeam, member.getId());
            original.call(() -> {
                settings.recordCall("COMMAND", "fixture", true, 1);
                return null;
            });
            assertEquals(member.getTeamId(), db.queryForObject(
                    "SELECT team_id FROM agent_model_call WHERE account_id=?", Long.class, member.getAccountId()));
        });
    }

    @Test
    void leavingAndRejoiningRevokesPendingWorkButRetainsFinishedReceipts() throws Exception {
        var owner = newTeam("ownerofretainedwork");
        var teamInfo = json.readTree(mvc.perform(get("/api/team").session(owner)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        long team = teamInfo.get("id").asLong();
        String inviteForm = "{\"code\":\"%s\"}".formatted(teamInfo.get("inviteCode").asText());
        var member = register("memberwithpendingworkflow");
        long actor = db.queryForObject("SELECT id FROM account WHERE username='memberwithpendingworkflow'", Long.class);
        mvc.perform(post("/api/team/join").session(member).with(csrf()).contentType("application/json").content(inviteForm))
                .andExpect(status().isOk());

        String run = seedRun(team, actor, "QUESTION");
        String receipt = seedRun(team, actor, "DONE");
        db.update("INSERT INTO agent_conversation (team_id,actor_id,page_project_id,latest_run_id) VALUES (?,?,0,?)",
                team, actor, run);
        String draft = seedDraft(team, actor, "EDITING");
        String submittedDraft = seedDraft(team, actor, "SUBMITTED");
        String batch = seedBatch(team, actor, null);
        String submittedBatch = seedBatch(team, actor, 1L);

        mvc.perform(post("/api/team/leave").session(member).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(post("/api/team/join").session(member).with(csrf()).contentType("application/json").content(inviteForm))
                .andExpect(status().isOk());

        mvc.perform(get("/api/agent/runs/" + run).session(member)).andExpect(status().isNotFound());
        mvc.perform(get("/api/agent/runs/" + receipt).session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));
        assertEquals(0, db.queryForObject("""
                SELECT COUNT(*) FROM agent_conversation
                WHERE team_id=? AND actor_id=? AND latest_run_id IS NOT NULL
                """, Integer.class, team, actor));
        assertTrue(db.queryForObject("SELECT revoked_at IS NOT NULL FROM agent_draft WHERE id=?", Boolean.class, draft));
        assertTrue(db.queryForObject("SELECT revoked_at IS NULL FROM agent_draft WHERE id=?", Boolean.class, submittedDraft));
        assertTrue(db.queryForObject("SELECT revoked_at IS NOT NULL FROM agent_batch WHERE id=?", Boolean.class, batch));
        assertTrue(db.queryForObject("SELECT revoked_at IS NULL FROM agent_batch WHERE id=?", Boolean.class, submittedBatch));
    }

    private String seedRun(long team, long actor, String status) {
        String id = UUID.randomUUID().toString();
        String result = json.writeValueAsString(new AgentResult(status,"Synthetic fixture",List.of(),List.of()));
        db.update("""
                INSERT INTO agent_run(team_id,actor_id,request_id,page_project_id,request_hash,reference_date,
                                      attempt,status,result_json)
                VALUES (?,?,?,0,'fixture',CURRENT_DATE,?,?,?)
                """, team, actor, id, UUID.randomUUID().toString(), status, result);
        return id;
    }

    private String seedDraft(long team, long actor, String status) {
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO agent_draft(id,team_id,actor_id,version,status,synthetic,external_model,
                                        data_json,preview_json,preview_date,expires_at)
                VALUES (?,?,?,1,?,TRUE,FALSE,'{}','{}',CURRENT_DATE,DATE_ADD(NOW(),INTERVAL 1 DAY))
                """, id, team, actor, status);
        return id;
    }

    private String seedBatch(long team, long actor, Long project) {
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO agent_batch(id,team_id,actor_id,version,snapshot,project_id,expires_at)
                VALUES (?,?,?,1,'{}',?,DATE_ADD(NOW(),INTERVAL 1 DAY))
                """, id, team, actor, project);
        return id;
    }

    private void authorize(String username, Runnable run) {
        var previous = SecurityContextHolder.getContext();
        var auth = SecurityContextHolder.createEmptyContext();
        auth.setAuthentication(new UsernamePasswordAuthenticationToken(username, null, java.util.List.of()));
        SecurityContextHolder.setContext(auth);
        try { run.run(); } finally { SecurityContextHolder.setContext(previous); }
    }

    private MockHttpSession newTeam(String username) throws Exception {
        MockHttpSession session = register(username);
        mvc.perform(post("/api/team").session(session).with(csrf()).contentType("application/json")
                .content("{\"name\":\"%s\"}".formatted(username))).andExpect(status().isOk());
        return session;
    }

    private MockHttpSession register(String username) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/register").with(csrf())
                .contentType("application/json")
                .content("{\"username\":\"%s\",\"displayName\":\"Test account\",\"password\":\"synthetic-test-only\"}".formatted(username)))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }
}
