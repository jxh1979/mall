package com.complex.platform.finance;

// 文件版本：V0.02

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 ET 段第 753 条 753-R1 封账四流核对配置（BSM:1804「四流的四个核对项及各自的核对方法，由财务按业务类型逐类配置，经审批后生效」；BSM:2036；
 * BSM:521「每次改动生成新版本，必须填写生效起始日期……审批通过后按指定日期生效」）。
 * <ul>
 *   <li>全平台一套，整份提交、整份生效；核对项名称与方法全由财务填，不预置。写入须有全部项目范围。</li>
 *   <li>业务类型由系统按来源固定（{@link #TYPES}），财务不能起名、归组或增删（第十八批裁决 65；BSM:521「不得在后台自行增删」）。</li>
 *   <li>提交人的直接上级批准（规矩 14、39），最高权限本人提交直接生效（规矩 3）；待审的由提交人本人或最高权限撤回（规矩 48）。</li>
 * </ul>
 */
@Service
public class FinanceFourFlowConfigService {

    static final String OBJECT = "finance_four_flow_config";
    static final String ACTION = "finance.four_flow_config.adjust";
    static final String MANAGE = "finance.four_flow_config.manage";
    private static final String EVENT = "finance.four_flow_config.";
    private static final int ITEMS_PER_TYPE = 4;
    private static final String SELECT = "SELECT * FROM finance_four_flow_config_versions";

    /** 业务类型目录（键→中文名）：日结七个来源在前，台账来源按键排在后。 */
    public static final Map<String, String> TYPES;

    static {
        Map<String, String> types = new LinkedHashMap<>();
        // 日结来源的中文名同前端 fieldLabels.ts 的 source_stream；low_value_difference 是结转差异，不是业务。
        types.put("official_ticket", "官方售票");
        types.put("channel_ticket", "渠道售票");
        types.put("bar", "酒吧");
        types.put("amusement", "游乐");
        types.put("supply_cost", "供应链成本");
        types.put("thirdparty_reflow", "第三方回流");
        types.put("bar_deposit", "订台定金");
        Map<String, String> ledger = new TreeMap<>(FinanceService.AR_AP_SOURCE_TYPE_LABELS);
        // 前三个只用于开票清单、从不写进台账；售票已按官方、渠道列出；合同物业费并入同名的物业费；商户卡平台不代收（BSM:833）。
        ledger.keySet().removeAll(Set.of("retro_adjustment", "single_bar_service_fee_retro", "inventory_lending", "ticket_order",
                "contract_property_fee", "stored_value_consume"));
        types.putAll(ledger);
        TYPES = Collections.unmodifiableMap(types);
    }

    /** 一个核对项：名称与核对方法。 */
    public record Item(String name, String method) {
    }

    /** 一类业务的四个核对项（提交与存库的形状）。 */
    public record TypeItems(String type, List<Item> items) {
    }

    public record TypeView(String type, String typeLabel, List<Item> items) {
    }

    /** 目录里的一类业务。 */
    public record TypeOption(String type, String typeLabel) {
    }

    /** 一个配置版本。status：pending_review 审批中、approved 已批准、rejected 已驳回、withdrawn 已撤回；两个姓名只在 {@link #view} 里带。 */
    public record Version(String id, List<TypeView> types, LocalDate effectiveFrom, String reason, String status, String submittedBy,
                          String submittedByName, Instant submittedAt, String reviewId, String decidedBy, String decidedByName, Instant decidedAt) {

        Version withNames(Map<String, String> names) {
            return new Version(id, types, effectiveFrom, reason, status, submittedBy, names.get(submittedBy), submittedAt, reviewId, decidedBy,
                    names.get(decidedBy), decidedAt);
        }
    }

    /** 今天生效的版本（没有为空）、全部版本（新提交的在前）、业务类型目录。 */
    public record Configs(Version current, List<Version> versions, List<TypeOption> types) {
    }

    public record SubmitRequest(String idempotencyKey, List<TypeItems> types, LocalDate effectiveFrom, String reason) {
    }

    public record WithdrawRequest(String idempotencyKey) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AuditedOperationExecutor operations;
    private final AuditEventService audit;
    private final AuditDisplayNames displayNames;
    private final SupervisorReviewService reviews;
    private final ObjectMapper json;

    public FinanceFourFlowConfigService(JdbcTemplate jdbc, AuthorizationService auth, AuditedOperationExecutor operations, AuditEventService audit,
                                        AuditDisplayNames displayNames, SupervisorReviewService reviews, ObjectMapper json) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.operations = operations;
        this.audit = audit;
        this.displayNames = displayNames;
        this.reviews = reviews;
        this.json = json;
    }

    public Configs view() {
        auth.requirePermission(MANAGE);
        auth.requirePlatformScope();
        return operations.readSingle(AuditedOperation.of(EVENT + "viewed", EVENT + "view_failed", MANAGE, OBJECT), () -> {
            List<Version> versions = jdbc.query(SELECT + " ORDER BY submitted_at DESC, id", this::row);
            Map<String, String> names = displayNames.staffNames(versions.stream()
                    .flatMap(v -> Stream.of(v.submittedBy(), v.decidedBy())).filter(Objects::nonNull).collect(Collectors.toSet()));
            Version current = current(LocalDate.now(LocalZone.ID));
            return new Configs(current == null ? null : current.withNames(names), versions.stream().map(v -> v.withNames(names)).toList(),
                    TYPES.entrySet().stream().map(e -> new TypeOption(e.getKey(), e.getValue())).toList());
        }, configs -> "all");
    }

    /** 整份提交：已有待审的 409；没有直接上级由复核服务抛 409 DIRECT_SUPERIOR_REQUIRED。 */
    @Transactional
    public Version submit(SubmitRequest r) {
        requireWrite();
        if (r == null) {
            throw invalid("请求内容不能为空");
        }
        AccessActor actor = auth.currentActor();
        boolean master = auth.isMasterAuthority(actor);
        return operations.executeWrite("submitFinanceFourFlowConfig", r.idempotencyKey(), r, Version.class,
                AuditedOperation.of(EVENT + "submitted", EVENT + "submit_failed", MANAGE, OBJECT), () -> {
                    List<TypeItems> types = validTypes(r.types());
                    LocalDate from = r.effectiveFrom();
                    if (from == null) {
                        throw invalid("须填写生效起始日期");
                    }
                    if (from.isBefore(LocalDate.now(LocalZone.ID))) {
                        throw invalid("生效起始日期不能早于今天");
                    }
                    String reason = text(r.reason(), 500, "理由");
                    jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { }, "four-flow-config");
                    if (jdbc.queryForObject("SELECT count(*) FROM finance_four_flow_config_versions WHERE status = 'pending_review'",
                            Integer.class) > 0) {
                        throw ApiException.conflict("FOUR_FLOW_CONFIG_PENDING", "已有一份待审批的封账四流核对配置，批准、驳回或撤回后才能再提交");
                    }
                    String id = "ffc_" + UUID.randomUUID().toString().replace("-", "");
                    String reviewId = master ? null : reviews.evaluate(new SupervisorReviewEvaluateRequest(r.idempotencyKey() + ":review", reason,
                            List.of(), ACTION, OBJECT, id, null, summary(types, from, reason), null, List.of())).reviewId();
                    jdbc.update("INSERT INTO finance_four_flow_config_versions (id, types, effective_from, reason, status, submitted_by, submitted_at,"
                                    + " review_id, decided_by, decided_at) VALUES (?, ?::jsonb, ?, ?, ?, ?, clock_timestamp(), ?, ?,"
                                    + " CASE WHEN ? THEN clock_timestamp() END)",
                            id, encode(types), from, reason, master ? "approved" : "pending_review", actor.id(), reviewId,
                            master ? actor.id() : null, master);
                    return find(id);
                }, saved -> ((Version) saved).id(), Map.of("master_self_initiated", master));
    }

    /** 撤回待审版本：提交人本人或最高权限，复核单一并记已撤回。锁序复核单→版本行，同审批回写 {@link #decided}。 */
    @Transactional
    public Version withdraw(String id, WithdrawRequest request) {
        requireWrite();
        return operations.executeWrite("withdrawFinanceFourFlowConfig", request == null ? null : request.idempotencyKey(), Map.of("id", id),
                Version.class, AuditedOperation.of(EVENT + "withdrawn", EVENT + "withdraw_failed", MANAGE, OBJECT), () -> {
                    Version version = find(id);
                    AccessActor actor = auth.currentActor();
                    if (!actor.id().equals(version.submittedBy()) && !auth.isMasterAuthority(actor)) {
                        throw ApiException.forbidden("FOUR_FLOW_CONFIG_SUBMITTER_ONLY", "只有提交人本人或最高权限可以撤回");
                    }
                    reviews.cancelPendingReview(version.reviewId(), actor.id(), "封账四流核对配置已撤回", true);
                    if (jdbc.update("UPDATE finance_four_flow_config_versions SET status = 'withdrawn' WHERE id = ? AND status = 'pending_review'",
                            id) == 0) {
                        throw ApiException.conflict("FOUR_FLOW_CONFIG_NOT_WITHDRAWABLE", "只有待审批的封账四流核对配置可以撤回");
                    }
                    return find(id);
                }, saved -> ((Version) saved).id(), Map.of());
    }

    /** 复核终态回写：只认本动作与对象、仍待审且复核单号相符、复核表里确有该终态的行（照 InvoiceSubjectRuleService#decided）。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!OBJECT.equals(d.objectType()) || !ACTION.equals(d.actionType()) || !Set.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        if (jdbc.update("UPDATE finance_four_flow_config_versions SET status = ?, decided_by = ?, decided_at = clock_timestamp()"
                        + " WHERE id = ? AND status = 'pending_review' AND review_id = ? AND EXISTS (SELECT 1 FROM supervisor_review_decisions"
                        + " WHERE review_id = ? AND action_type = ? AND object_type = ? AND object_id = ? AND review_status = ?)",
                d.reviewStatus(), auth.currentActor().id(), d.objectId(), d.reviewId(), d.reviewId(), ACTION, OBJECT, d.objectId(),
                d.reviewStatus()) > 0) {
            audit.recordSuccess(EVENT + d.reviewStatus(), MANAGE, OBJECT, d.objectId(), null, null, Map.of("review_id", d.reviewId()));
        }
    }

    /** 某一天生效的已批准版本，没有返回空。封账与核对传办理当天。 */
    public Version current(LocalDate day) {
        return jdbc.query(SELECT + " WHERE status = 'approved' AND effective_from <= ? ORDER BY effective_from DESC, decided_at DESC LIMIT 1",
                this::row, day).stream().findFirst().orElse(null);
    }

    private void requireWrite() {
        auth.requirePermission(MANAGE);
        if (!auth.allowsPlatformScope(auth.currentActor(), MANAGE)) {
            throw ApiException.forbidden("PLATFORM_SCOPE_REQUIRED", "封账四流核对配置全平台统一，须有全部项目范围的授权");
        }
    }

    private static List<TypeItems> validTypes(List<TypeItems> types) {
        if (types == null || types.isEmpty()) {
            throw invalid("请至少配置一类业务的核对项");
        }
        Set<String> seen = new HashSet<>();
        List<TypeItems> valid = new ArrayList<>();
        for (TypeItems type : types) {
            String label = type == null ? null : TYPES.get(type.type());
            if (label == null) {
                throw invalid("第 " + (valid.size() + 1) + " 类不在业务类型目录里");
            }
            if (!seen.add(type.type())) {
                throw invalid("业务类型「" + label + "」重复");
            }
            if (type.items() == null || type.items().size() != ITEMS_PER_TYPE) {
                throw invalid("「" + label + "」须填满四个核对项");
            }
            Set<String> names = new HashSet<>();
            List<Item> items = new ArrayList<>();
            for (Item item : type.items()) {
                String at = "「" + label + "」第 " + (items.size() + 1) + " 个核对项的";
                String name = text(item == null ? null : item.name(), 64, at + "名称");
                String method = text(item == null ? null : item.method(), 500, at + "核对方法");
                if (!names.add(name)) {
                    throw invalid("「" + label + "」的核对项名称「" + name + "」重复");
                }
                items.add(new Item(name, method));
            }
            valid.add(new TypeItems(type.type(), items));
        }
        return valid;
    }

    /** 复核摘要：审批人不一定有配置权限，只能凭它判断，所以新增与修改的类逐项写全名称与方法，改过的项附上原来的；比的是生效日当时会用到的已批准版本。 */
    private String summary(List<TypeItems> types, LocalDate from, String reason) {
        Version base = current(from);
        Map<String, TypeView> before = new LinkedHashMap<>();
        if (base != null) {
            base.types().forEach(type -> before.put(type.type(), type));
        }
        StringBuilder text = new StringBuilder("封账四流核对配置，").append(from).append(" 起生效");
        for (TypeItems type : types) {
            TypeView old = before.remove(type.type());
            if (old != null && old.items().equals(type.items())) {
                continue;
            }
            text.append("；").append(old == null ? "新增" : "修改").append("「").append(TYPES.get(type.type())).append("」：")
                    .append(IntStream.range(0, ITEMS_PER_TYPE).mapToObj(i -> {
                        Item item = type.items().get(i);
                        Item was = old == null ? item : old.items().get(i);
                        return itemText(item) + (was.equals(item) ? "" : "【原为 " + itemText(was) + "】");
                    }).collect(Collectors.joining("、")));
        }
        before.values().forEach(type -> text.append("；去掉「").append(type.typeLabel()).append("」"));
        return text.append("；理由：").append(reason).toString();
    }

    private static String itemText(Item item) {
        return item.name() + "（" + item.method() + "）";
    }

    private Version find(String id) {
        return jdbc.query(SELECT + " WHERE id = ?", this::row, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("FOUR_FLOW_CONFIG_NOT_FOUND", "封账四流核对配置版本不存在"));
    }

    private Version row(ResultSet rs, int n) throws SQLException {
        return new Version(rs.getString("id"),
                decode(rs.getString("types")).stream().map(t -> new TypeView(t.type(), TYPES.get(t.type()), t.items())).toList(),
                rs.getObject("effective_from", LocalDate.class), rs.getString("reason"), rs.getString("status"), rs.getString("submitted_by"), null,
                nullableInstant(rs, "submitted_at"), rs.getString("review_id"), rs.getString("decided_by"), null, nullableInstant(rs, "decided_at"));
    }

    private String encode(List<TypeItems> types) {
        try {
            return json.writeValueAsString(types);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<TypeItems> decode(String types) {
        try {
            return json.readValue(types, new TypeReference<>() { });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(String value, int max, String label) {
        if (value == null || value.isBlank()) {
            throw invalid("请填写" + label);
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw invalid(label + "不能超过 " + max + " 字");
        }
        return trimmed;
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }
}
