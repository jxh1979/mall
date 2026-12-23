package com.complex.platform.ops.golive;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.governance.PlatformService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 1058 条 1058-R1（BSM「上线前必须指定的工作」：「系统查得到的，由系统核对是否已配好；系统查不到的，由负责人填写结果并附凭证。全部完成后由最高权限本人
 * 确认上线；谁填的、谁确认的、什么时间，都要留痕。」；规矩 110）：逐项状态每次现算，不存；确认后不撤销，也不因后来的变化失效。
 * 没确认上线不拦任何营业功能，两张表只有本类读写。
 */
@Service
public class GoLiveService {

    private static final Logger log = LoggerFactory.getLogger(GoLiveService.class);
    private static final String VIEW = "ops.production_readiness.view";
    private static final String MANAGE = "ops.production_readiness.manage";
    private static final String BUSINESS_TYPE = "go_live";

    /** 整页：remainingCount 为还没完成的项数；confirmation 没确认时为空。 */
    public record Overview(String projectId, int remainingCount, List<GoLiveItem> items, Confirmation confirmation) {
    }

    /** 一项的填写：结果与凭证、不适用原因只会有一样；撤回不适用后都为空。 */
    public record GoLiveEntry(String projectId, String itemKey, String result, List<String> evidenceAttachmentIds, String notApplicableReason,
            String filledBy, Instant filledAt) {
    }

    public record Confirmation(String confirmedBy, String confirmedByName, Instant confirmedAt) {
    }

    /** action：fill 填结果（只限人工项，result 与 evidence_attachment_ids 都必填）、not_applicable 标不适用（原因必填）、withdraw 撤回不适用。 */
    public record EntryRequest(String projectId, String action, String result, List<String> evidenceAttachmentIds, String notApplicableReason,
            String idempotencyKey) {
    }

    public record ConfirmRequest(String projectId, String idempotencyKey) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final PlatformService platform;
    private final EvidenceAttachmentValidator attachments;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;
    private final AuditedOperationExecutor operations;
    private final AuditDisplayNames displayNames;
    private final ObjectMapper json;
    private final Map<String, Function<String, List<String>>> checks;

    GoLiveService(JdbcTemplate jdbc, AuthorizationService auth, PlatformService platform, EvidenceAttachmentValidator attachments,
            IdempotencyService idempotency, AuditEventService audit, AuditedOperationExecutor operations, AuditDisplayNames displayNames,
            ObjectMapper json, List<GoLiveChecks> checks) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.platform = platform;
        this.attachments = attachments;
        this.idempotency = idempotency;
        this.audit = audit;
        this.operations = operations;
        this.displayNames = displayNames;
        this.json = json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        this.checks = checks.stream().flatMap(group -> group.byKey().entrySet().stream())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        if (!this.checks.keySet().equals(GoLiveCatalog.autoKeys())) {
            throw new IllegalStateException("上线流程的自动核对与名单对不上");
        }
    }

    public Overview overview(String projectId) {
        return operations.readSingle(AuditedOperation.of("go_live.viewed", "go_live.view_failed", VIEW, BUSINESS_TYPE), () -> {
            String project = requireProject(projectId, VIEW);
            List<GoLiveItem> items = evaluate(project);
            return new Overview(project, missing(items).size(), items, confirmation(project));
        }, view -> ((Overview) view).projectId());
    }

    public GoLiveEntry change(String itemKey, EntryRequest request) {
        return operations.recordingFailure("go_live.item_change_failed", MANAGE, BUSINESS_TYPE, request.projectId(), request.idempotencyKey(), () -> {
            String project = requireProject(request.projectId(), MANAGE);
            GoLiveCatalog.CatalogItem item = GoLiveCatalog.ITEMS.stream().filter(one -> one.key().equals(itemKey)).findFirst()
                    .orElseThrow(() -> ApiException.notFound("GO_LIVE_ITEM_NOT_FOUND", "上线流程里没有这一项"));
            return idempotency.execute("changeGoLiveItem:" + project + ":" + itemKey, request.idempotencyKey(), request,
                    () -> changeOnce(project, item, request), GoLiveEntry.class);
        });
    }

    private GoLiveEntry changeOnce(String project, GoLiveCatalog.CatalogItem item, EntryRequest request) {
        switch (request.action() == null ? "" : request.action()) {
            case "fill" -> {
                if (item.auto()) {
                    throw ApiException.badRequest("GO_LIVE_ITEM_AUTO_CHECKED", "「" + item.name() + "」由系统核对，不能人工填成已完成");
                }
                String result = require(request.result(), "请填写结果");
                List<String> evidence = request.evidenceAttachmentIds();
                if (evidence == null || evidence.isEmpty()) {
                    throw invalid("请上传凭证");
                }
                attachments.requireExisting(evidence, "evidence_attachment_ids");
                save(project, item, request, "go_live.item_filled", result, evidence, null);
            }
            case "not_applicable" -> save(project, item, request, "go_live.item_marked_not_applicable", null, List.of(),
                    require(request.notApplicableReason(), "请写明不适用的原因"));
            case "withdraw" -> {
                GoLiveEntry entry = entries(project).get(item.key());
                if (entry == null || entry.notApplicableReason() == null) {
                    throw ApiException.conflict("GO_LIVE_NOT_MARKED", "「" + item.name() + "」没有标为不适用");
                }
                save(project, item, request, "go_live.item_not_applicable_withdrawn", null, List.of(), null);
            }
            default -> throw invalid("请选择填写结果、标为不适用或撤回不适用");
        }
        return entries(project).get(item.key());
    }

    /** 每次改动整行覆盖，原来填的内容在留痕里。 */
    private void save(String project, GoLiveCatalog.CatalogItem item, EntryRequest request, String event, String result, List<String> evidence,
            String reason) {
        jdbc.update("""
                INSERT INTO go_live_entries (project_id, item_key, result, evidence_attachment_ids, not_applicable_reason, filled_by, filled_at)
                VALUES (?, ?, ?, ?::jsonb, ?, ?, now())
                ON CONFLICT (project_id, item_key) DO UPDATE SET result = EXCLUDED.result, evidence_attachment_ids = EXCLUDED.evidence_attachment_ids,
                    not_applicable_reason = EXCLUDED.not_applicable_reason, filled_by = EXCLUDED.filled_by, filled_at = EXCLUDED.filled_at
                """, project, item.key(), result, write(evidence), reason, auth.currentActor().id());
        audit.recordSuccess(event, MANAGE, BUSINESS_TYPE, project, null, request.idempotencyKey(), Map.of("item_key", item.key(),
                "item_name", item.name(), "result", result == null ? "" : result, "evidence_attachment_ids", evidence,
                "reason", reason == null ? "" : reason));
    }

    /** 重新核对放在事务外：某一项检查的查询出错，不能连带让确认写不进去。 */
    public Confirmation confirm(ConfirmRequest request) {
        return operations.recordingFailure("go_live.confirm_failed", MANAGE, BUSINESS_TYPE, request.projectId(), request.idempotencyKey(), () -> {
            String project = requireProject(request.projectId(), MANAGE);
            if (!auth.isMasterAuthority(auth.currentActor())) {
                throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "只有最高权限本人能确认上线");
            }
            Confirmation existing = confirmation(project);
            if (existing != null) {
                return existing;
            }
            List<GoLiveItem> items = evaluate(project);
            List<String> missing = missing(items);
            if (!missing.isEmpty()) {
                throw ApiException.conflict("GO_LIVE_ITEMS_MISSING", "还差 " + missing.size() + " 项，不能确认上线：" + String.join("、", missing));
            }
            return idempotency.execute("confirmGoLive:" + project, request.idempotencyKey(), request, () -> {
                if (jdbc.update("INSERT INTO go_live_confirmations (project_id, confirmed_by, confirmed_at, items_snapshot)"
                        + " VALUES (?, ?, now(), ?::jsonb) ON CONFLICT (project_id) DO NOTHING", project, auth.currentActor().id(), write(items)) == 1) {
                    audit.recordSuccess("go_live.confirmed", MANAGE, BUSINESS_TYPE, project, null, request.idempotencyKey(),
                            Map.of("item_count", items.size()));
                }
                return confirmation(project);
            }, Confirmation.class);
        });
    }

    /** 整页写着各家店、各公司和员工的情况，商户账号、外包账号给了权限码也不能看、不能填（PGM:528、681）。 */
    private String requireProject(String projectId, String permission) {
        auth.requirePlatformScope();
        String project = auth.requireReachableProject(projectId, permission, AuthorizationService.PROJECT_OUT_OF_REACH);
        if (!platform.projectExists(project)) {
            throw ApiException.notFound("PROJECT_NOT_FOUND", "项目不存在");
        }
        return project;
    }

    private static List<String> missing(List<GoLiveItem> items) {
        return items.stream().filter(item -> "missing".equals(item.status())).map(GoLiveItem::name).toList();
    }

    private List<GoLiveItem> evaluate(String project) {
        Map<String, GoLiveEntry> entries = entries(project);
        Map<String, String> names = displayNames.staffNames(entries.values().stream().map(GoLiveEntry::filledBy).toList());
        return GoLiveCatalog.ITEMS.stream().map(item -> {
            // 撤回不适用后留下的空行按没填算
            GoLiveEntry entry = entries.get(item.key());
            boolean notApplicable = entry != null && entry.notApplicableReason() != null;
            boolean filled = entry != null && entry.result() != null;
            List<String> missing = notApplicable || filled ? List.of() : item.auto() ? check(project, item) : List.of(item.need());
            GoLiveEntry shown = notApplicable || filled ? entry : new GoLiveEntry(project, item.key(), null, List.of(), null, null, null);
            return new GoLiveItem(item.key(), item.category(), item.name(), item.auto() ? "auto" : "manual", item.where(), item.pageIds(), item.owner(),
                    notApplicable ? "not_applicable" : missing.isEmpty() ? "done" : "missing", missing, shown.result(), shown.evidenceAttachmentIds(),
                    shown.notApplicableReason(), shown.filledBy(), nameOf(names, shown.filledBy()), shown.filledAt());
        }).toList();
    }

    private List<String> check(String project, GoLiveCatalog.CatalogItem item) {
        try {
            return checks.get(item.key()).apply(project);
        } catch (RuntimeException error) {
            log.error("上线流程自动核对出错：综合体 {}，项目 {}", project, item.key(), error);
            return List.of("没查成，请联系信息技术");
        }
    }

    private Map<String, GoLiveEntry> entries(String project) {
        return jdbc.query("SELECT * FROM go_live_entries WHERE project_id = ?", (rs, n) -> new GoLiveEntry(project, rs.getString("item_key"),
                rs.getString("result"), readIds(rs.getString("evidence_attachment_ids")), rs.getString("not_applicable_reason"),
                rs.getString("filled_by"), rs.getTimestamp("filled_at").toInstant()), project).stream()
                .collect(Collectors.toMap(GoLiveEntry::itemKey, Function.identity()));
    }

    private Confirmation confirmation(String project) {
        return jdbc.query("SELECT confirmed_by, confirmed_at FROM go_live_confirmations WHERE project_id = ?", (rs, n) -> {
            String by = rs.getString("confirmed_by");
            return new Confirmation(by, nameOf(displayNames.staffNames(List.of(by)), by), rs.getTimestamp("confirmed_at").toInstant());
        }, project).stream().findFirst().orElse(null);
    }

    /** 最高权限没有员工档案，写「最高权限」；其余没登记姓名的写「未登记姓名」（同 RetroText#person）。 */
    private static String nameOf(Map<String, String> names, String userId) {
        return userId == null ? null : SessionIssuer.MASTER_USER_ID.equals(userId) ? "最高权限" : names.getOrDefault(userId, "未登记姓名");
    }

    private static String require(String value, String message) {
        String text = Strings.trimToNull(value);
        if (text == null) {
            throw invalid(message);
        }
        return text;
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private List<String> readIds(String text) {
        try {
            return json.readValue(text, new TypeReference<List<String>>() { });
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }
}
