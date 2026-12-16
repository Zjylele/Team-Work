package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.team.TeamMember;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Repository
class DraftStore {
    record View(UUID id, int version, String status, String updatedAt, String message,
                DraftData data, DraftPreview preview, DraftReceipt receipt) {}
    record Row(View view, String material, boolean synthetic, boolean external, LocalDate date, String template) {
        void check(int version) {
            if (version != view.version()) throw new ApiException(409, "草案已更新至 v" + view.version() + "，请重新加载并核对修改");
        }
        void editable(int version) {
            check(version);
            if ("SUBMITTED".equals(view.status())) throw new ApiException(409, "草案已提交，只能查看回执");
        }
    }
    private final JdbcTemplate db;
    private final ObjectMapper json;
    DraftStore(JdbcTemplate db, ObjectMapper json) { this.db=db; this.json=json; }

    private Row map(ResultSet rs, int index) throws SQLException {
        String receipt=rs.getString("receipt_json");
        var view=new View(UUID.fromString(rs.getString("id")),rs.getInt("version"),rs.getString("status"),
                rs.getTimestamp("updated_at").toInstant().toString(),rs.getString("message"),
                json.readValue(rs.getString("data_json"),DraftData.class),
                json.readValue(rs.getString("preview_json"),DraftPreview.class),
                receipt==null?null:json.readValue(receipt,DraftReceipt.class));
        return new Row(view,rs.getString("material"),rs.getBoolean("synthetic"),rs.getBoolean("external_model"),
                rs.getObject("preview_date",LocalDate.class),rs.getString("template_json"));
    }

    Row find(TeamMember actor, UUID id, boolean lock) {
        return db.query("SELECT * FROM agent_draft WHERE team_id=? AND actor_id=? AND id=? AND revoked_at IS NULL AND expires_at>NOW()"
                        +(lock?" FOR UPDATE":""),this::map,actor.getTeamId(),actor.getAccountId(),id.toString())
                .stream().findFirst().orElseThrow(()->new ApiException(404,"草案不存在或已过期"));
    }

    List<View> list(TeamMember actor) {
        return db.query("""
                SELECT * FROM agent_draft WHERE team_id=? AND actor_id=? AND revoked_at IS NULL AND expires_at>NOW()
                ORDER BY updated_at DESC
                """,this::map,actor.getTeamId(),actor.getAccountId()).stream().map(Row::view).toList();
    }

    void create(TeamMember actor, UUID id, String material, boolean synthetic, boolean external,
                DraftData data, DraftPreview preview, int days) {
        db.update("""
                INSERT INTO agent_draft(id,team_id,actor_id,version,status,material,synthetic,external_model,
                  data_json,preview_json,preview_date,expires_at,content_until)
                VALUES(?,?,?,1,'GENERATING',?,?,?,?,?,CURRENT_DATE,DATE_ADD(NOW(),INTERVAL ? DAY),DATE_ADD(NOW(),INTERVAL ? DAY))
                """,id.toString(),actor.getTeamId(),actor.getAccountId(),material,synthetic,external,
                json.writeValueAsString(data),json.writeValueAsString(preview),days,days);
    }

    // Generation results may arrive after cancellation, abandonment, retry or expiry.
    boolean save(UUID id,int version,DraftData data,DraftPreview preview,LocalDate date,String template) {
        return db.update("""
                UPDATE agent_draft SET version=version+1,status='EDITING',material=NULL,message='',
                  data_json=?,preview_json=?,preview_date=?,template_json=?
                WHERE id=? AND version=? AND revoked_at IS NULL AND status IN ('GENERATING','EDITING','FAILED') AND expires_at>NOW()
                """,json.writeValueAsString(data),json.writeValueAsString(preview),date,template,id.toString(),version)==1;
    }

    void generation(UUID id,int version,String status,String message) {
        db.update("""
                UPDATE agent_draft SET version=version+1,status=?,message=?
                WHERE id=? AND version=? AND revoked_at IS NULL AND status IN ('GENERATING','FAILED')
                """,status,message,id.toString(),version);
    }

    void abandon(UUID id) {
        db.update("DELETE FROM agent_draft WHERE id=?",id.toString());
    }

    void bind(TeamMember actor,UUID key,UUID id,int version) {
        db.update("""
                INSERT INTO agent_confirmation(team_id,actor_id,request_id,draft_id,version) VALUES(?,?,?,?,?)
                ON DUPLICATE KEY UPDATE request_id=request_id
                """,actor.getTeamId(),actor.getAccountId(),key.toString(),id.toString(),version);
        boolean matches=Boolean.TRUE.equals(db.queryForObject("""
                SELECT draft_id=? AND version=? FROM agent_confirmation
                WHERE team_id=? AND actor_id=? AND request_id=? FOR UPDATE
                """,Boolean.class,id.toString(),version,actor.getTeamId(),actor.getAccountId(),key.toString()));
        if (!matches) throw new ApiException(409,"确认编号已用于其他草案或版本");
    }

    void submitted(UUID id,DraftReceipt receipt,int days) {
        db.update("""
                UPDATE agent_draft SET status='SUBMITTED',message='',material=NULL,receipt_json=?,
                    expires_at=DATE_ADD(NOW(),INTERVAL ? DAY) WHERE id=?
                """,json.writeValueAsString(receipt),days,id.toString());
    }

    void failure(TeamMember actor,UUID id,int version,String message) {
        db.update("""
                UPDATE agent_draft SET message=? WHERE id=? AND team_id=? AND actor_id=? AND version=? AND revoked_at IS NULL AND status='EDITING'
                """,message.substring(0,Math.min(message.length(),500)),id.toString(),actor.getTeamId(),actor.getAccountId(),version);
    }

    @Scheduled(fixedDelay=60000)
    void recover() {
        db.update("""
                UPDATE agent_draft SET status='FAILED',version=version+1,message='生成中断，请重试'
                WHERE status='GENERATING' AND revoked_at IS NULL AND updated_at < NOW() - INTERVAL 5 MINUTE
                """);
        db.update("""
                UPDATE agent_draft SET data_json='null',preview_json='null',template_json=NULL,
                    content_until=NULL,updated_at=updated_at
                WHERE status='SUBMITTED' AND content_until<=NOW() LIMIT 200
                """);
        db.update("DELETE FROM agent_draft WHERE expires_at<=NOW() LIMIT 200");
    }
}
