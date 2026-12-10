package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.chain.ApprovalChainNode;
import com.complex.platform.governance.chain.ApprovalChainService;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DP 段第 512 条 512-R2（规矩 62「票价、上架票种、恢复在售、改权益组成会超池时可提申请」；2026-12-10 18DP 控制席判定第 2、5 点）：票务三类改动
 * （票种规则版本、票种恢复在售、价格规则恢复在售）的超池审批申请——谁能提（与原动作发起或生效那一步同闸）、改动发起人、在保存点里重放这项改动，以及列表里
 * 改动内容的中文摘要。试算、落申请与审批在结算配置中心（{@code PassPoolOverflowService}）。
 */
@Component
public class PassPoolOverflowChanges {

    public static final String RULE_VERSION = "ticket_rule_version";
    public static final String TYPE_UNARCHIVE = "ticket_type_unarchive";
    public static final String PRICE_RULE_UNARCHIVE = "ticket_price_rule_unarchive";

    /** 一项挂起的票务改动：试算哪张票、谁发起的、在保存点里重放它。 */
    public record TicketChange(String ticketTypeId, String initiatedBy, Runnable replay) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final TicketTypeRuleVersionService versions;
    private final TicketCatalogService catalog;
    private final TicketTypeWriteScope writeScope;
    private final SupervisorReviewRepository reviews;
    private final TicketingRepository repository;

    public PassPoolOverflowChanges(JdbcTemplate jdbc, AuthorizationService auth, TicketTypeRuleVersionService versions,
                                   TicketCatalogService catalog, TicketTypeWriteScope writeScope, SupervisorReviewRepository reviews,
                                   TicketingRepository repository) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.versions = versions;
        this.catalog = catalog;
        this.writeScope = writeScope;
        this.reviews = reviews;
        this.repository = repository;
    }

    /**
     * 按原动作的闸认人：票价、上架、权益组成是该规则版本的提交人，或复核单当前节点的审批人与被转发人；恢复在售照原取消存档入口的权限与域闸；最高权限都能提。
     * 改动已不在待生效状态的 400。
     */
    public TicketChange resolve(String changeType, String changeId) {
        AccessActor actor = auth.currentActor();
        return switch (changeType) {
            case RULE_VERSION -> ruleVersion(changeId, actor);
            case TYPE_UNARCHIVE -> {
                auth.requirePermission("ticket.product.manage");
                writeScope.requireWrite(changeId);
                if (jdbc.queryForObject("SELECT count(*) FROM ticket_types WHERE id = ? AND archived_at IS NOT NULL", Integer.class, changeId) == 0) {
                    throw notPending();
                }
                yield new TicketChange(changeId, actor.id(), () -> catalog.archiveTicketType(changeId, false, null, actor.id()));
            }
            case PRICE_RULE_UNARCHIVE -> {
                auth.requirePermission("ticket.price_variant.manage");
                writeScope.requirePriceRule(changeId);
                List<String> types = jdbc.queryForList("SELECT ticket_type_id FROM ticket_price_rules WHERE id = ? AND archived_at IS NOT NULL",
                        String.class, changeId);
                if (types.isEmpty()) {
                    throw notPending();
                }
                yield new TicketChange(types.getFirst(), actor.id(), () -> catalog.archivePriceRule(changeId, false, null, actor.id()));
            }
            default -> throw new IllegalArgumentException(changeType);
        };
    }

    private TicketChange ruleVersion(String id, AccessActor actor) {
        if (!jdbc.queryForList("SELECT status FROM ticket_type_rule_versions WHERE id = ?", String.class, id).contains("pending_review")) {
            throw notPending();
        }
        TicketTypeRuleVersionView v = versions.find(id);
        if (!auth.isMasterAuthority(actor) && !actor.id().equals(v.submittedBy()) && !currentApprover(v.reviewId(), actor.id())) {
            throw ApiException.forbidden("SUPERVISOR_NOT_CURRENT_APPROVER",
                    "超池审批申请须由这版票种规则的提交人或该审批单当前节点的审批人提交");
        }
        return new TicketChange(v.ticketTypeId(), v.submittedBy(), () -> versions.apply(v.ticketTypeId(), v, Instant.now()));
    }

    /** 同 SupervisorReviewService 裁决当前节点的 user 分支：当前节点的审批人或被转发人。 */
    private boolean currentApprover(String reviewId, String actorId) {
        return reviewId != null && ApprovalChainService.currentNodes(reviews.listChainNodes(reviewId)).stream()
                .anyMatch(node -> actorId.equals(node.forwardedTo())
                        || ApprovalChainNode.KIND_USER.equals(node.approverKind()) && actorId.equals(node.approverId()));
    }

    /**
     * 改动内容（控制席判定第 5 点）：票价类写票名与改前→改后的价格，上架写票名，权益组成写增减的权益（与现在在卖的比）；恢复在售写票名或价格规则名。
     */
    public String summary(String changeType, String changeId) {
        return switch (changeType) {
            case TYPE_UNARCHIVE -> "恢复在售：" + ticketName(changeId);
            case PRICE_RULE_UNARCHIVE -> jdbc.query("SELECT ticket_type_id, variant_type FROM ticket_price_rules WHERE id = ?",
                    (rs, i) -> "恢复在售：" + ticketName(rs.getString(1)) + "的"
                            + TicketTypeRuleVersionService.VARIANT_NAMES.getOrDefault(rs.getString(2), rs.getString(2)), changeId)
                    .stream().findFirst().orElse("恢复在售：价格规则已删除");
            default -> versionSummary(changeId);
        };
    }

    /**
     * 票还没上架的写「上架：票名」；已上架的与现在在卖的（现表，297-R1 起生效版即套回现表）逐项比——所以须在本版套回现表之前取，由结算配置中心
     * 落申请时取一次存下（PassPoolOverflowSummary，R1 修复意见 1）。
     */
    private String versionSummary(String id) {
        TicketTypeRuleVersionView v = versions.find(id);
        TicketTypeRecord live = repository.findTicketTypeById(v.ticketTypeId()).orElse(null);
        if (live == null || !"published".equals(live.status())) {
            return "上架：" + ticketName(v.ticketTypeId());
        }
        List<String> parts = new ArrayList<>();
        price(parts, "平日价", live.weekdayPriceCent(), v.weekdayPriceCent());
        price(parts, "周末价", live.weekendPriceCent(), v.weekendPriceCent());
        price(parts, "节假日价", live.holidayPriceCent(), v.holidayPriceCent());
        diff(parts, "新增", "去掉", texts(repository.listPriceRules(true).stream().filter(r -> live.id().equals(r.ticketTypeId()))
                        .map(TicketTypeRuleVersionView.PriceRule::of).toList(), TicketTypeRuleVersionView.PriceRule::id, TicketTypeRuleVersionService::priceRuleText),
                texts(v.priceRules(), TicketTypeRuleVersionView.PriceRule::id, TicketTypeRuleVersionService::priceRuleText));
        diff(parts, "新增", "去掉", texts(repository.listDynamicPricingRules().stream()
                        .filter(r -> live.id().equals(r.ticketTypeId()) && "published".equals(r.status())).map(TicketTypeRuleVersionView.DynamicPricingRule::of)
                        .toList(), TicketTypeRuleVersionView.DynamicPricingRule::id, r -> "动态价「" + r.ruleName() + "」"),
                texts(v.dynamicPricingRules(), TicketTypeRuleVersionView.DynamicPricingRule::id, r -> "动态价「" + r.ruleName() + "」"));
        diff(parts, "加权益 ", "减权益 ", texts(repository.listTicketTypeEntitlements(live.id()), TicketTypeEntitlementRecord::id,
                        b -> templateName(b.entitlementTemplateId()) + " " + b.quantity() + " 份"),
                texts(v.entitlements(), TicketTypeRuleVersionView.Entitlement::bindingId, e -> e.templateName() + " " + e.quantity() + " 份"));
        return live.ticketName() + "：" + (parts.isEmpty() ? "价格与权益组成不变" : String.join("；", parts));
    }

    private String templateName(String templateId) {
        return jdbc.queryForList("SELECT name FROM entitlement_templates WHERE id = ?", String.class, templateId).stream().findFirst().orElse("已删除的权益");
    }

    private static void price(List<String> parts, String label, Long before, Long after) {
        if (!Objects.equals(before, after)) {
            parts.add(label + " " + TicketTypeRuleVersionService.yuan(before) + "→" + TicketTypeRuleVersionService.yuan(after));
        }
    }

    private static <T> Map<String, String> texts(List<T> items, Function<T, String> key, Function<T, String> text) {
        Map<String, String> out = new LinkedHashMap<>();
        items.forEach(item -> out.put(key.apply(item), text.apply(item)));
        return out;
    }

    /** 按编号比：新版有旧版没有的写「新增」，旧版有新版没有的写「去掉」，同编号内容变了写「改前→改后」。 */
    private static void diff(List<String> parts, String added, String removed, Map<String, String> before, Map<String, String> after) {
        after.forEach((id, text) -> {
            String old = before.get(id);
            if (old == null) {
                parts.add(added + text);
            } else if (!old.equals(text)) {
                parts.add(old + "→" + text);
            }
        });
        before.forEach((id, text) -> {
            if (!after.containsKey(id)) {
                parts.add(removed + text);
            }
        });
    }

    private String ticketName(String ticketTypeId) {
        return jdbc.queryForList("SELECT ticket_name FROM ticket_types WHERE id = ?", String.class, ticketTypeId).stream().findFirst()
                .orElse("已删除的票种");
    }

    private static ApiException notPending() {
        return ApiException.badRequest("VALIDATION_FAILED", "这项改动已不在待生效状态");
    }
}
