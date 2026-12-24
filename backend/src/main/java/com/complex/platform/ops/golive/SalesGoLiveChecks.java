package com.complex.platform.ops.golive;

// 文件版本：V0.04

import com.complex.platform.common.api.ApiException;
import com.complex.platform.customer.CustomerTerms;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.finance.PaymentConfirmationService;
import com.complex.platform.finance.RefundAuthorizationService;
import com.complex.platform.finance.RefundAuthorizationService.RefundTier;
import com.complex.platform.ops.golive.PermissionHolders.Holding;
import com.complex.platform.settlement.JdbcSettlementBillRepository;
import com.complex.platform.ticketing.InternalSettlementPriceResolver;
import com.complex.platform.ticketing.SingleBarServiceFeeConfigPort;
import com.complex.platform.ticketing.TicketTypeEntitlementRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 上线流程自动核对：卖票与会员、收款与退款（第 1058 条 1058-R2）。 */
@Component
class SalesGoLiveChecks implements GoLiveChecks {

    /** 在本综合体经营的在用商户（主项目或已批准的经营项目）；两个参数都是综合体编号。 */
    static final String IN_BUSINESS = "m.status = 'active' AND m.archived_at IS NULL AND m.delete_status <> 'approved' AND (m.project_id = ?"
            + " OR EXISTS (SELECT 1 FROM merchant_projects mp WHERE mp.merchant_id = m.id AND mp.project_id = ?))";

    /** 没存档、没到停售时间的票种。 */
    private static final String LIVE = "t.archived_at IS NULL AND t.delete_status = 'none' AND (t.sale_ends_at IS NULL OR t.sale_ends_at > now())";

    /** 本综合体在售票种：已上架，含还没到开售时间和暂停售卖的；上架时票种必已记下所属综合体。 */
    static final String ON_SALE = LIVE + " AND t.status = 'published' AND t.project_id = ?";

    /** 同 TicketRewardConfigService.effectiveOptional：已批准、生效前已公告、已到生效时间。 */
    static final String IN_FORCE = "c.status = 'approved' AND c.published_at < c.effective_at AND c.effective_at <= now()";

    private static final Map<String, String> FORMATS = Map.of("bar", "酒吧", "catering", "餐饮", "retail", "零售", "amusement", "游乐", "media", "演出传媒",
            "other", "其他");

    /** 票里有酒吧提供的权益（票种别名 t）。 */
    static final String HAS_BAR_BENEFIT = "EXISTS (SELECT 1 FROM ticket_type_entitlements b JOIN entitlement_templates e ON e.id = b.entitlement_template_id"
            + " AND e.archived_at IS NULL JOIN merchants m ON m.id = e.merchant_id AND m.merchant_type = 'bar' WHERE b.ticket_type_id = t.id)";

    /** 赠送权益预估成本的出厂默认行（V322：按票计 0 元）；取到它＝没有人定过，自己填 0 的是另一行。 */
    private static final String UNSET_GIFT_COST = "pgc_default";

    private static final int MEMBER_LEVELS = 6;

    private final JdbcTemplate jdbc;
    private final SingleBarServiceFeeConfigPort serviceFees;
    private final InternalSettlementPriceResolver prices;
    private final CustomerTerms terms;
    private final JdbcSettlementBillRepository bills;
    private final RefundAuthorizationService refunds;
    private final PermissionHolders holders;
    private final AuditDisplayNames names;

    SalesGoLiveChecks(JdbcTemplate jdbc, SingleBarServiceFeeConfigPort serviceFees, InternalSettlementPriceResolver prices, CustomerTerms terms,
            JdbcSettlementBillRepository bills, RefundAuthorizationService refunds, PermissionHolders holders, AuditDisplayNames names) {
        this.jdbc = jdbc;
        this.serviceFees = serviceFees;
        this.prices = prices;
        this.terms = terms;
        this.bills = bills;
        this.refunds = refunds;
        this.holders = holders;
        this.names = names;
    }

    @Override
    public Map<String, Function<String, List<String>>> byKey() {
        return Map.ofEntries(Map.entry("ticket_sellers", onSale(this::ticketSellers)),
                Map.entry("ticket_rewards", onSale(this::ticketRewards)),
                Map.entry("national_points", this::nationalPoints),
                Map.entry("industry_rates", this::industryRates),
                Map.entry("member_levels", this::memberLevels),
                Map.entry("ticket_service_fee", this::ticketServiceFee),
                Map.entry("entitlement_prices", onSale(this::entitlementPrices)),
                Map.entry("customer_terms", this::customerTerms),
                Map.entry("route_fees", this::routeFees),
                Map.entry("refund_limits", this::refundLimits),
                Map.entry("service_pay_code", this::servicePayCode));
    }

    /** 一张票都没上架时没有东西可查，不能当成已配好；不卖票的综合体整项标不适用。 */
    private Function<String, List<String>> onSale(Function<String, List<String>> check) {
        return projectId -> jdbc.queryForObject("SELECT count(*) FROM ticket_types t WHERE " + ON_SALE, Integer.class, projectId) == 0
                ? List.of("还没有上架的票") : check.apply(projectId);
    }

    private List<String> ticketSellers(String projectId) {
        return ticketsWithout(projectId, "sales_contract", "没有已生效的合同销售主体");
    }

    private List<String> ticketsWithout(String projectId, String kind, String lacking) {
        return jdbc.query("SELECT t.ticket_name FROM ticket_types t WHERE " + ON_SALE + " AND NOT EXISTS (SELECT 1 FROM ticket_reward_config_versions c"
                + " WHERE c.kind = ? AND c.ticket_type_id = t.id AND c.project_id = t.project_id AND " + IN_FORCE + ") ORDER BY t.ticket_name",
                (rs, n) -> "「" + rs.getString("ticket_name") + "」" + lacking, projectId, kind);
    }

    private List<String> ticketRewards(String projectId) {
        List<String> missing = new ArrayList<>(ticketsWithout(projectId, "points", "没有已生效的积分数"));
        missing.addAll(ticketsWithout(projectId, "growth", "没有已生效的成长值"));
        return missing;
    }

    private List<String> nationalPoints(String projectId) {
        List<Boolean> waitingHours = jdbc.queryForList("SELECT c.payload->>'merchantWaitingHours' IS NOT NULL FROM ticket_reward_config_versions c"
                + " WHERE c.kind = 'national' AND " + IN_FORCE + " ORDER BY c.effective_at DESC LIMIT 1", Boolean.class);
        return waitingHours.isEmpty() ? List.of("还没有已生效的全国积分参数")
                : waitingHours.getFirst() ? List.of() : List.of("已生效的全国积分参数没填商户等待时长");
    }

    private List<String> industryRates(String projectId) {
        List<String> missing = new ArrayList<>(formatsWithout(projectId, "merchant_points", "没有已生效的积分获取率"));
        missing.addAll(formatsWithout(projectId, "merchant_growth", "没有已生效的成长值规则"));
        return missing;
    }

    private List<String> formatsWithout(String projectId, String kind, String lacking) {
        return jdbc.query("SELECT DISTINCT m.merchant_type FROM merchants m WHERE " + IN_BUSINESS + " AND NOT EXISTS (SELECT 1"
                + " FROM ticket_reward_config_versions c WHERE c.kind = ? AND c.business_format = m.merchant_type AND " + IN_FORCE + ") ORDER BY 1",
                (rs, n) -> "「" + FORMATS.get(rs.getString("merchant_type")) + "」业态" + lacking, projectId, projectId, kind);
    }

    private List<String> memberLevels(String projectId) {
        record Level(String name, long threshold, String unbounded) {
        }
        List<Level> levels = jdbc.query("SELECT level_name, upgrade_threshold, concat_ws('、', CASE WHEN min_upgrade_threshold IS NULL THEN '升级门槛' END,"
                + " CASE WHEN min_point_multiplier_basis_points IS NULL THEN '积分倍率' END) AS unbounded FROM customer_member_levels WHERE status = 'active' AND NOT is_draft"
                + " ORDER BY level_rank, id", (rs, n) -> new Level(rs.getString("level_name"), rs.getLong("upgrade_threshold"), rs.getString("unbounded")));
        List<String> missing = new ArrayList<>();
        if (levels.size() < MEMBER_LEVELS) {
            missing.add("会员等级要配满六个，现在在用的有 " + levels.size() + " 个");
        }
        // 倍率库里必填且大于 0；起始等级的门槛就是 0，往上各级是 0 就是没填。
        levels.stream().skip(1).filter(level -> level.threshold() == 0).forEach(level -> missing.add("「" + level.name() + "」没填升级门槛"));
        levels.stream().filter(level -> !level.unbounded().isEmpty()).forEach(level -> missing.add("「" + level.name() + "」还没定上限和下限：" + level.unbounded()));
        List<Boolean> birthdays = jdbc.queryForList("SELECT min_multiplier_basis_points IS NOT NULL FROM customer_birthday_rules WHERE status = 'active' AND NOT is_draft", Boolean.class);
        if (birthdays.isEmpty()) {
            missing.add("没有在用的生日倍率");
        } else if (birthdays.contains(false)) {
            missing.add("生日倍率还没定上限和下限");
        }
        // 签到发奖固定取全平台的档位（PointsWalletService.dailyCheckIn），只按综合体建的发不出来。
        List<Boolean> tiers = jdbc.queryForList("SELECT min_award_points IS NOT NULL FROM customer_check_in_tiers WHERE status = 'active' AND NOT is_draft AND project_id IS NULL",
                Boolean.class);
        if (tiers.isEmpty()) {
            missing.add("没有在用的连续签到奖励档位，不送就建一档填 0 分");
        } else if (tiers.contains(false)) {
            missing.add("连续签到奖励还没定上限和下限");
        }
        return missing;
    }

    /** 上架本身就卡这一项，所以没上架的单店票也查；先按酒吧查一次，酒吧没配通用的才逐票看。配了的再按结算取数看上下限，通票只看含酒吧权益的（BSM:755）。 */
    private List<String> ticketServiceFee(String projectId) {
        record SingleBarTicket(String id, String name, String bar, String barName) {
        }
        List<SingleBarTicket> tickets = jdbc.query("SELECT t.id, t.ticket_name, m.id AS bar_id, m.merchant_name FROM ticket_types t JOIN merchants m ON m.id = t.bar_id"
                + " WHERE " + LIVE + " AND (t.project_id = ? OR t.project_id IS NULL AND " + IN_BUSINESS + ") ORDER BY m.merchant_name, t.ticket_name",
                (rs, n) -> new SingleBarTicket(rs.getString("id"), rs.getString("ticket_name"), rs.getString("bar_id"), rs.getString("merchant_name")),
                projectId, projectId, projectId);
        Map<String, Boolean> wholeBar = new HashMap<>();
        List<String> missing = new ArrayList<>();
        Map<String, List<String>> usedBy = new LinkedHashMap<>();
        for (SingleBarTicket ticket : tickets) {
            String name = "「" + ticket.barName() + "」的「" + ticket.name() + "」";
            if (wholeBar.computeIfAbsent(ticket.bar(), bar -> feeConfigured(bar, null, projectId)) || feeConfigured(ticket.bar(), ticket.id(), projectId)) {
                usedBy.computeIfAbsent(bills.findComprehensiveServiceFee(projectId, ticket.bar(), ticket.id()).id(), id -> new ArrayList<>()).add(name);
            } else {
                missing.add(name + "没有已生效的综合服务费");
            }
        }
        barPasses(projectId).forEach(pass -> usedBy.computeIfAbsent(bills.findComprehensiveServiceFee(projectId, null, pass.getKey()).id(),
                id -> new ArrayList<>()).add("通票「" + pass.getValue() + "」"));
        missing.addAll(unbounded("comprehensive_service_fee_configs", usedBy, "的综合服务费"));
        return missing;
    }

    /** 在售、含酒吧权益的通票：编号、票名。 */
    private List<Map.Entry<String, String>> barPasses(String projectId) {
        return jdbc.query("SELECT t.id, t.ticket_name FROM ticket_types t WHERE " + ON_SALE + " AND t.bar_id IS NULL AND " + HAS_BAR_BENEFIT + " ORDER BY t.ticket_name",
                (rs, n) -> Map.entry(rs.getString("id"), rs.getString("ticket_name")), projectId);
    }

    /** usedBy：实际取到的配置行编号 → 用它的票或渠道；几个共用一行只列一次。 */
    private List<String> unbounded(String table, Map<String, List<String>> usedBy, String what) {
        return usedBy.entrySet().stream()
                .filter(row -> jdbc.queryForObject("SELECT min_fee_value IS NULL FROM " + table + " WHERE id = ?", Boolean.class, row.getKey()))
                .map(row -> String.join("、", row.getValue()) + what + "还没定上限和下限").toList();
    }

    private boolean feeConfigured(String bar, String ticketType, String projectId) {
        return serviceFees.unconfiguredProjects(bar, ticketType, List.of(projectId)).isEmpty();
    }

    /** 同 TicketCatalogService.requireApprovedInternalPrices：由商户兑付、又不是商户自己让利的权益，提供方要有获批生效的内部结算价；含酒吧权益的通票还要定赠送权益预估成本。 */
    private List<String> entitlementPrices(String projectId) {
        record Benefit(String ticket, String name, String barItem, String provider, String catalogItem) {
        }
        List<Benefit> benefits = jdbc.query("""
                SELECT t.ticket_name, e.name, e.entitlement_type, e.entitlement_kind, e.exclusive_merchant_id, b.cost_bearer, e.bar_item_ref,
                       COALESCE(e.merchant_id, e.exclusive_merchant_id) AS provider, e.catalog_item_code
                  FROM ticket_types t JOIN ticket_type_entitlements b ON b.ticket_type_id = t.id
                  JOIN entitlement_templates e ON e.id = b.entitlement_template_id
                 WHERE\s""" + ON_SALE + " ORDER BY t.ticket_name, e.name", rs -> {
                    List<Benefit> rows = new ArrayList<>();
                    while (rs.next()) {
                        String exclusive = rs.getString("exclusive_merchant_id");
                        if (InternalSettlementPriceResolver.providerRedeemed(rs.getString("entitlement_type"), rs.getString("entitlement_kind"), exclusive)
                                && (exclusive == null || !TicketTypeEntitlementRecord.COST_BEARER_MERCHANT_CONCESSION.equals(rs.getString("cost_bearer")))) {
                            rows.add(new Benefit(rs.getString("ticket_name"), rs.getString("name"), rs.getString("bar_item_ref"),
                                    rs.getString("provider"), rs.getString("catalog_item_code")));
                        }
                    }
                    return rows;
                }, projectId);
        Map<List<String>, Boolean> priced = new HashMap<>(); // 多张票常用同一项权益，同一价格只查一次
        Set<String> missing = new LinkedHashSet<>();
        for (Benefit one : benefits) {
            if (!priced.computeIfAbsent(Arrays.asList(one.barItem(), one.provider(), one.catalogItem()),
                    key -> prices.resolve(one.barItem(), one.provider(), one.catalogItem()).isPresent())) {
                missing.add("「" + one.ticket() + "」里的「" + one.name() + "」没有获批生效的内部结算价");
            }
        }
        barPasses(projectId).stream()
                .filter(ticket -> UNSET_GIFT_COST.equals(bills.findPassGiftCostConfig(projectId, ticket.getKey()).id()))
                .forEach(ticket -> missing.add("通票「" + ticket.getValue() + "」还没定赠送权益预估成本"));
        return List.copyOf(missing);
    }

    private List<String> customerTerms(String projectId) {
        try {
            terms.requirePublished();
            return List.of();
        } catch (ApiException unpublished) {
            return List.of("会员条款和隐私条款还是占位内容，没有换成法务定稿的正文");
        }
    }

    /**
     * 五种收款方式每个综合体都要有通路费（规矩 111、511-R9）；第三方平台只看已和本综合体票种对应上的，它的通路费和销售渠道费两样都要。
     * 通路费没有通用默认行，销售渠道费可以用通用那行；没配和填 0 都算没有，配了的还要有上下限（BSM:521）。
     */
    private List<String> routeFees(String projectId) {
        List<String> platforms = jdbc.queryForList("SELECT DISTINCT x.channel FROM integration_channel_ticket_type_map x JOIN ticket_types t ON t.id = x.ticket_type_id"
                + " WHERE x.status = 'active' AND x.channel NOT IN ('internal', 'unknown') AND t.project_id = ? ORDER BY 1", String.class, projectId);
        List<String> missing = new ArrayList<>();
        Map<String, List<String>> routes = new LinkedHashMap<>();
        Stream.concat(Stream.of("wechat", "alipay", "unionpay", "aggregate_pay", "pos"), platforms.stream()).forEach(channel -> {
            String name = "「" + PaymentConfirmationService.channelLabel(channel) + "」";
            JdbcSettlementBillRepository.RouteFee fee = bills.findRouteFee(projectId, channel);
            if (fee.feeBps() == 0) {
                missing.add(name + "没有已生效的通路费");
            } else {
                routes.put(fee.configId(), List.of(name));
            }
        });
        Map<String, List<String>> commissions = new LinkedHashMap<>();
        platforms.forEach(channel -> {
            String name = "「" + PaymentConfirmationService.channelLabel(channel) + "」";
            JdbcSettlementBillRepository.ChannelFeeConfig fee = bills.findChannelFee(projectId, channel);
            if (fee.feeBps() == 0 && (fee.fixedAmountCent() == null || fee.fixedAmountCent() == 0)) {
                missing.add(name + "没有已生效的销售渠道费");
            } else {
                commissions.computeIfAbsent(fee.id(), id -> new ArrayList<>()).add(name);
            }
        });
        missing.addAll(unbounded("channel_fee_configs", routes, "的通路费"));
        missing.addAll(unbounded("channel_fee_configs", commissions, "的销售渠道费"));
        return missing;
    }

    private List<String> refundLimits(String projectId) {
        Set<String> limited = new HashSet<>(jdbc.queryForList("SELECT DISTINCT subject_id FROM refund_authority_limits WHERE subject_type = 'staff'"
                + " AND status = 'active' AND NOT is_draft", String.class));
        List<Holding> holdings = holders.of(projectId, List.of("bar.bill.refund", "finance.refund.create")).stream()
                .filter(h -> h.reaches() && limited.contains(h.userId())).toList();
        List<String> missing = new ArrayList<>();
        if (jdbc.queryForObject("SELECT count(*) FROM merchants m WHERE m.merchant_type = 'bar' AND " + IN_BUSINESS, Integer.class, projectId, projectId) > 0
                && !mayRefund(holdings, "bar.bill.refund", "bar", projectId)) {
            missing.add("酒吧退款：本综合体还没有哪个能办酒吧退款的在用账号填了退款额度");
        }
        if (!mayRefund(holdings, "finance.refund.create", "finance", projectId)) {
            missing.add("财务退款：本综合体还没有哪个能办财务退款的在用账号填了退款额度");
        }
        // 取数同 RefundAuthorizationRepository.findActiveLimit：本综合体单独定的先于全平台的。
        List<String> unbounded = jdbc.queryForList("SELECT subject_id FROM (SELECT DISTINCT ON (subject_id, refund_domain) subject_id, min_limit_amount_cent"
                + " FROM refund_authority_limits WHERE subject_type = 'staff' AND status = 'active' AND NOT is_draft AND (project_id = ? OR project_id IS NULL)"
                + " ORDER BY subject_id, refund_domain, (project_id IS NULL)) l WHERE min_limit_amount_cent IS NULL", String.class, projectId);
        List<String> users = holdings.stream().map(Holding::userId).distinct().filter(unbounded::contains).toList();
        if (!users.isEmpty()) {
            missing.add("退款额度还没定上限和下限：" + GoLiveChecks.people(names, users));
        }
        return missing;
    }

    private boolean mayRefund(List<Holding> holdings, String permission, String domain, String projectId) {
        return holdings.stream().filter(h -> permission.equals(h.permissionCode()))
                .anyMatch(h -> refunds.classify(domain, 1, h.userId(), null, projectId) == RefundTier.WITHIN_LIMIT);
    }

    private List<String> servicePayCode(String projectId) {
        return jdbc.query("SELECT m.merchant_name FROM merchants m LEFT JOIN service_pay_config c ON c.bar_id = m.id WHERE m.merchant_type = 'bar' AND "
                + IN_BUSINESS + " AND btrim(coalesce(c.qr_content, '')) = '' ORDER BY m.merchant_name, m.id",
                (rs, n) -> "「" + rs.getString(1) + "」还没有填公司收款码", projectId, projectId);
    }
}
