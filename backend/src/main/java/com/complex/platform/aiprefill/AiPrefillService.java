package com.complex.platform.aiprefill;

// 文件版本：V0.02

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.analytics.LocalLlmClient;
import com.complex.platform.analytics.LocalLlmJson;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 888 条 888-R2（BSM:1634「建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交……AI 的结果未经人工复核不生效……AI 不可用时，照常由人工填写」；
 * 第 888 条「关掉再开从没确认的接着来」；PGM:899「都要能查到」）：AI 预填批次的发起、取建议、逐条确认、提交与查看。
 */
@Service
public class AiPrefillService {

    private static final String BUSINESS_TYPE = "ai_prefill_batch";
    private static final int MAX_FAILURES = 3;
    private static final String AUDIT_VIEW = "audit.operation_log.view";
    private static final String AI_OFF = "本机 AI 没开，请照常手填";
    /** 再试也没用的原因：没开、地址不是本机、连不上、本次请求被中断。 */
    private static final Set<String> GIVE_UP = Set.of("disabled", "non_loopback_base_url", "connect_failed", "interrupted");

    private final List<PrefillScene> scenes;
    private final JdbcAiPrefillBatchRepository repository;
    private final LocalLlmClient model;
    private final AuthorizationService auth;
    private final AuditEventService audit;
    private final AuditDisplayNames names;
    private final TransactionTemplate tx;

    AiPrefillService(List<PrefillScene> scenes, JdbcAiPrefillBatchRepository repository, LocalLlmClient model, AuthorizationService auth,
                     AuditEventService audit, AuditDisplayNames names, PlatformTransactionManager transactions) {
        this.scenes = scenes;
        this.repository = repository;
        this.model = model;
        this.auth = auth;
        this.audit = audit;
        this.names = names;
        this.tx = new TransactionTemplate(transactions);
    }

    /** 页面用的批次；ownerName 既是发起人也是逐条确认的人，写「姓名（账号）」（规矩 40），没有员工档案的只写账号。 */
    public record BatchView(String id, String scene, String target, String status, String ownerName, String model, int pendingCount, int missingCount,
                            List<PrefillRow> rows, List<Options> options, Map<String, Object> input, Instant confirmedAt, Instant createdAt) {
    }

    /** 一个单选字段的可选项，每项是原值和中文名。 */
    public record Options(String fieldKey, List<Map<String, String>> choices) {
    }

    public record Current(boolean aiEnabled, boolean canStart, String cannotStartReason, BatchView batch) {
    }

    /** 规矩 36（事先知道必被拒的先变灰）：缺权限不回 403，回中文原因、不带任何内容。 */
    public Current current(String sceneCode, String target) {
        PrefillScene scene = scene(sceneCode);
        boolean enabled = model.available();
        try {
            scene.requireAccess(target);
        } catch (ApiException denied) {
            return new Current(enabled, false, denied.getMessage(), null);
        }
        return new Current(enabled, enabled, enabled ? null : AI_OFF,
                repository.findOpen(auth.currentActor().id(), sceneCode, target).map(this::view).orElse(null));
    }

    public BatchView create(String sceneCode, String target, PrefillScene.Start start) {
        PrefillScene scene = scene(sceneCode);
        PrefillScene.Owner owner = scene.requireAccess(target);
        String actor = auth.currentActor().id();
        Optional<PrefillBatch> open = repository.findOpen(actor, sceneCode, target);
        if (open.isPresent()) {
            return view(open.get());
        }
        if (!model.available()) {
            throw ApiException.conflict("AI_PREFILL_DISABLED", AI_OFF);
        }
        Map<String, Object> input = scene.input(start);
        PrefillBatch batch = new PrefillBatch(UUID.randomUUID().toString(), sceneCode, target, actor, owner.merchantId(), owner.providerEntityId(),
                PrefillBatch.REVIEWING, scene.rows(owner, target, start), null, scene.callSize(), 0, null, Instant.now(), input);
        try {
            tx.executeWithoutResult(status -> {
                repository.insert(batch);
                record("ai_prefill.batch.created", batch);
            });
        } catch (DuplicateKeyException concurrent) {
            // 同一人开两个窗口同时发起，都用先建好的那一批。
            return view(repository.findOpen(actor, sceneCode, target).orElseThrow(() -> concurrent));
        }
        return view(batch);
    }

    /**
     * 只有本人，或持操作日志查看权且这个批次的留痕在他能看范围内的人（商户、综合体、外审时段口径与操作日志相同）；都要再过该场景的查看闸
     * （BSM:1672「未获价格权限的……无权查看」）。
     */
    public BatchView get(String id) {
        PrefillBatch batch = find(id);
        PrefillScene scene = scene(batch.scene());
        boolean own = owned(batch);
        if (!own && !auditable(id)) {
            throw notOwner();
        }
        scene.requireViewable(batch);
        return view(own || scene.reasonVisible(batch) ? batch
                : batch.rows(row -> row.reason() == null ? row : row.reason("没有进货价查看权限，不显示理由")));
    }

    /** 一次取一小批。调用模型期间不开事务；回写时锁批次、只写仍待取的行，不会盖掉已确认的。 */
    public BatchView suggest(String id, boolean retryMissing) {
        PrefillBatch batch = own(id);
        // 别的窗口已放弃或做完的，页面还在循环取：报出来让它停。
        requireOpen(batch);
        PrefillScene scene = scene(batch.scene());
        if (retryMissing) {
            batch = change(id, locked -> locked.called(locked.rows().stream().map(row -> row.decision() == null
                    && PrefillRow.NONE.equals(row.suggestStatus()) ? row.suggestStatus(PrefillRow.PENDING) : row).toList(),
                    locked.model(), scene.callSize(), 0));
        }
        List<PrefillRow> call = batch.rows().stream().filter(PrefillRow::pending).limit(batch.callSize()).toList();
        if (call.isEmpty()) {
            return view(batch);
        }
        LocalLlmJson answer = model.suggestJson(scene.systemPrompt(), scene.prompt(batch, call));
        Map<String, PrefillRow.Suggestion> suggestions = answer.available()
                ? named(scene, batch, call, scene.parse(batch, call, answer.content())) : null;
        String failure = suggestions != null ? null : answer.available() ? "invalid_response" : answer.reason();
        Set<String> keys = call.stream().map(PrefillRow::rowKey).collect(Collectors.toSet());
        PrefillBatch next = change(id, locked -> applied(locked, keys, suggestions, failure, answer.model()));
        if (failure != null && (GIVE_UP.contains(failure) || next.singleFailures() >= MAX_FAILURES)) {
            audit.recordFailure("ai_prefill.failed", scene.permissionCode(batch.target()), BUSINESS_TYPE, id, null, null, failure);
        }
        return view(next);
    }

    /**
     * 一次调用的结果写回批次：拿到的逐条写建议，漏答、答错的那几条标没有建议（候选行没提到的去掉）；超时或答非所问，多于一条的减半重取、只剩一条的标没有建议；
     * 连不上，或只剩一条仍连续三次失败，剩下的全标没有建议，不让人干等。
     */
    static PrefillBatch applied(PrefillBatch batch, Set<String> keys, Map<String, PrefillRow.Suggestion> suggestions, String failure, String model) {
        Predicate<PrefillRow> waiting = row -> row.pending() && keys.contains(row.rowKey());
        String used = model == null ? batch.model() : model;
        if (failure == null) {
            return batch.called(batch.rows().stream()
                    .filter(row -> !row.optional() || !waiting.test(row) || suggestions.containsKey(row.rowKey()))
                    .map(row -> !waiting.test(row) ? row : suggestions.containsKey(row.rowKey())
                            ? row.suggested(suggestions.get(row.rowKey())) : row.suggestStatus(PrefillRow.NONE)).toList(), used, batch.callSize(), 0);
        }
        boolean giveUp = GIVE_UP.contains(failure);
        if (!giveUp && keys.size() > 1) {
            return batch.called(batch.rows(), used, keys.size() / 2, batch.singleFailures());
        }
        int failures = giveUp ? batch.singleFailures() : batch.singleFailures() + 1;
        Predicate<PrefillRow> missing = giveUp || failures >= MAX_FAILURES ? PrefillRow::pending : waiting;
        return batch.called(batch.rows().stream().map(row -> missing.test(row) ? row.suggestStatus(PrefillRow.NONE) : row).toList(), used,
                batch.callSize(), failures);
    }

    /** 逐条保存人的决定；没有一次确认多条的入口（规矩 98「全部逐条确认」）。 */
    public PrefillRow decide(String id, String rowKey, String decision, Map<String, Object> values) {
        PrefillScene scene = scene(own(id).scene());
        if (decision != null && !Set.of(PrefillRow.ACCEPT, PrefillRow.SKIP).contains(decision)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "只能确认、选「不要这条」或改回未确认");
        }
        return change(id, locked -> {
            requireOpen(locked);
            PrefillRow row = locked.row(rowKey);
            if (row.resultId() != null) {
                throw ApiException.conflict("AI_PREFILL_ROW_SUBMITTED", "这条已经提交成功，不能再改");
            }
            PrefillRow next = (PrefillRow.ACCEPT.equals(decision) ? scene.accept(locked, row, chosen(scene, locked, row, values == null ? Map.of() : values)) : row)
                    .decided(decision, Instant.now());
            PrefillBatch changed = locked.rows(r -> r.rowKey().equals(rowKey) ? next : r);
            return decision == null ? changed.status(PrefillBatch.REVIEWING, null) : changed.doneWhenFinished();
        }).row(rowKey);
    }

    /** 全部有决定后转提交中，业务写入由页面逐条调原录入接口；每次调都重读还没交的现有值（交到一半停下、之后再来也一样），被别人改过的退回未确认。 */
    public BatchView submit(String id) {
        PrefillScene scene = scene(own(id).scene());
        PrefillBatch next = change(id, locked -> {
            requireOpen(locked);
            long undecided = undecided(locked);
            if (undecided > 0) {
                boolean unasked = locked.rows().stream().anyMatch(row -> row.hidden() && row.pending());
                throw ApiException.conflict("AI_PREFILL_UNCONFIRMED", "还有 " + undecided + " 条没确认" + (unasked ? "或没问过 AI" : "") + "，全部确认后才能提交");
            }
            List<PrefillRow> sending = locked.rows().stream().filter(row -> row.accepted() && row.resultId() == null).toList();
            Map<String, PrefillRow> reread = scene.reread(locked, sending).stream().collect(Collectors.toMap(PrefillRow::rowKey, Function.identity()));
            Set<String> changed = sending.stream().filter(row -> !row.sameCurrent(reread.get(row.rowKey()))).map(PrefillRow::rowKey)
                    .collect(Collectors.toSet());
            if (!changed.isEmpty()) {
                return locked.rows(row -> changed.contains(row.rowKey()) ? row.reopened(reread.get(row.rowKey())) : row)
                        .status(PrefillBatch.REVIEWING, null);
            }
            if (PrefillBatch.SUBMITTING.equals(locked.status())) {
                return locked;
            }
            PrefillBatch confirmed = locked.status(PrefillBatch.SUBMITTING, Instant.now());
            record("ai_prefill.batch.confirmed", confirmed);
            return confirmed.doneWhenFinished();
        });
        if (PrefillBatch.REVIEWING.equals(next.status())) {
            // 退回未确认的已落库，这里再告诉页面。
            throw ApiException.conflict("AI_PREFILL_CURRENT_CHANGED", "有 " + undecided(next) + " 条的现有值刚被改过，已退回未确认，请重新看过再提交");
        }
        return view(next);
    }

    /** 原录入接口保存成功后回报；同一结果重复回报不报错。只核本人：单次授权这时已被原录入接口用掉，再核提交权限会报不上来。 */
    public BatchView submitted(String id, List<String> rowKeys, String resultId) {
        PrefillScene scene = scene(ownOnly(id).scene());
        if (rowKeys == null || rowKeys.isEmpty() || resultId == null || resultId.isBlank()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请写明是哪几条提交成功了");
        }
        return view(change(id, locked -> {
            if (rowKeys.stream().allMatch(key -> resultId.equals(locked.row(key).resultId()))) {
                return locked;
            }
            if (!PrefillBatch.SUBMITTING.equals(locked.status())) {
                throw ApiException.conflict("AI_PREFILL_UNCONFIRMED", "这批还没全部确认，不能记为已提交");
            }
            return locked.rows(row -> {
                if (!rowKeys.contains(row.rowKey())) {
                    return row;
                }
                if (row.finished()) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "「" + row.title() + "」不用提交或已经提交过");
                }
                scene.requireResult(locked, row, resultId);
                return row.submitted(resultId);
            }).doneWhenFinished();
        }));
    }

    public BatchView abandon(String id) {
        ownOnly(id);
        return view(change(id, locked -> {
            requireOpen(locked);
            PrefillBatch abandoned = locked.status(PrefillBatch.ABANDONED, locked.confirmedAt());
            record("ai_prefill.batch.abandoned", abandoned);
            return abandoned;
        }));
    }

    private PrefillScene scene(String code) {
        return scenes.stream().filter(scene -> scene.code().equals(code)).findFirst()
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "这个事项还不支持 AI 预填"));
    }

    private PrefillBatch find(String id) {
        return repository.find(id).orElseThrow(() -> ApiException.notFound("AI_PREFILL_BATCH_NOT_FOUND", "没有找到这批 AI 预填"));
    }

    /** 本人的批次，并重新核一遍场景权限与范围。 */
    private PrefillBatch own(String id) {
        PrefillBatch batch = ownOnly(id);
        scene(batch.scene()).requireAccess(batch.target());
        return batch;
    }

    private PrefillBatch ownOnly(String id) {
        PrefillBatch batch = find(id);
        if (!owned(batch)) {
            throw notOwner();
        }
        return batch;
    }

    private boolean owned(PrefillBatch batch) {
        return batch.ownerUserId().equals(auth.currentActor().id());
    }

    private boolean auditable(String id) {
        if (!auth.currentActorHasPermission(AUDIT_VIEW)) {
            return false;
        }
        AuditEventService.ReadScope scope = AuditEventService.ReadScope.of(auth, AUDIT_VIEW);
        return audit.searchOperationEventsPage(BUSINESS_TYPE, id, null, null, null, null, 1, 1, scope.merchantId(), scope.projectIds()).total() > 0;
    }

    private static ApiException notOwner() {
        return ApiException.forbidden("AI_PREFILL_OWNER_ONLY", "这批 AI 预填只有发起人本人和有权查看操作日志的人能看");
    }

    private static void requireOpen(PrefillBatch batch) {
        if (!batch.open()) {
            throw ApiException.conflict("AI_PREFILL_BATCH_CLOSED", "这批 AI 预填已经结束，不能再改");
        }
    }

    private static long undecided(PrefillBatch batch) {
        return batch.rows().stream().filter(PrefillRow::undecided).count();
    }

    /** 模型给的单选原值配上中文名；不在可选项里的丢掉，这个字段就没有建议。 */
    private static Map<String, PrefillRow.Suggestion> named(PrefillScene scene, PrefillBatch batch, List<PrefillRow> rows,
                                                            Map<String, PrefillRow.Suggestion> given) {
        if (given == null) {
            return null;
        }
        Map<String, List<Map<String, String>>> options = scene.choices(batch);
        Map<String, PrefillRow.Suggestion> named = new HashMap<>();
        for (PrefillRow row : rows) {
            PrefillRow.Suggestion one = given.get(row.rowKey());
            if (one != null) {
                Map<String, Object> values = new HashMap<>(one.values());
                row.fields().stream().filter(PrefillRow.Field::single)
                        .forEach(field -> values.computeIfPresent(field.key(), (key, value) -> option(options, key, value)));
                named.put(row.rowKey(), new PrefillRow.Suggestion(values, one.reason()));
            }
        }
        return named;
    }

    /** 人交的单选原值配上中文名；不在可选项里的 400。 */
    private static Map<String, Object> chosen(PrefillScene scene, PrefillBatch batch, PrefillRow row, Map<String, Object> values) {
        if (row.fields().stream().noneMatch(PrefillRow.Field::single)) {
            return values;
        }
        Map<String, List<Map<String, String>>> options = scene.choices(batch);
        Map<String, Object> next = new HashMap<>(values);
        for (PrefillRow.Field field : row.fields()) {
            if (field.single() && next.get(field.key()) != null) {
                Map<String, String> option = option(options, field.key(), next.get(field.key()));
                if (option == null) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "「" + field.label() + "」选的不在可选项里，请重新选");
                }
                next.put(field.key(), option);
            }
        }
        return next;
    }

    private static Map<String, String> option(Map<String, List<Map<String, String>>> options, String key, Object value) {
        return options.getOrDefault(key, List.of()).stream().filter(option -> value.equals(PrefillRow.raw(option))).findFirst().orElse(null);
    }

    private static List<PrefillRow> shown(PrefillBatch batch) {
        return batch.rows().stream().filter(row -> !row.hidden()).toList();
    }

    private PrefillBatch change(String id, UnaryOperator<PrefillBatch> step) {
        String owner = auth.currentActor().id();
        return tx.execute(status -> {
            PrefillBatch next = step.apply(repository.lock(id, owner));
            repository.update(next);
            return next;
        });
    }

    /** 整批输入与可选项只给本人；候选行没有建议的不给，只报个数。 */
    private BatchView view(PrefillBatch batch) {
        boolean mine = owned(batch);
        List<Options> options = !mine || !batch.open() ? List.of() : scene(batch.scene()).choices(batch).entrySet().stream()
                .map(one -> new Options(one.getKey(), one.getValue())).toList();
        String owner = batch.ownerUserId();
        String name = names.staffNames(List.of(owner)).get(owner);
        return new BatchView(batch.id(), batch.scene(), batch.target(), batch.status(), name == null ? owner : name + "（" + owner + "）", batch.model(),
                (int) count(batch, PrefillRow::pending), (int) count(batch, row -> row.hidden() && !row.pending()), shown(batch), options,
                mine ? batch.input() : null, batch.confirmedAt(), batch.createdAt());
    }

    /** 留痕只写条数与模型名，不写任何价格（BSM:1672 查看价格单独授权，操作日志不核价格权限）。 */
    private void record(String event, PrefillBatch batch) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("scene", batch.scene());
        detail.put("total_count", shown(batch).size());
        if (batch.model() != null) {
            detail.put("model", batch.model());
        }
        if (!"ai_prefill.batch.created".equals(event)) {
            detail.put("as_suggested_count", count(batch, row -> row.accepted() && row.hasSuggestion() && row.asSuggested()));
            detail.put("changed_count", count(batch, row -> row.accepted() && row.hasSuggestion() && !row.asSuggested()));
            detail.put("filled_by_hand_count", count(batch, row -> row.accepted() && !row.hasSuggestion() && !row.hidden()));
            detail.put("skipped_count", count(batch, row -> PrefillRow.SKIP.equals(row.decision())));
        }
        audit.recordSuccess(event, scene(batch.scene()).permissionCode(batch.target()), BUSINESS_TYPE, batch.id(), null, null, detail);
    }

    private static long count(PrefillBatch batch, Predicate<PrefillRow> test) {
        return batch.rows().stream().filter(test).count();
    }
}
