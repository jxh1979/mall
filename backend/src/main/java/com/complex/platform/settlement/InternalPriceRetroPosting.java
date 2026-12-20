package com.complex.platform.settlement;

// 文件版本：V0.03

import static com.complex.platform.settlement.InternalPriceRetroRecalculator.AMUSEMENT;
import static com.complex.platform.settlement.InternalPriceRetroRecalculator.COMPENSATION;
import static com.complex.platform.settlement.InternalPriceRetroRecalculator.DRINK;
import static com.complex.platform.settlement.InternalPriceRetroRecalculator.EXCLUSIVE;
import static com.complex.platform.settlement.InternalPriceRetroRecalculator.GIFT_VOUCHER;
import static com.complex.platform.settlement.InternalPriceRetroRecalculator.POINTS_VOUCHER;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.TerminationSettlementProgressPort;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroReversed;
import com.complex.platform.ticketing.TicketRewardFacts;
import com.complex.platform.ticketing.VerificationReversedEvent;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1P-R5、E1P-R6：内部结算价追溯的挂账、成本归属与自动冲回。
 *
 * <p>每份申请每店每种单、每家出钱公司，补一条、退一条，绝不相抵（追-52、追-176）；钱由原来谁出就谁出（追-157、追-175、追-144）；
 * 送酒与券的到期日照原单写死（★追-161），指定店套餐、游乐、补偿走「追溯补退」规则并写付账日固化行（追-54、追-181）。
 * 原单冲正、退票打款成功时同一事务里逐笔从合并行冲回（追-55、追-166、追-167、追-177）；补偿没付的取消、已付的另挂（2026-10-19 第 5 条原做法）。
 */
@Component
public class InternalPriceRetroPosting {

    static final String DOMAIN_SOURCE = "pass_domain_direct_settlement";
    private static final String PLATFORM_STREAM = "all_pass_ticket";

    private record Kind(String moneyKind, String lineLabel, String paySource, String collectSource) {
    }

    private static final Map<String, Kind> KINDS = Map.of(
            DRINK, new Kind("gift_drink", "通票送酒", "pass_drink_settlement", "pass_drink_settlement"),
            EXCLUSIVE, new Kind("exclusive_item", "通票指定本店的套餐", "ticket_distribution", "ticket_distribution_recovery"),
            AMUSEMENT, new Kind("amusement_entry", "游乐入场", "amusement_domain_settlement", "amusement_domain_settlement"),
            COMPENSATION, new Kind("compensation", "补偿给客人的", "compensation_fulfillment", "compensation_fulfillment_recovery"),
            POINTS_VOUCHER, new Kind("voucher", "客人拿券领的", "partner_voucher", "partner_voucher"),
            GIFT_VOUCHER, new Kind("voucher", "客人拿券领的", "partner_voucher", "partner_voucher"));

    /** 一笔单据的出钱公司：payer 出钱，bearer 承担成本，company＝替店家垫付的城市项目公司（只有餐饮零售有价指定店套餐有）。 */
    record Fact(String merchantId, String projectId, String payerEntityId, String bearerEntityId, String companyEntityId, boolean redeemed,
                LocalDate paidDay) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final RetroLedger ledger;
    private final FinanceRepository finance;
    private final TerminationSettlementProgressPort settlementProgress;
    private final BusinessDayResolver businessDays;
    private final RevenueStreamAttributionRepository attribution;
    private final JdbcSettlementTransactionRepository transactions;
    private final JdbcSettlementConfigRetroRepository repository;

    public InternalPriceRetroPosting(NamedParameterJdbcTemplate jdbc, RetroLedger ledger, FinanceRepository finance,
                                     BusinessDayResolver businessDays, RevenueStreamAttributionRepository attribution,
                                     JdbcSettlementTransactionRepository transactions, JdbcSettlementConfigRetroRepository repository,
                                     @Lazy TerminationSettlementProgressPort settlementProgress) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.finance = finance;
        this.settlementProgress = settlementProgress;
        this.businessDays = businessDays;
        this.attribution = attribution;
        this.transactions = transactions;
        this.repository = repository;
    }

    // ================= 挂账（E1P-R5） =================

    /** 这一笔归哪条台账（挂账前按键就知道）；还没核销的积分券不挂账，返回空。城市项目公司定不了 409，整份不办（追-158）。 */
    // ponytail: 逐笔一次取数，单据上千时慢；量大了改成 apply 前按类型批量取一次。
    String ref(RetroExecution exec, RetroDocument doc) {
        Fact fact = facts(doc.documentType(), List.of(doc.documentId()), true).get(doc.documentId());
        if (fact == null || !fact.redeemed()) {
            return null;
        }
        boolean pay = doc.impactCent() > 0;
        Kind kind = KINDS.get(doc.documentType());
        return RetroLedger.adjustId(exec.applicationId(), pay ? kind.paySource() : kind.collectSource(),
                sourceId(exec.applicationId(), doc.documentType(), fact.merchantId(), fact.payerEntityId(), pay, ""));
    }

    /** 按（单种, 店家, 出钱公司, 正负）合一条挂账，按 bearer 记成本，指定店套餐另挂城市项目公司那一层；各家汇总进 exec.parties（追-45）。 */
    void post(RetroExecution exec, List<RetroDocument> docs) {
        Map<String, List<RetroDocument>> byType = new LinkedHashMap<>();
        docs.stream().filter(d -> d.impactCent() != 0L).forEach(d -> byType.computeIfAbsent(d.documentType(), k -> new ArrayList<>()).add(d));
        byType.forEach((type, list) -> {
            Kind kind = KINDS.get(type);
            Map<String, Fact> facts = facts(type, list.stream().map(RetroDocument::documentId).toList(), true);
            Map<List<String>, List<RetroDocument>> groups = new LinkedHashMap<>();
            Map<List<String>, List<RetroDocument>> cityGroups = new LinkedHashMap<>();
            for (RetroDocument d : list) {
                Fact f = facts.get(d.documentId());
                if (!f.redeemed()) {
                    exec.parties().add("pending", "merchant", f.merchantId(), kind.moneyKind(), d.impactCent());
                    continue;
                }
                String sign = d.impactCent() > 0 ? "pay" : "collect";
                groups.computeIfAbsent(List.of(f.merchantId(), f.payerEntityId() == null ? "" : f.payerEntityId(), sign),
                        k -> new ArrayList<>()).add(d);
                exec.parties().add("paid", "merchant", f.merchantId(), kind.moneyKind(), d.impactCent());
                if (f.companyEntityId() != null) {
                    cityGroups.computeIfAbsent(List.of(f.companyEntityId(), sign), k -> new ArrayList<>()).add(d);
                    exec.parties().add("paid", "entity", f.companyEntityId(), kind.moneyKind(), -d.impactCent());
                }
            }
            groups.forEach((key, group) -> {
                Fact first = facts.get(group.getFirst().documentId());
                boolean pay = "pay".equals(key.get(2));
                long sum = group.stream().mapToLong(RetroDocument::impactCent).sum();
                LocalDate execDay = businessDays.merchantBusinessDate(first.projectId(), first.merchantId(), exec.executedAt());
                LocalDate due = switch (type) {
                    case DRINK -> execDay.plusDays(30);
                    case POINTS_VOUCHER, GIFT_VOUCHER -> execDay;
                    default -> null;
                };
                String id = ledger.post(exec, new RetroLedger.Entry(exec.applicationId(), kind.moneyKind(), sum, "merchant", first.merchantId(),
                        DRINK.equals(type) ? first.merchantId() : null, first.projectId(), first.projectId(),
                        pay ? kind.paySource() : kind.collectSource(),
                        sourceId(exec.applicationId(), type, first.merchantId(), first.payerEntityId(), pay, ""),
                        months(group, facts), YearMonth.from(execDay).toString(), due, kind.lineLabel(), null,
                        group.stream().mapToLong(RetroDocument::retroAmountCent).sum(), first.payerEntityId()));
                Map<String, Long> costs = new LinkedHashMap<>();
                group.forEach(d -> {
                    String bearer = facts.get(d.documentId()).bearerEntityId();
                    if (bearer != null) {
                        costs.merge(bearer, d.impactCent(), Long::sum);
                    }
                });
                costs.forEach((bearer, cent) -> cost(id, bearer, cent));
            });
            cityGroups.forEach((key, group) -> {
                Fact first = facts.get(group.getFirst().documentId());
                boolean pay = "pay".equals(key.get(1));
                long sum = group.stream().mapToLong(RetroDocument::impactCent).sum();
                LocalDate execDay = businessDays.merchantBusinessDate(first.projectId(), first.merchantId(), exec.executedAt());
                ledger.post(exec, new RetroLedger.Entry(exec.applicationId(), kind.moneyKind(), -sum, "entity", key.get(0), null,
                        first.projectId(), first.projectId(), DOMAIN_SOURCE, citySourceId(exec.applicationId(), key.get(0), pay),
                        months(group, facts), YearMonth.from(execDay).toString(), null, "通票指定店代付", null, null,
                        first.payerEntityId()));
            });
        });
    }

    private static String sourceId(String applicationId, String type, String merchant, String payer, boolean pay, String layer) {
        return applicationId + "|" + Hashing.idempotencyCode(type + "|" + merchant + "|" + payer + "|" + (pay ? "pay" : "collect") + layer);
    }

    private static String citySourceId(String applicationId, String company, boolean pay) {
        return sourceId(applicationId, EXCLUSIVE, company, null, pay, "|pdd");
    }

    /** 原单所在月：积分券取核销营业日的月（原应付所在月），其余取单据营业日的月。 */
    private static List<String> months(List<RetroDocument> group, Map<String, Fact> facts) {
        TreeSet<String> out = new TreeSet<>();
        group.forEach(d -> {
            LocalDate paid = facts.get(d.documentId()).paidDay();
            out.add(YearMonth.from(paid != null ? paid : d.businessDate()).toString());
        });
        return new ArrayList<>(out);
    }

    private void cost(String itemId, String bearer, long cent) {
        if (itemId == null || bearer == null || cent == 0L) {
            return;
        }
        jdbc.update("""
                INSERT INTO internal_price_retro_costs (ar_ap_item_id, bearer_entity_id, cost_cent) VALUES (:item, :bearer, :cent)
                ON CONFLICT (ar_ap_item_id, bearer_entity_id) DO NOTHING
                """, new MapSqlParameterSource().addValue("item", itemId).addValue("bearer", bearer).addValue("cent", cent));
    }

    // ================= 出钱公司 =================

    /** 送酒、指定店套餐由该综合体通票收入归属公司出；游乐由游乐公司、补偿由当初决定补偿的公司、积分券由全国积分结算中心出；营销赠券都空。 */
    Map<String, Fact> facts(String type, Collection<String> ids, boolean strict) {
        Map<String, Fact> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        Map<String, String> platforms = new HashMap<>();
        jdbc.query(FACT_SQL.get(type), new MapSqlParameterSource("ids", ids), rs -> {
            String merchant = rs.getString("merchant");
            String project = rs.getString("project_id");
            String payer = rs.getString("payer");
            String bearer = payer;
            String company = null;
            if (DRINK.equals(type) || EXCLUSIVE.equals(type)) {
                payer = platforms.computeIfAbsent(project, p -> attribution.resolveManagementEntity(p, PLATFORM_STREAM));
                bearer = payer;
                String format = rs.getString("merchant_type");
                if (EXCLUSIVE.equals(type) && rs.getObject("share") != null && TicketDistributionSettlementService.CITY_COMPANY_FORMATS.contains(format)) {
                    LocalDate day = businessDays.merchantBusinessDate(project, merchant, rs.getTimestamp("at").toInstant());
                    company = cityCompany(project, format, day, strict);
                    bearer = company;
                }
                // 第十八批 DT 段第 525 条 525-R1（追-157「照原单」；规矩 18；ENUM:32；BSM:751；18DT 控制席判定 JDT-08）：「其他」有价指定店套餐的差额由原单那家
                //   主管公司（核销那一刻记在事实上，与原月份额行受益主体同源）承担、还娱乐平台公司的垫付；主管公司就是娱乐平台公司的照旧它自己出、不挂代付层；
                //   没有主管公司的照旧娱乐平台公司出（月结过账已由归属主体未定 409 拦下）。
                String supervising = EXCLUSIVE.equals(type) ? rs.getString("supervising") : null;
                if (EXCLUSIVE.equals(type) && rs.getObject("share") != null && TicketDistributionSettlementService.FORMAT_OTHER.equals(format)
                        && supervising != null && !supervising.equals(payer)) {
                    company = supervising;
                    bearer = company;
                }
            }
            out.put(rs.getString("id"), new Fact(merchant, project, payer, bearer, company, rs.getBoolean("redeemed"),
                    rs.getObject("paid_day", LocalDate.class)));
        });
        return out;
    }

    /** 原核销所在月结算单该业态份额行的受益公司；还没出单的取该综合体唯一一家城市项目公司（追-58 极端）；没有或两家 409（追-158）。 */
    private String cityCompany(String project, String format, LocalDate day, boolean strict) {
        List<String> billed = jdbc.queryForList("""
                SELECT DISTINCT s.beneficiary_entity_id FROM settlement_bill_format_shares s JOIN settlement_bills b ON b.id = s.bill_id
                 WHERE b.project_id = :project AND :day BETWEEN b.period_start AND b.period_end AND s.business_format = :format
                   AND s.beneficiary_entity_id IS NOT NULL
                """, new MapSqlParameterSource().addValue("project", project).addValue("day", day).addValue("format", format), String.class);
        List<String> companies = billed.size() == 1 ? billed : transactions.findProjectCompanies(project);
        if (companies.size() == 1) {
            return companies.getFirst();
        }
        if (strict) {
            throw ApiException.conflict("SETTLEMENT_DOMAIN_ENTITY_MISSING",
                    "该综合体的城市项目公司没有或不止一家，定不了指定店套餐差额由谁垫付；请先理清综合体所属公司再办");
        }
        return null;
    }

    // ================= 自动冲回（E1P-R6） =================

    /** 核销冲正、「作废并冲正」：送酒、指定店套餐、游乐入场、补偿各按原核销找已执行的差额逐笔冲回。 */
    @EventListener
    public void onReversed(VerificationReversedEvent event) {
        String verification = event.verificationId();
        reverseAll(DRINK, verification, "verification_reversed");
        reverseAll(EXCLUSIVE, verification, "verification_reversed");
        MapSqlParameterSource p = new MapSqlParameterSource("v", verification);
        jdbc.queryForList("SELECT id FROM amusement_domain_settlement_lines WHERE verification_id = :v AND kind = 'settled'", p, String.class)
                .forEach(id -> reverseAll(AMUSEMENT, id, "verification_reversed"));
        jdbc.queryForList("SELECT id FROM amusement_compensation_fulfillments WHERE verification_id = :v", p, String.class)
                .forEach(id -> reverseAll(COMPENSATION, id, "verification_reversed"));
    }

    /** 退票打款成功：原单只有指定店套餐被冲，差额跟原单；送酒、游乐、补偿不动（追-166、追-167）。 */
    @EventListener
    public void onRefunded(TicketRewardFacts.Refunded event) {
        List<String> ids = transactions.findSettledVerificationsOfSucceededRefund(event.refundId());
        if (ids.isEmpty()) {
            return;
        }
        jdbc.queryForList("SELECT id FROM ticket_verifications WHERE id IN (:ids) ORDER BY id FOR UPDATE", new MapSqlParameterSource("ids", ids),
                String.class);
        ids.forEach(id -> reverseAll(EXCLUSIVE, id, "ticket_refunded"));
    }

    private void reverseAll(String type, String documentId, String reason) {
        for (JdbcSettlementConfigRetroRepository.ExecutedDocument x : repository.executedDocuments(type, documentId)) {
            if (x.impactCent() == 0L || x.adjustmentRef() == null || reversedAlready(x.applicationId(), type, documentId)) {
                continue;
            }
            Fact f = facts(type, List.of(documentId), false).get(documentId);
            Instant now = Instant.now();
            LocalDate today = businessDays.merchantBusinessDate(f.projectId(), f.merchantId(), now);
            String month = YearMonth.from(today).toString();
            String key = type + "|" + documentId;
            long amount = Math.abs(x.impactCent());
            String item;
            if (COMPENSATION.equals(type)) {
                item = cancelCompensation(x, key, amount, reason, month, f.bearerEntityId());
            } else {
                item = ledger.reverse(new RetroLedger.ReverseEntry(x.adjustmentRef(), amount, reason, key, null, month,
                        DRINK.equals(type) ? today.plusDays(30) : null));
                cost(item, f.bearerEntityId(), -x.impactCent());
            }
            if (f.companyEntityId() != null) {
                String city = RetroLedger.adjustId(x.applicationId(), DOMAIN_SOURCE, citySourceId(x.applicationId(), f.companyEntityId(),
                        x.impactCent() > 0));
                if (finance.findArApItemById(city).isPresent()) {
                    ledger.reverse(new RetroLedger.ReverseEntry(city, amount, reason, key, null, month, null));
                }
            }
            jdbc.update("""
                    INSERT INTO internal_price_retro_reversals (application_id, document_type, document_id, impact_cent, ar_ap_item_id, reason)
                    VALUES (:app, :type, :doc, :impact, :item, :reason) ON CONFLICT DO NOTHING
                    """, new MapSqlParameterSource().addValue("app", x.applicationId()).addValue("type", type).addValue("doc", documentId)
                    .addValue("impact", x.impactCent()).addValue("item", item).addValue("reason", reason));
        }
    }

    private boolean reversedAlready(String applicationId, String type, String documentId) {
        return !jdbc.queryForList("""
                SELECT 1 FROM internal_price_retro_reversals WHERE application_id = :app AND document_type = :type AND document_id = :doc
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("type", type).addValue("doc", documentId),
                Integer.class).isEmpty();
    }

    /**
     * 补偿：没付（没收）的取消——追加冲正行（三个金额列取反、回指当前有效行）与重述行（金额减去取消额，抄付账日固化行与追溯台账行）；
     * 已付（已收）的另挂一笔反向（追-177）。成本：冲正行记取消额取反，另挂行记剩下的取反，重述行不记。
     */
    private String cancelCompensation(JdbcSettlementConfigRetroRepository.ExecutedDocument x, String key, long amount, String reason,
                                      String month, String bearer) {
        ArApItemRecord current = finance.findArApItemByIdForUpdate(x.adjustmentRef()).orElseThrow();
        while (true) {
            List<String> next = jdbc.queryForList("""
                    SELECT id FROM ar_ap_items WHERE origin_item_id = :id AND left(id, 9) IN ('arap_rtc_', 'arap_rtx_')
                     ORDER BY left(id, 9) = 'arap_rtc_' DESC
                    """, new MapSqlParameterSource("id", current.id()), String.class);
            if (next.isEmpty() || !next.getFirst().startsWith("arap_rtc_")) {
                break;
            }
            current = finance.findArApItemByIdForUpdate(next.getFirst()).orElseThrow();
        }
        boolean cancelled = !jdbc.queryForList("SELECT 1 FROM ar_ap_items WHERE origin_item_id = :id AND left(id, 9) = 'arap_rtx_'",
                new MapSqlParameterSource("id", current.id()), Integer.class).isEmpty();
        long sign = x.impactCent() > 0 ? 1L : -1L;
        long cancel = cancelled ? 0L : Math.min(amount, current.unpaidAmountCent());
        String item = null;
        if (cancel > 0L) {
            Instant now = Instant.now();
            String code = Hashing.idempotencyCode(current.id() + "|" + key);
            item = "arap_rtx_" + code;
            finance.appendArApItem(new ArApItemRecord(item, "追溯冲回-" + code, current.direction(), current.counterpartyId(),
                    current.sourceType(), current.sourceId(), -current.amountCent(), -current.paidAmountCent(), -current.unpaidAmountCent(),
                    current.currency(), current.dueDate(), current.accountingPeriod(), "reversed", now, now, current.merchantId(),
                    current.projectId(), current.id(), null, current.displayLabel()));
            copyLedger(current.id(), item);
            cost(item, bearer, -sign * cancel);
            long rest = current.amountCent() - cancel;
            if (rest > 0L) {
                String restated = "arap_rtc_" + code;
                long unpaid = current.unpaidAmountCent() - cancel;
                String status = unpaid == 0L ? "settled" : "payable".equals(current.direction()) ? "pending_payment" : "pending_collection";
                finance.appendArApItem(new ArApItemRecord(restated, "追溯调整-" + code, current.direction(), current.counterpartyId(),
                        current.sourceType(), current.sourceId(), rest, current.paidAmountCent(), unpaid, current.currency(), current.dueDate(),
                        current.accountingPeriod(), status, now, now, current.merchantId(), current.projectId(), current.id(), null,
                        current.displayLabel()));
                copyLedger(current.id(), restated);
                jdbc.update("""
                        INSERT INTO internal_payable_schedules (ar_ap_item_id, route, project_id, counterparty_id, billing_period_start, visible_at,
                            objection_deadline, designated_pay_day, scheduled_due_date, pay_days_rule_id, route_rule_id, objection_working_days,
                            created_at)
                        SELECT :new, route, project_id, counterparty_id, billing_period_start, visible_at, objection_deadline, designated_pay_day,
                               scheduled_due_date, pay_days_rule_id, route_rule_id, objection_working_days, now()
                          FROM internal_payable_schedules WHERE ar_ap_item_id = :old
                        """, new MapSqlParameterSource().addValue("new", restated).addValue("old", current.id()));
            }
        }
        long remainder = amount - cancel;
        if (remainder > 0L) {
            String reversed = ledger.reverse(new RetroLedger.ReverseEntry(x.adjustmentRef(), remainder, reason, key, null, month, null));
            cost(reversed, bearer, -sign * remainder);
            item = item == null ? reversed : item;
        }
        // 补偿追收全额冲回后没有下一笔实收，须在这里复核退租欠费。
        if (cancel > 0L && cancel == current.unpaidAmountCent() && "receivable".equals(current.direction())) {
            settlementProgress.onArApItemPaid(finance.findArApItemById(item).orElseThrow());
        }
        return item;
    }

    private void copyLedger(String from, String to) {
        jdbc.update("""
                INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, reverses_item_id, money_kind,
                    original_months, retro_cent, our_entity_id, created_at)
                SELECT :to, application_id, entry, base_side, reverses_item_id, money_kind, original_months, retro_cent, our_entity_id, now()
                  FROM settlement_config_retro_ledger WHERE ar_ap_item_id = :from
                ON CONFLICT (ar_ap_item_id) DO NOTHING
                """, new MapSqlParameterSource().addValue("from", from).addValue("to", to));
    }

    /** 详情逐笔：冲回过的「已冲回」；积分券没核销就过期、作废的「券没核销就失效，没有发生补退」（追-17）。执行时的数不动。 */
    Map<String, RetroReversed> reversed(String applicationId) {
        Map<String, RetroReversed> out = new HashMap<>();
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("app", applicationId).addValue("type", POINTS_VOUCHER);
        jdbc.query("SELECT document_id, impact_cent FROM internal_price_retro_reversals WHERE application_id = :app", p,
                rs -> {
                    out.put(rs.getString(1), new RetroReversed(Math.abs(rs.getLong(2)), 0L, null));
                });
        jdbc.query("""
                SELECT t.document_id, t.impact_cent FROM settlement_config_retro_items t
                  JOIN voucher_instances i ON i.id = t.document_id
                 WHERE t.application_id = :app AND t.phase = 'executed' AND t.document_type = :type AND t.impact_cent <> 0
                   AND NOT EXISTS (SELECT 1 FROM voucher_redemption_records r WHERE r.voucher_instance_id = i.id)
                   AND (i.status IN ('expired', 'revoked') OR i.expires_at <= now())
                """, p, rs -> {
            out.put(rs.getString(1), new RetroReversed(0L, rs.getLong(2), "券没核销就失效，没有发生补退"));
        });
        return out;
    }

    /** 列名统一：id、merchant、project_id、payer、merchant_type、share、at、redeemed、paid_day（指定店套餐另有 supervising：「其他」的主管公司，525-R1）。 */
    private static final Map<String, String> FACT_SQL = Map.of(
            DRINK, """
                    SELECT v.id, a.counterparty_id AS merchant, m.project_id, NULL AS payer, m.merchant_type, NULL::bigint AS share,
                           v.created_at AS at, TRUE AS redeemed, NULL::date AS paid_day
                      FROM ticket_verifications v
                      JOIN ar_ap_items a ON a.direction = 'payable' AND a.source_type = 'pass_drink_settlement' AND a.source_id = v.id
                                        AND a.origin_item_id IS NULL
                      JOIN merchants m ON m.id = a.counterparty_id
                     WHERE v.id IN (:ids)
                    """,
            EXCLUSIVE, """
                    SELECT v.id, st.exclusive_merchant_id AS merchant, m.project_id, NULL AS payer, m.merchant_type, st.domain_share_cent AS share,
                           COALESCE(st.beneficiary_entity_id, m.supervising_company_id) AS supervising,
                           COALESCE(st.business_at, st.created_at) AS at, TRUE AS redeemed, NULL::date AS paid_day
                      FROM ticket_verifications v
                      JOIN settlement_transactions st ON st.transaction_no = 'ST-VS-' || v.id
                      JOIN merchants m ON m.id = st.exclusive_merchant_id
                     WHERE v.id IN (:ids)
                    """,
            AMUSEMENT, """
                    SELECT s.id, s.provider_merchant_id AS merchant, s.project_id, s.payer_entity_id AS payer, NULL AS merchant_type,
                           NULL::bigint AS share, s.business_at AS at, TRUE AS redeemed, NULL::date AS paid_day
                      FROM amusement_domain_settlement_lines s WHERE s.id IN (:ids)
                    """,
            COMPENSATION, """
                    SELECT f.id, f.provider_merchant_id AS merchant, m.project_id, f.bearer_company_id AS payer, m.merchant_type,
                           NULL::bigint AS share, f.fulfilled_at AS at, TRUE AS redeemed, NULL::date AS paid_day
                      FROM amusement_compensation_fulfillments f JOIN merchants m ON m.id = f.provider_merchant_id WHERE f.id IN (:ids)
                    """,
            POINTS_VOUCHER, """
                    SELECT i.id, d.merchant_id AS merchant, m.project_id, r.payer_entity_id AS payer, m.merchant_type, NULL::bigint AS share,
                           i.issued_at AS at, (r.ar_ap_item_id IS NOT NULL) AS redeemed, r.business_date AS paid_day
                      FROM voucher_instances i
                      JOIN voucher_definitions d ON d.id = i.definition_id
                      JOIN merchants m ON m.id = d.merchant_id
                      LEFT JOIN voucher_redemption_records r ON r.voucher_instance_id = i.id
                     WHERE i.id IN (:ids)
                    """,
            GIFT_VOUCHER, """
                    SELECT r.id, d.merchant_id AS merchant, m.project_id, NULL AS payer, m.merchant_type, NULL::bigint AS share,
                           r.redeemed_at AS at, TRUE AS redeemed, r.business_date AS paid_day
                      FROM voucher_redemption_records r
                      JOIN voucher_definitions d ON d.id = r.definition_id
                      JOIN merchants m ON m.id = d.merchant_id
                     WHERE r.id IN (:ids)
                    """);
}
