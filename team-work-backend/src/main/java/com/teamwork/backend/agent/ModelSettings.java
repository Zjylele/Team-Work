package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import com.teamwork.backend.team.TeamMember;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class ModelSettings {
    private static final Set<String> SCENES = Set.of("DEFAULT", "COMMAND", "DOCUMENT");
    private static final Set<String> PROTOCOLS = Set.of("OPENAI", "ANTHROPIC", "GEMINI");
    private final JdbcTemplate db;
    private final CurrentAccount current;
    private final ModelCredentials credentials;
    private final ModelTransport transport;
    private final Policy legacyDefaults;
    private static final Policy SAFE_DEFAULTS = new Policy(true, false, false);
    private final ModelTarget legacy;

    ModelSettings(JdbcTemplate db, CurrentAccount current, ModelCredentials credentials, ModelTransport transport,
                  @Value("${team-work.agent.endpoint:${TEAM_WORK_AGENT_ENDPOINT:}}") String endpoint,
                  @Value("${team-work.agent.model:${TEAM_WORK_AGENT_MODEL:}}") String model,
                  @Value("${team-work.agent.api-key:${TEAM_WORK_AGENT_API_KEY:}}") String apiKey,
                  @Value("${TEAM_WORK_DRAFT_APPROVED:false}") boolean approved,
                  @Value("${TEAM_WORK_DRAFT_EXTERNAL:false}") boolean external) {
        this.db = db;
        this.current = current;
        this.credentials = credentials;
        this.transport = transport;
        legacyDefaults = new Policy(true, approved, approved && external);
        legacy = endpoint.isBlank() || model.isBlank() || apiKey.isBlank() ? null
                : new ModelTarget("OPENAI", endpoint.strip(), model.strip(), apiKey.strip(), 20);
    }

    record Status(boolean admin, boolean enabled, boolean available) {}

    Status status() {
        var member = actor(false);
        var team = configuration(member.getTeamId());
        return new Status(TeamMember.CREATOR.equals(member.getRole()), team.policy().enabled(),
                resolve(member.getTeamId(), "COMMAND", team) != null);
    }

    boolean enabled() { return currentPolicy().enabled(); }

    boolean draftApproved() { return currentPolicy().draftApproved(); }

    Policy currentPolicy() { return configuration(actor(false).getTeamId()).policy(); }

    TeamMember actor(boolean owner) {
        var origin = AgentMembershipScope.boundOrNull();
        if (origin == null) return owner ? current.requireCreator() : current.requireMember();
        if (origin.accountId() != current.requireAccount().getId()) throw AgentMembershipScope.changed();
        // An exact JDBC load does not inherit any earlier MyBatis read cached in the transaction.
        var member = db.query("""
                SELECT id,team_id,account_id,role FROM team_member WHERE id=? AND team_id=? AND account_id=?
                """, ModelSettings::readMember, origin.membershipId(), origin.teamId(), origin.accountId())
                .stream().findFirst().orElseThrow(AgentMembershipScope::changed);
        if (owner && !TeamMember.CREATOR.equals(member.getRole()))
            throw new ApiException(403, "只有创建者可以执行该操作");
        return member;
    }

    private static TeamMember readMember(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        var member = new TeamMember();
        member.setId(rs.getLong(1));
        member.setTeamId(rs.getLong(2));
        member.setAccountId(rs.getLong(3));
        member.setRole(rs.getString(4));
        return member;
    }

    // Use the lifecycle's account -> team -> membership order. Shared locks keep the
    // membership alive during writes without serializing unrelated requests or network I/O.
    TeamMember lockActor(TeamMember expected, boolean owner) {
        return lockActor(expected, owner, false);
    }

    private TeamMember lockActor(TeamMember expected, boolean owner, boolean teamWrite) {
        AgentMembershipScope scope = AgentMembershipScope.capture(expected);
        var origin = AgentMembershipScope.boundOrNull();
        if (origin != null) origin.requireSame(expected);
        db.queryForObject("SELECT id FROM account WHERE id=? FOR SHARE", Long.class, scope.accountId());
        Long teamOwner = db.queryForObject("SELECT owner_id FROM team WHERE id=?"
                + (teamWrite ? " FOR UPDATE" : " FOR SHARE"), Long.class, scope.teamId());
        TeamMember locked = db.query("""
                SELECT id,team_id,account_id,role FROM team_member
                WHERE id=? AND team_id=? AND account_id=? FOR SHARE
                """, ModelSettings::readMember, scope.membershipId(), scope.teamId(), scope.accountId()).stream().findFirst()
                .orElseThrow(AgentMembershipScope::changed);
        if (owner && (!TeamMember.CREATOR.equals(locked.getRole()) || !teamOwner.equals(locked.getAccountId())))
            throw new ApiException(403, "只有创建者可以执行该操作");
        return locked;
    }

    // Read consent and destination from the same committed snapshot. Network I/O never
    // runs under the transaction, and the originally captured scope is never replaced.
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public ModelTarget forCall(String scene) {
        long teamId = actor("DOCUMENT".equals(scene)).getTeamId();
        TeamConfiguration team = configuration(teamId);
        Policy rules = team.policy();
        if ("DOCUMENT".equals(scene) && (!rules.draftApproved() || !rules.draftExternal())) return null;
        return resolve(teamId, scene, team);
    }

    ModelTarget resolve(String scene) {
        long team = actor(false).getTeamId();
        return resolve(team, scene, configuration(team));
    }

    private ModelTarget resolve(long teamId, String scene, TeamConfiguration team) {
        if (!team.policy().enabled()) return null;
        var rows = db.query("""
                SELECT p.*, b.model AS bound_model FROM agent_model_binding b
                JOIN agent_model_provider p ON p.team_id=b.team_id AND p.id=b.provider_id
                WHERE b.team_id=? AND b.scene IN (?, 'DEFAULT')
                ORDER BY CASE WHEN b.scene=? THEN 0 ELSE 1 END LIMIT 1
                """, (rs, row) -> new Resolved(readProvider(rs), rs.getString("bound_model")), teamId, scene, scene);
        if (rows.isEmpty()) {
            return team.legacy() ? legacy : null;
        }
        Resolved selected = rows.getFirst();
        if (!selected.provider().view().enabled()) {
            return null;
        }
        try {
            return selected.provider().target(teamId, selected.model(), credentials);
        } catch (ApiException unavailable) {
            return null;
        }
    }

    void recordCall(String scene, String model, boolean success, long latencyMs) {
        AgentMembershipScope origin = AgentMembershipScope.boundOrNull();
        if (origin == null) origin = AgentMembershipScope.capture(current.requireMember());
        db.update("""
                INSERT INTO agent_model_call(team_id,account_id,scene,model,success,latency_ms)
                VALUES (?,?,?,?,?,?)
                """, origin.teamId(), origin.accountId(), scene, model, success, latencyMs);
    }

    @Transactional(readOnly = true)
    Snapshot snapshot() {
        TeamMember member = actor(false);
        boolean admin = TeamMember.CREATOR.equals(member.getRole());
        long teamId = member.getTeamId();
        TeamConfiguration team = configuration(teamId);
        Policy policy = team.policy();
        List<Provider> providers = admin ? db.query("""
                SELECT * FROM agent_model_provider WHERE team_id=? ORDER BY id
                """, (rs, row) -> readProvider(rs).view(), teamId) : List.of();
        Map<String, Binding> bindings = new LinkedHashMap<>();
        if (admin) {
            db.query("SELECT scene,provider_id,model FROM agent_model_binding WHERE team_id=?", rs -> {
                bindings.put(rs.getString("scene"), new Binding(rs.getLong("provider_id"), rs.getString("model")));
            }, teamId);
        }
        String callFilter = admin ? "WHERE team_id=?" : "WHERE team_id=? AND account_id=?";
        Object[] args = admin ? new Object[]{teamId} : new Object[]{teamId, member.getAccountId()};
        List<Call> calls = db.query("""
                SELECT scene,model,success,latency_ms,created_at FROM agent_model_call
                """ + callFilter + " ORDER BY id DESC LIMIT 50", (rs, row) -> new Call(rs.getString(1),
                rs.getString(2), rs.getBoolean(3), rs.getLong(4), rs.getObject(5, LocalDateTime.class)), args);
        boolean available = resolve(teamId, "COMMAND", team) != null;
        boolean documentAvailable = resolve(teamId, "DOCUMENT", team) != null;
        return new Snapshot(admin, policy.enabled(), available, documentAvailable, admin && credentials.ready(), admin && team.legacy() && legacy != null,
                policy.draftApproved(), policy.draftExternal(), providers, bindings, calls);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void update(Update request) {
        long teamId = lockTeam();
        if (request.enabled() == null || request.draftApproved() == null || request.draftExternal() == null
                || request.bindings() == null || !SCENES.containsAll(request.bindings().keySet())) {
            throw new ApiException(400, "模型配置或场景无效");
        }
        if (request.draftExternal() && !request.draftApproved()) {
            throw new ApiException(400, "启用文档模型前请先确认团队允许处理的材料范围");
        }
        for (Binding binding : request.bindings().values()) {
            if (binding == null || binding.providerId() == null) {
                throw new ApiException(400, "场景缺少模型供应商");
            }
            var selected = provider(teamId, binding.providerId());
            String model = required(binding.model(), 255, "场景模型");
            if ("GEMINI".equals(selected.view().protocol())) ModelTransport.geminiModel(model);
        }
        int updated = db.update("""
                UPDATE agent_model_settings SET enabled=?, draft_approved=?, draft_external=? WHERE team_id=?
                """, request.enabled(), request.draftApproved(), request.draftExternal(), teamId);
        if (updated == 0 && db.queryForObject("SELECT COUNT(*) FROM agent_model_settings WHERE team_id=?",
                Integer.class, teamId) == 0) {
            db.update("""
                    INSERT INTO agent_model_settings(team_id,enabled,draft_approved,draft_external) VALUES (?,?,?,?)
                    """, teamId, request.enabled(), request.draftApproved(), request.draftExternal());
        }
        db.update("DELETE FROM agent_model_binding WHERE team_id=?", teamId);
        request.bindings().forEach((scene, binding) -> db.update("""
                INSERT INTO agent_model_binding(team_id,scene,provider_id,model) VALUES (?,?,?,?)
                """, teamId, scene, binding.providerId(), binding.model().strip()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void save(ProviderInput input) {
        long teamId = lockTeam();
        Candidate candidate = candidate(teamId, input, true);
        ModelTarget target = candidate.target();
        String stored = candidate.encryptedKey();
        if (!target.apiKey().isEmpty() && stored == null) {
            stored = credentials.encrypt(target.apiKey(), context(teamId, target.protocol(), target.baseUrl()));
        }
        if (input.id() != null) {
            var previous = provider(teamId,input.id()).view();
            db.update("""
                    UPDATE agent_model_provider SET name=?,protocol=?,base_url=?,model=?,timeout_seconds=?,
                        enabled=?,encrypted_key=? WHERE team_id=? AND id=?
                    """, candidate.name(), target.protocol(), target.baseUrl(), target.model(), target.timeoutSeconds(),
                    candidate.enabled(), stored, teamId, input.id());
            db.update("""
                    UPDATE agent_model_binding SET model=? WHERE team_id=? AND provider_id=?
                    AND scene='DEFAULT' AND model=?
                    """, target.model(),teamId,input.id(),previous.model());
            return;
        }
        boolean first = db.queryForObject("SELECT COUNT(*) FROM agent_model_provider WHERE team_id=?",
                Integer.class, teamId) == 0;
        db.update("""
                INSERT INTO agent_model_provider(team_id,name,protocol,base_url,model,timeout_seconds,enabled,encrypted_key)
                VALUES (?,?,?,?,?,?,?,?)
                """, teamId, candidate.name(), target.protocol(), target.baseUrl(), target.model(), target.timeoutSeconds(),
                candidate.enabled(), stored);
        if (first && candidate.enabled()) {
            db.update("""
                    INSERT INTO agent_model_binding(team_id,scene,provider_id,model)
                    VALUES (?, 'DEFAULT', LAST_INSERT_ID(), ?)
                    """, teamId, target.model());
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long providerId) {
        long teamId = lockTeam();
        provider(teamId, providerId);
        if (db.queryForObject("SELECT COUNT(*) FROM agent_model_binding WHERE team_id=? AND provider_id=?",
                Integer.class, teamId, providerId) != 0) {
            throw new ApiException(409, "请先解除场景与该供应商的绑定");
        }
        db.update("DELETE FROM agent_model_provider WHERE team_id=? AND id=?", teamId, providerId);
    }

    List<String> models(ProviderInput input) {
        var origin = AgentMembershipScope.capture(actor(true));
        return origin.call(() -> {
            ModelTarget target = candidate(origin.teamId(), input, false).target();
            actor(true);
            return transport.models(target);
        });
    }

    TestResult test(ProviderInput input) {
        var origin = AgentMembershipScope.capture(actor(true));
        return origin.call(() -> {
            ModelTarget target = candidate(origin.teamId(), input, true).target();
            actor(true);
            return testTarget(target);
        });
    }

    private TestResult testTarget(ModelTarget target) {
        long start = System.nanoTime();
        boolean success = false;
        try {
            String answer = transport.complete(target, "Return only the JSON object {\"ok\":true}.", "Connection test", 64);
            try {
                var ok = tools.jackson.databind.json.JsonMapper.shared().readTree(answer).path("ok");
                if (!ok.isBoolean() || !ok.asBoolean()) throw new IllegalArgumentException();
            } catch (RuntimeException invalid) {
                throw new ApiException(400,"模型未按要求返回验证结果，请检查模型及 JSON 输出支持");
            }
            success = true;
            return new TestResult(elapsed(start), "连接成功");
        } finally {
            recordCall("TEST", target.model(), success, elapsed(start));
        }
    }

    private Candidate candidate(long teamId, ProviderInput input, boolean requireModel) {
        String name = requireModel ? required(input.name(), 100, "名称") : "";
        String protocol = required(input.protocol(), 16, "协议");
        if (!PROTOCOLS.contains(protocol)) {
            throw new ApiException(400, "不支持的模型协议");
        }
        String baseUrl = required(input.baseUrl(), 1024, "服务地址");
        String model = requireModel ? required(input.model(), 255, "模型") : "model-list";
        int timeout = input.timeoutSeconds() == null ? 20 : input.timeoutSeconds();
        if (timeout < 1 || timeout > 120) {
            throw new ApiException(400, "超时必须为 1 到 120 秒");
        }
        String apiKey = input.apiKey() == null ? "" : input.apiKey().strip();
        if (apiKey.length() > 1024 || apiKey.chars().anyMatch(Character::isISOControl)
                || (Boolean.TRUE.equals(input.clearKey()) && !apiKey.isEmpty())) {
            throw new ApiException(400, "API Key 无效");
        }
        String stored = null;
        if (input.id() != null) {
            StoredProvider existing = provider(teamId, input.id());
            if (apiKey.isEmpty() && !Boolean.TRUE.equals(input.clearKey()) && existing.encryptedKey() != null) {
                if (!baseUrl.equals(existing.view().baseUrl()) || !protocol.equals(existing.view().protocol())) {
                    throw new ApiException(400, "更改服务地址或协议时请重新填写或清除 API Key");
                }
                stored = existing.encryptedKey();
                apiKey = credentials.decrypt(stored, context(teamId, protocol, baseUrl));
            }
        }
        if (requireModel && "GEMINI".equals(protocol)) ModelTransport.geminiModel(model);
        var target = new ModelTarget(protocol, baseUrl, model, apiKey, timeout);
        transport.validate(target);
        return new Candidate(name, !Boolean.FALSE.equals(input.enabled()), target, stored);
    }

    private long lockTeam() {
        return lockActor(actor(true), true, true).getTeamId();
    }

    private TeamConfiguration configuration(long teamId) {
        return db.query("""
                SELECT t.legacy_agent_defaults, s.enabled, s.draft_approved, s.draft_external
                FROM team t LEFT JOIN agent_model_settings s ON s.team_id=t.id WHERE t.id=?
                """, (rs, row) -> {
            boolean inherit = rs.getBoolean(1);
            Policy policy = rs.getObject(2) == null ? (inherit ? legacyDefaults : SAFE_DEFAULTS)
                    : new Policy(rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4));
            return new TeamConfiguration(inherit, policy);
        }, teamId).stream().findFirst().orElseThrow(AgentMembershipScope::changed);
    }

    private StoredProvider provider(long teamId, long providerId) {
        return db.query("SELECT * FROM agent_model_provider WHERE team_id=? AND id=?",
                (rs, row) -> readProvider(rs), teamId, providerId).stream().findFirst()
                .orElseThrow(() -> new ApiException(404, "模型供应商不存在"));
    }

    private static StoredProvider readProvider(java.sql.ResultSet rs) throws java.sql.SQLException {
        String encrypted = rs.getString("encrypted_key");
        return new StoredProvider(new Provider(rs.getLong("id"), rs.getString("name"), rs.getString("protocol"),
                rs.getString("base_url"), rs.getString("model"), rs.getInt("timeout_seconds"),
                rs.getBoolean("enabled"), encrypted != null), encrypted);
    }

    private static String required(String input, int max, String label) {
        if (input == null || input.isBlank() || input.strip().length() > max
                || input.chars().anyMatch(Character::isISOControl)) {
            throw new ApiException(400, label + "无效");
        }
        return input.strip();
    }

    private static String context(long teamId, String protocol, String baseUrl) {
        return teamId + "|" + protocol + "|" + baseUrl;
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    record Provider(long id, String name, String protocol, String baseUrl, String model,
                    int timeoutSeconds, boolean enabled, boolean hasKey) {}
    record ProviderInput(Long id, String name, String protocol, String baseUrl, String model,
                         Integer timeoutSeconds, Boolean enabled, String apiKey, Boolean clearKey) {
        @Override public String toString() { return "ProviderInput[" + id + "]"; }
    }
    record Binding(Long providerId, String model) {}
    record Update(Boolean enabled, Map<String, Binding> bindings, Boolean draftApproved, Boolean draftExternal) {}
    record Snapshot(boolean admin, boolean enabled, boolean available, boolean documentAvailable, boolean encryptionReady, boolean legacy,
                    boolean draftApproved, boolean draftExternal, List<Provider> providers, Map<String, Binding> bindings,
                    List<Call> calls) {}
    record Call(String scene, String model, boolean success, long latencyMs, LocalDateTime createdAt) {}
    record TestResult(long latencyMs, String message) {}
    record Policy(boolean enabled, boolean draftApproved, boolean draftExternal) {}
    private record TeamConfiguration(boolean legacy, Policy policy) {}
    private record Candidate(String name, boolean enabled, ModelTarget target, String encryptedKey) {}
    private record Resolved(StoredProvider provider, String model) {}
    private record StoredProvider(Provider view, String encryptedKey) {
        ModelTarget target(long teamId, String model, ModelCredentials credentials) {
            String key = credentials.decrypt(encryptedKey, context(teamId, view.protocol(), view.baseUrl()));
            return new ModelTarget(view.protocol(), view.baseUrl(), model, key, view.timeoutSeconds());
        }
    }
}
