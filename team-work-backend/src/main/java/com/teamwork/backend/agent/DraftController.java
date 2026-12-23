package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.team.TeamMember;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@RestController
@RequestMapping("/api/agent/drafts")
class DraftController {
    record Policy(boolean enabled,boolean approved,boolean external,int draftDays,int receiptDays) {}
    record Edit(int version,@NotNull DraftData data) {}
    record Version(int version) {}
    record Confirm(int version,@NotNull UUID requestId) {}
    private final CurrentAccount account;
    private final ProjectService projects;
    private final DraftStore store;
    private final DraftGenerator generator;
    private final DraftPublisher publisher;
    private final Executor worker;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ModelSettings settings;
    private final boolean enabled;
    private final int days, receipts;
    private static final DraftData EMPTY=new DraftData("","PRIVATE",null,"","","",false,List.of(),List.of(),List.of(),"",List.of(),"");
    private static final DraftPreview PENDING=new DraftPreview(List.of("请先生成或编辑草案"),List.of(),"","",List.of());

    DraftController(CurrentAccount account,ProjectService projects,DraftStore store,DraftGenerator generator,
                    DraftPublisher publisher,@Qualifier("draftExecutor") Executor worker,TransactionTemplate tx,
                    ObjectMapper json,@Value("${TEAM_WORK_DRAFT_ENABLED:true}") boolean enabled,
                    ModelSettings settings,
                    @Value("${TEAM_WORK_DRAFT_DAYS:7}") int days,@Value("${TEAM_WORK_RECEIPT_DAYS:90}") int receipts) {
        this.account=account; this.projects=projects; this.store=store; this.generator=generator;
        this.publisher=publisher; this.worker=new org.springframework.security.concurrent.DelegatingSecurityContextExecutor(worker);
        this.tx=tx; this.json=json;
        if(days<1||receipts<1) throw new IllegalArgumentException("保留天数必须为正数");
        this.settings=settings; this.enabled=enabled; this.days=days; this.receipts=receipts;
    }

    private TeamMember writer() {
        if(!enabled || !settings.enabled()) throw new ApiException(403,"文档立项已暂停，仍可查看回执");
        return settings.actor(true);
    }
    @GetMapping("/policy") Policy policy() {
        var rules=settings.currentPolicy();
        return new Policy(enabled && rules.enabled(),rules.draftApproved(),rules.draftExternal(),days,receipts);
    }
    @GetMapping("/options") DraftOptions options() { account.requireCreator(); return publisher.options(); }

    @GetMapping List<DraftStore.View> list() {
        var actor=account.requireCreator();
        var visible=projects.list(actor).stream().map(ProjectService.ProjectView::id).toList();
        return store.list(actor).stream().filter(v->v.receipt()==null||visible.contains(v.receipt().projectId())).toList();
    }
    @GetMapping("/{id}") DraftStore.View read(@PathVariable UUID id) {
        var actor=account.requireCreator();
        var view=store.find(actor,id,false).view();
        if(view.receipt()!=null) projects.requireAccessible(view.receipt().projectId(),actor);
        return view;
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    Map<String,String> oversized() { return Map.of("message","单文件最多 10 MB，请拆分或粘贴正文"); }

    @PostMapping DraftStore.View create(@RequestParam(required=false) MultipartFile file,
                                         @RequestParam(required=false) String text,
                                         @RequestParam(defaultValue="false") boolean synthetic) {
        var actor=writer();
        return AgentMembershipScope.capture(actor).call(() -> {
            requireMaterialPolicy(synthetic, policy());
            String material=generator.source(file,text);
            UUID id=UUID.randomUUID();
            tx.executeWithoutResult(s->{
                var locked=settings.lockActor(actor,true);
                writer();
                Policy active=policy();
                requireMaterialPolicy(synthetic,active);
                store.create(locked,id,material,synthetic,active.external(),EMPTY,PENDING,active.draftDays());
            });
            generate(actor,id,1,material);
            return read(id);
        });
    }

    private static void requireMaterialPolicy(boolean synthetic, Policy active) {
        if(!active.approved()&&!synthetic)
            throw new ApiException(400,"团队未确认数据策略，仅可使用合成材料");
    }

    private static void requireGenerationPolicy(DraftStore.Row row, Policy active) {
        if(!active.enabled() || active.external()!=row.external() || (!active.approved()&&!row.synthetic()))
            throw new ApiException(409,"数据策略已变化");
    }

    private void generate(TeamMember actor,UUID id,int version,String material) {
        var origin=AgentMembershipScope.capture(actor);
        try {
            worker.execute(()->origin.call(()->{
                try {
                    var row=store.find(writer(),id,false);
                    if(row.view().version()!=version||!"GENERATING".equals(row.view().status())) return null;
                    requireGenerationPolicy(row,policy());
                    // The model resolves only this membership's team, even if the login session outlives it.
                    var generated=generator.generate(material,row.external());
                    tx.executeWithoutResult(s->{
                        settings.lockActor(actor,true);
                        requireGenerationPolicy(row,policy());
                        var options=publisher.options();
                        var tasks=generated.tasks().stream().map(t->match(t,options)).toList();
                        var data=new DraftData(generated.name(),generated.visibility(),null,generated.goal(),
                                generated.deliverables(),generated.acceptance(),generated.skipBrief(),generated.stages(),
                                tasks,generated.plans(),generated.notes(),generated.removed(),generated.extractionWarning());
                        persist(id,version,data);
                    });
                } catch(RuntimeException e) {
                    store.generation(id,version,"FAILED","生成未完成，请检查材料或模型配置后重试，也可手动编辑");
                }
                return null;
            }));
        } catch(RejectedExecutionException e) {
            store.generation(id,version,"FAILED","生成队列已满，请稍后重试");
        }
    }

    private DraftData.Task match(DraftData.Task t,DraftOptions options) {
        var matches=options.members().stream().filter(m->m.name().equals(t.ownerName())).toList();
        Long owner=matches.size()==1 && "原文明确".equals(t.source()) ? matches.getFirst().id():null;
        return new DraftData.Task(t.id(),t.title(),t.stage(),owner,t.ownerName(),t.due(),t.source(),t.evidence(),t.dependency());
    }

    @PostMapping("/{id}/stop") DraftStore.View stop(@PathVariable UUID id,@RequestBody Version request) {
        var actor=account.requireCreator();
        return tx.execute(s->{
            settings.lockActor(actor,true);
            var row=store.find(actor,id,true);
            row.editable(request.version());
            if(!"GENERATING".equals(row.view().status())) throw new ApiException(409,"生成已结束，请刷新");
            store.generation(id,request.version(),"FAILED","已停止生成，可重试或放弃");
            return read(id);
        });
    }

    @PostMapping("/{id}/retry") DraftStore.View retry(@PathVariable UUID id,@RequestBody Version request) {
        var actor=writer();
        String source=tx.execute(s->{
            settings.lockActor(actor,true);
            var row=store.find(actor,id,true);
            row.editable(request.version());
            if(!"FAILED".equals(row.view().status())||row.material()==null) throw new ApiException(409,"请重新提供材料");
            Policy policy=policy();
            if(row.external()!=policy.external()||(!policy.approved()&&!row.synthetic()))
                throw new ApiException(409,"材料使用策略已变化，请重新核对后上传");
            store.generation(id,request.version(),"GENERATING","");
            return row.material();
        });
        generate(actor,id,request.version()+1,source);
        return read(id);
    }

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    void abandon(@PathVariable UUID id,@RequestParam int version) {
        var actor=account.requireCreator();
        tx.executeWithoutResult(s->{
            settings.lockActor(actor,true);
            store.find(actor,id,true).editable(version);
            store.abandon(id);
        });
    }

    private static LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Shanghai")); }

    private String template(DraftData data) {
        if(data.templateId()==null) return null;
        return publisher.options().templates().stream().filter(t->data.templateId()==t.id())
                .map(json::writeValueAsString).findFirst().orElse(null);
    }

    private DraftPreview preview(DraftData data,int version,LocalDate date) {
        if(data.stages()==null||data.tasks()==null||data.plans()==null||data.removed()==null||
                data.tasks().stream().anyMatch(Objects::isNull)||data.plans().stream().anyMatch(p->p==null||p.taskIds()==null)
                ||json.writeValueAsString(data).length()>250000)
            throw new ApiException(400,"草案结构不完整或内容过长，请检查任务及计划");
        try { return publisher.preview(data,version,date.toString()); }
        catch(NullPointerException|IllegalArgumentException e) { throw new ApiException(400,"请检查草案字段和关联"); }
    }

    private void persist(UUID id,int version,DraftData data) {
        var date=today();
        var preview=preview(data,version+1,date);
        if(!store.save(id,version,data,preview,date,template(data))) throw new ApiException(409,"草案已变化，请刷新");
    }

    private static DraftData editedData(DraftStore.Row row, Edit edit) {
        row.editable(edit.version());
        // The original material is discarded after generation. Keep its warning across edits.
        return edit.data().withExtractionWarning(row.view().data().extractionWarning());
    }

    @PostMapping("/{id}/preview") DraftPreview preview(@PathVariable UUID id,@Valid @RequestBody Edit edit) {
        var data=editedData(store.find(writer(),id,false),edit);
        return preview(data,edit.version()+1,today());
    }

    @PutMapping("/{id}") DraftStore.View save(@PathVariable UUID id,@Valid @RequestBody Edit edit) {
        var actor=writer();
        return tx.execute(s->{
            settings.lockActor(actor,true);
            var data=editedData(store.find(actor,id,true),edit);
            persist(id,edit.version(),data);
            return read(id);
        });
    }

    @PostMapping("/{id}/confirm") DraftStore.View confirm(@PathVariable UUID id,@Valid @RequestBody Confirm request) {
        var actor=account.requireCreator();
        // Reserve the key independently so even a rolled-back publish cannot reuse it for a different input.
        tx.executeWithoutResult(s->{
            settings.lockActor(actor,true);
            var row=store.find(actor,id,true);
            row.check(request.version());
            store.bind(actor,request.requestId(),id,request.version());
        });
        try {
            return tx.execute(s->{
                var locked=settings.lockActor(actor,true);
                var row=store.find(actor,id,true);
                row.check(request.version());
                var view=row.view();
                if(view.receipt()!=null) {
                    // The locking read sees a concurrent commit even if an earlier membership
                    // lookup established an older snapshot. Don't reload the receipt unlocked.
                    projects.requireAccessible(view.receipt().projectId(),locked);
                    return view;
                }
                writer();
                if(!row.synthetic()&&!settings.draftApproved()) throw new ApiException(403,"当前数据策略不允许提交此草案");
                if(!"EDITING".equals(view.status())||!view.preview().blockers().isEmpty())
                    throw new ApiException(409,"请先解决阻塞项并保存草案");
                var live=preview(view.data(),view.version(),row.date());
                if(!live.equals(view.preview())||!Objects.equals(template(view.data()),row.template()))
                    throw new ApiException(409,"成员、模板或正文已变化，请重新保存并核对预览");
                var receipt=publisher.publish(view.data(),live);
                store.submitted(id,receipt,receipts);
                return read(id);
            });
        } catch(RuntimeException e) {
            String reason=e instanceof ApiException?e.getMessage():"写入未完成，请查询最新回执后重试";
            store.failure(actor,id,request.version(),reason);
            if(e instanceof ApiException) throw e;
            throw new ApiException(409,reason);
        }
    }
}
