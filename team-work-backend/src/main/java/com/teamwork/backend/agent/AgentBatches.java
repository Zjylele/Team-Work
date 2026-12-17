package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.task.TaskService;
import com.teamwork.backend.team.TeamMember;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/api/agent/batches")
public class AgentBatches {
    record Action(String type, Long memberId, String stage, String title, String due, Long taskId) {}
    record Data(Long projectId, String name, String visibility, Long templateId, List<Action> actions) {}
    record Save(UUID id, Integer version, Data data) {}
    record Version(int version) {}
    record Batch(UUID id,int version,Data data,List<String> lines,Long projectId,List<Long> taskIds) {}
    record TaskChoice(long id,String title,String assigneeName,String stage) {}
    record Options(List<ProjectService.ProjectView> projects,List<DraftOptions.Member> members,
                   List<DraftOptions.Template> templates,List<String> stages,List<TaskChoice> tasks,boolean enabled) {}

    private final CurrentAccount account;
    private final ProjectService projects;
    private final TaskService tasks;
    private final DraftPublisher publisher;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ModelSettings settings;
    @Value("${TEAM_WORK_DRAFT_ENABLED:true}") private boolean enabled;
    @Value("${TEAM_WORK_DRAFT_DAYS:7}") private int days;
    @Value("${TEAM_WORK_RECEIPT_DAYS:90}") private int receipts;

    AgentBatches(CurrentAccount account,ProjectService projects,TaskService tasks,DraftPublisher publisher,
                 JdbcTemplate db,ObjectMapper json,ModelSettings settings) {
        this.settings=settings;
        this.account=account; this.projects=projects; this.tasks=tasks;
        this.publisher=publisher; this.db=db; this.json=json;
    }

    @GetMapping("/options")
    Options options(@RequestParam(required=false) Long projectId) {
        var actor=account.requireMember();
        var options=publisher.options();
        var project=projectId==null?null:projects.requireAccessible(projectId,actor);
        var stages=project==null?List.<ProjectService.StageView>of():projects.stages(project);
        var stageNames=new HashMap<Long,String>();
        stages.forEach(stage->stageNames.put(stage.id(),stage.name()));
        return new Options(projects.list(actor),options.members(),options.templates(),
                stages.stream().map(ProjectService.StageView::name).toList(),
                project==null?List.of():tasks.list(actor,projectId).stream()
                        .map(t->new TaskChoice(t.id(),t.title(),t.assigneeName(),stageNames.get(t.stageId()))).toList(),
                enabled && settings.enabled());
    }

    @GetMapping List<Batch> list() {
        var actor=account.requireMember();
        var visible=projects.list(actor).stream().map(ProjectService.ProjectView::id).toList();
        return db.query("""
                SELECT snapshot FROM agent_batch WHERE team_id=? AND actor_id=? AND revoked_at IS NULL AND expires_at>NOW()
                ORDER BY updated_at DESC
                """,(rs,i)->json.readValue(rs.getString(1),Batch.class),actor.getTeamId(),actor.getAccountId())
                .stream().filter(b->{
                    Long target=b.projectId()!=null?b.projectId():b.data().projectId();
                    return target==null?TeamMember.CREATOR.equals(actor.getRole()):visible.contains(target);
                }).toList();
    }

    private Batch lock(TeamMember actor,UUID id,Integer version) {
        var batch=db.query("""
                SELECT snapshot FROM agent_batch WHERE id=? AND team_id=? AND actor_id=? AND revoked_at IS NULL AND expires_at>NOW() FOR UPDATE
                """,(rs,i)->json.readValue(rs.getString(1),Batch.class),id.toString(),actor.getTeamId(),actor.getAccountId())
                .stream().findFirst().orElseThrow(()->new ApiException(404,"组合草案不存在或已过期"));
        if(!Objects.equals(version,batch.version())) throw new ApiException(409,"版本已更新，请重新打开草案");
        Long project=batch.projectId()!=null?batch.projectId():batch.data().projectId();
        if(project!=null) projects.requireAccessible(project,actor);
        return batch;
    }

    @PostMapping @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch save(@RequestBody Save request) {
        var actor=settings.lockActor(account.requireMember(),false);
        int version=1;
        UUID id=request.id();
        if(id==null) id=UUID.randomUUID();
        else {
            var previous=lock(actor,id,request.version());
            if(previous.projectId()!=null) throw new ApiException(409,"已提交的组合不可修改");
            version=previous.version()+1;
        }
        Batch batch=resolve(actor,id,version,request.data(),false);
        if(version==1) db.update("""
                INSERT INTO agent_batch(id,team_id,actor_id,version,snapshot,expires_at)
                VALUES(?,?,?,?,?,DATE_ADD(NOW(),INTERVAL ? DAY))
                """,id.toString(),actor.getTeamId(),actor.getAccountId(),version,json.writeValueAsString(batch),days);
        else db.update("UPDATE agent_batch SET version=?,snapshot=? WHERE id=?",version,json.writeValueAsString(batch),id.toString());
        return batch;
    }

    // The immutable (batch ID, version) pair is the confirmation key. Lock before checking the receipt.
    @PostMapping("/{id}/confirm") @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch confirm(@PathVariable UUID id,@RequestBody Version version) {
        var actor=settings.lockActor(account.requireMember(),false);
        Batch saved=lock(actor,id,version.version());
        if(saved.projectId()!=null) return saved;
        if(!resolve(actor,id,saved.version(),saved.data(),false).equals(saved))
            throw new ApiException(409,"项目、人员或任务已变化，请重新预览");
        Batch result=resolve(actor,id,saved.version(),saved.data(),true);
        if(!result.lines().equals(saved.lines())) throw new ApiException(409,"执行期间数据发生变化，请重新预览");
        db.update("UPDATE agent_batch SET project_id=?,snapshot=?,expires_at=DATE_ADD(NOW(),INTERVAL ? DAY) WHERE id=?",
                result.projectId(),json.writeValueAsString(result),receipts,id.toString());
        return result;
    }

    @DeleteMapping("/{id}") @Transactional(isolation = Isolation.READ_COMMITTED) @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@PathVariable UUID id,@RequestParam int version) {
        if(lock(settings.lockActor(account.requireMember(),false),id,version).projectId()!=null) throw new ApiException(409,"不能放弃已提交的组合");
        db.update("DELETE FROM agent_batch WHERE id=?",id.toString());
    }

    @Scheduled(fixedDelay=60000)
    public void expire() { db.update("DELETE FROM agent_batch WHERE expires_at<=NOW() LIMIT 200"); }

    private static void require(boolean ok,String message) { if(!ok) throw new ApiException(400,message); }

    private Batch resolve(TeamMember actor,UUID id,int version,Data data,boolean write) {
        if(!enabled || !settings.enabled()) throw new ApiException(403,"组合操作已暂停");
        require(data!=null&&data.actions()!=null&&!data.actions().isEmpty()&&data.actions().size()<=50,"请指定 1 至 50 项操作");
        var options=publisher.options();
        var members=new HashMap<Long,String>();
        options.members().forEach(m->members.put(m.id(),m.name()));
        var roles=new HashMap<Long,String>();
        var stages=new HashMap<String,Long>();
        var ambiguousStages=new HashSet<String>();
        var existing=new HashMap<Long,TaskService.TaskView>();
        var lines=new ArrayList<String>();
        var changed=new ArrayList<Long>();
        Long projectId=data.projectId();
        boolean fresh=projectId==null;
        boolean restricted;
        if(fresh) {
            account.requireCreator();
            require(data.name()!=null&&!data.name().isBlank()&&data.name().length()<=64,"请填写项目名称（最多 64 字符）");
            require("PRIVATE".equals(data.visibility())||"SHARED".equals(data.visibility()),"请选择可见性");
            restricted="PRIVATE".equals(data.visibility());
            lines.add("创建"+(restricted?"私有":"团队可见")+"项目「"+data.name()+"」");
            roles.put(actor.getAccountId(),"OWNER");
            if(data.templateId()!=null) {
                var template=options.templates().stream().filter(t->data.templateId()==t.id()).findFirst()
                        .orElseThrow(()->new ApiException(400,"模板不可用"));
                lines.add("模板 "+template.name()+" · "+String.join("、",template.stages()));
                template.stages().forEach(stage->stages.put(stage,null));
            }
            if(write) projectId=projects.create(actor,data.name(),data.templateId(),data.visibility()).id();
        } else {
            var project=projects.requireAccessible(projectId,actor);
            restricted="PRIVATE".equals(project.getVisibility());
            lines.add("项目「"+project.getName()+"」 #"+projectId+" · "+(restricted?"私有":"团队可见"));
            projects.members(actor,projectId).forEach(m->roles.put(m.accountId(),m.role()));
            tasks.list(actor,projectId).forEach(t->existing.put(t.id(),t));
        }
        if(projectId!=null) {
            stages.clear();
            for(var stage:projects.stages(projects.requireAccessible(projectId,actor))) {
                if(stages.putIfAbsent(stage.name(),stage.id())!=null) ambiguousStages.add(stage.name());
            }
        }
        Set<Long> reassigned=new HashSet<>();
        for(Action action:data.actions()) {
            require(action!=null&&members.containsKey(action.memberId()),"请指定当前团队成员");
            Long member=action.memberId();
            String name=members.get(member)+" #"+member;
            if("ADD_MEMBER".equals(action.type())) {
                if(!fresh) projects.requireMemberManager(actor,projectId);
                String role=roles.putIfAbsent(member,"MEMBER");
                if(write) {
                    var actual=projects.addMemberIfAbsent(actor,projectId,member);
                    if(actual.added()!=(role==null)||(!actual.added()&&!actual.role().equals(role)))
                        throw new ApiException(409,"成员角色已变化，请重新核对");
                }
                lines.add(role==null?"添加普通成员 "+name:"已有成员 "+name+"，保留角色 "+role);
                continue;
            }
            account.requireCreator();
            if(!fresh) projects.requireWritable(projectId,actor);
            require(!restricted||roles.containsKey(member),"请先添加私有项目成员 "+name);
            require(!"VIEWER".equals(roles.get(member)),"只读成员不能接收任务");
            if("CREATE_TASK".equals(action.type())) {
                require(action.title()!=null&&!action.title().isBlank()&&action.title().length()<=128,"请填写任务标题");
                require(stages.containsKey(action.stage()),"请选择项目已有阶段，新项目可使用模板阶段");
                require(!ambiguousStages.contains(action.stage()),"存在同名阶段「"+action.stage()+"」，请先在项目中区分阶段");
                String due=action.due()==null||action.due().isBlank()?null:action.due();
                try { if(due!=null) LocalDate.parse(due); }
                catch(java.time.DateTimeException e) { throw new ApiException(400,"请检查截止日期"); }
                lines.add("创建「"+action.title()+"」 · "+action.stage()+" → "+name+(due==null?"":" · "+due));
                if(write) changed.add(tasks.create(actor,projectId,action.title(),null,member,stages.get(action.stage()),null,due,null).id());
            } else if("REASSIGN".equals(action.type())) {
                var task=existing.get(action.taskId());
                require(task!=null&&reassigned.add(task.id()),"请选择当前项目任务，每项任务只能改派一次");
                lines.add("改派「"+task.title()+"」 #"+task.id()+" · "+task.assigneeName()+" #"+task.assigneeId()+" → "+name);
                if(write) changed.add(tasks.reassign(actor,task.id(),task.assigneeId(),member).id());
            } else throw new ApiException(400,"包含不支持的操作，整批未执行");
        }
        return new Batch(id,version,data,lines,write?projectId:null,changed);
    }
}
