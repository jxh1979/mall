package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroVersion;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroApplicationRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CR 段第 395 条 395-R1（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，
 * 追溯的范围与影响金额逐笔留痕。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82「申请时系统按新版本
 * 逐笔重算、列出逐笔影响金额；最高权限批准后（本人提交不需审批）自动补记调整、多退少补；原单锁定版本不改，另记追溯记录」）：追溯适用申请。
 *
 * <p>提交：选一个已生效的配置版本（待生效版本的追溯范围还没过完，不收；控制席自定 85）、填追溯起始日期（须早于该版本生效起始日期，追溯到生效起始日期
 * 前一日）与理由；按该类型重算器逐笔列出范围内单据的影响金额。最高权限本人提交的当即执行；其他人提交的进统一审批的最高权限策略（{@link #ACTION}），批准即执行、驳回作废。
 * <p>执行：先核范围内数据已标最终（ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」，未最终的 409、不执行），再按执行时
 * 单据现状重算（原金额＝单据现记金额＋此前已执行的追溯调整，同一单据不会重复补记），逐笔经重算器补记调整、明细记调整记录编号；原单据与其锁定的版本不改。
 */
@Service
public class SettlementConfigRetroService {

    /** 统一审批策略动作（SupervisorReviewService 同名策略，最高权限）。 */
    public static final String ACTION = "settlement.config.retroactive_apply";
    public static final String OBJECT = "settlement_config_retro_application";
    private static final String TABLE = "settlement_config_retro_applications";
    private static final String PERM = "settlement.config.manage";

    private final JdbcSettlementConfigRetroRepository repository;
    private final List<SettlementConfigRetroRecalculator> recalculators;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final AuthorizationService auth;
    private final AuditEventService audit;

    public SettlementConfigRetroService(JdbcSettlementConfigRetroRepository repository,
                                        List<SettlementConfigRetroRecalculator> recalculators,
                                        IdempotencyService idempotency, SupervisorReviewService reviews,
                                        SupervisorReviewRepository reviewRepository, AuthorizationService auth, AuditEventService audit) {
        this.repository = repository;
        this.recalculators = recalculators;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.auth = auth;
        this.audit = audit;
    }

    /** 申请页：可申请追溯的已生效版本与最近的申请（含逐笔明细）。 */
    public RetroOverview overview() {
        List<RetroVersion> versions = new ArrayList<>();
        recalculators.forEach(r -> versions.addAll(r.versions()));
        return new RetroOverview(versions, repository.recent());
    }

    @Transactional
    public RetroApplication submit(RetroApplicationRequest request, String actorId) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体不能为空");
        }
        String idem = requireText(request.idempotencyKey(), "idempotency_key");
        SettlementConfigRetroRecalculator recalculator = recalculator(requireText(request.configType(), "config_type"));
        RetroVersion version = recalculator.version(requireText(request.configId(), "config_id"));
        if (version == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "只能对已生效且填了生效起始日期的配置版本申请追溯（待生效版本须到生效起始日期转正后再申请）");
        }
        LocalDate retroFrom;
        try {
            retroFrom = LocalDate.parse(requireText(request.retroFrom(), "retro_from"));
        } catch (DateTimeParseException error) {
            throw ApiException.badRequest("VALIDATION_FAILED", "追溯起始日期须为有效日期");
        }
        if (!retroFrom.isBefore(version.effectiveFrom())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "追溯起始日期须早于该版本的生效起始日期（" + version.effectiveFrom() + "）");
        }
        String reason = requireText(request.reason(), "reason");
        LocalDate retroTo = version.effectiveFrom().minusDays(1);
        String id = idempotency.execute("settlementConfigSubmitRetroApplication", idem, request, () -> {
            String landed = "scra_" + Hashing.idempotencyCode(actorId + "|" + idem);
            boolean master = auth.isMasterAuthority(auth.currentActor());
            List<RetroItem> items = master ? List.of() : recalculate(recalculator, version.configId(), retroFrom, retroTo, false, landed);
            long total = items.stream().mapToLong(RetroItem::impactCent).sum();
            repository.insertApplication(landed, version.configType(), version.configId(), retroFrom, retroTo, reason, actorId, total);
            items.forEach(item -> repository.insertItem(landed, item));
            Map<String, Object> metadata = new LinkedHashMap<>(Map.of("config_type", version.configType(), "config_id", version.configId(),
                    "retro_from", retroFrom.toString(), "retro_to", retroTo.toString(), "reason", reason));
            if (master) {
                metadata.put("master_self_initiated", true);
                audit.recordSuccess("settlement.config.retro_application.submitted", PERM, TABLE, landed, null, idem, metadata);
                execute(landed, recalculator, version.configId(), retroFrom, retroTo, true);
                return landed;
            }
            String snapshot = reason + "\n" + version.summary() + "；追溯范围 " + retroFrom + " 至 " + retroTo
                    + "；逐笔 " + items.size() + " 笔，影响金额合计 " + total + " 分（正＝少补，负＝多退）";
            var decision = reviews.evaluate(new SupervisorReviewEvaluateRequest(idem + ":review", snapshot, List.of(), ACTION, OBJECT,
                    landed, Math.abs(total), snapshot, null, List.of()));
            if (!"pending_review".equals(decision.reviewStatus()) || !"top_authority".equals(decision.approvalLevel())) {
                throw ApiException.conflict("RETRO_APPLICATION_APPROVAL_REQUIRED", "追溯适用申请必须进入最高权限审批");
            }
            repository.setReview(landed, decision.reviewId());
            metadata.put("review_id", decision.reviewId());
            metadata.put("item_count", items.size());
            metadata.put("impact_total_cent", total);
            audit.recordSuccess("settlement.config.retro_application.submitted", PERM, TABLE, landed, null, idem, metadata);
            return landed;
        }, String.class);
        return repository.find(id);
    }

    /** 最高权限审批结果回写（照高价值判定阈值 highValueThresholdDecided，核对象、动作、持久化状态与申请上的审批单号）：批准即执行，驳回作废。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord decision) {
        if (!OBJECT.equals(decision.objectType()) || !ACTION.equals(decision.actionType())
                || !List.of("approved", "rejected").contains(decision.reviewStatus())) {
            return;
        }
        var persisted = reviewRepository.findSupervisorReviewById(decision.reviewId()).orElse(null);
        RetroApplication application = repository.lockPending(decision.objectId());
        if (persisted == null || !Objects.equals(persisted.objectId(), decision.objectId())
                || !Objects.equals(persisted.reviewStatus(), decision.reviewStatus())
                || application == null || !Objects.equals(application.reviewId(), decision.reviewId())) {
            return;
        }
        if ("approved".equals(decision.reviewStatus())) {
            execute(application.id(), recalculator(application.configType()), application.configId(), application.retroFrom(),
                    application.retroTo(), false);
        } else {
            repository.markRejected(application.id(), Instant.now());
            audit.recordSuccess("settlement.config.retro_application.rejected", PERM, TABLE, application.id(), null, null,
                    Map.of("review_id", decision.reviewId()));
        }
    }

    /** 执行：范围内数据须已标最终（否则 409、不执行），再按执行时单据现状逐笔重算、补记调整，明细换成执行结果（含调整记录编号），申请置已执行。 */
    private void execute(String id, SettlementConfigRetroRecalculator recalculator, String configId, LocalDate from, LocalDate to,
                         boolean masterSelf) {
        recalculator.requireFinal(configId, from, to);
        List<RetroItem> items = recalculate(recalculator, configId, from, to, true, id);
        repository.deleteItems(id);
        items.forEach(item -> repository.insertItem(id, item));
        long total = items.stream().mapToLong(RetroItem::impactCent).sum();
        repository.markExecuted(id, total, Instant.now());
        Map<String, Object> metadata = new LinkedHashMap<>(Map.of("config_id", configId, "item_count", items.size(),
                "impact_total_cent", total));
        if (masterSelf) {
            metadata.put("master_self_initiated", true);
        }
        audit.recordSuccess("settlement.config.retro_application.executed", PERM, TABLE, id, null, null, metadata);
    }

    /** 逐笔：原金额＝单据现记金额＋此前已执行的追溯调整，影响＝重算－原；影响为零的不列。post 为真时逐笔补记调整。 */
    private List<RetroItem> recalculate(SettlementConfigRetroRecalculator recalculator, String configId, LocalDate from, LocalDate to,
                                        boolean post, String applicationId) {
        List<RetroDocument> documents = recalculator.recalculate(configId, from, to);
        Map<String, Map<String, Long>> prior = new LinkedHashMap<>();
        List<RetroItem> items = new ArrayList<>();
        for (RetroDocument document : documents) {
            long original = document.documentAmountCent() + prior
                    .computeIfAbsent(document.documentType(), repository::executedImpacts).getOrDefault(document.documentId(), 0L);
            long impact = document.retroAmountCent() - original;
            if (impact == 0L) {
                continue;
            }
            items.add(new RetroItem(document.documentType(), document.documentId(), document.businessDate(), document.originalConfigId(),
                    original, document.retroAmountCent(), impact, post ? recalculator.post(applicationId, document, impact) : null));
        }
        return items;
    }

    private SettlementConfigRetroRecalculator recalculator(String configType) {
        return recalculators.stream().filter(r -> r.configType().equals(configType)).findFirst()
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "该配置类型不能申请追溯适用"));
    }

    /** 申请页数据：可申请追溯的版本与最近的申请。 */
    public record RetroOverview(List<RetroVersion> versions, List<RetroApplication> applications) {
    }

    /** 追溯适用申请（含逐笔明细）。 */
    public record RetroApplication(String id, String configType, String configId, LocalDate retroFrom, LocalDate retroTo, String reason,
                                   String status, String reviewId, long impactTotalCent, String submittedBy, Instant submittedAt,
                                   Instant decidedAt, Instant executedAt, List<RetroItem> items) {
    }

    /** 逐笔明细：影响金额正＝少补、负＝多退；adjustmentRef 为执行时补记的调整记录编号。 */
    public record RetroItem(String documentType, String documentId, LocalDate businessDate, String originalConfigId,
                            long originalAmountCent, long retroAmountCent, long impactCent, String adjustmentRef) {
    }
}
