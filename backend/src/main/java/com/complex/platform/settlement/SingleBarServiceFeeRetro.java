package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDay;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import com.complex.platform.ticketing.TicketCustomerPaidAt;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 DH 段第 395 条 SVC-R2～SVC-R4、SVC-R6、SVC-R9：单店票门票综合服务费追溯的那一半（按计费月一笔）。
 *
 * <p>逐票另记追溯记录、原票行一个字不改（裁决 82、追-125）；一个月的总额按追溯后算（{@link SingleBarServiceFeeService#MONTH_TOTAL}）。差额入账：没付的原账单整张
 * 作废重开（追-119 所选 C），付清的另挂补收，要退的先冲小没付的、冲不完的列应退（追-120、追-122），没出账的并进当月账单（追-111）；0 元没挂过账单而
 * 结算单已结清的补开一张（追-110）。追溯台账一律经 {@link RetroLedger}（追-52、追-54、追-56）。
 */
@Service
public class SingleBarServiceFeeRetro {

    static final String DOCUMENT_TYPE = "single_bar_service_fee_month";

    private final NamedParameterJdbcTemplate jdbc;
    private final SingleBarServiceFeeService fees;
    private final RetroLedger retroLedger;
    private final BusinessDayResolver businessDays;

    public SingleBarServiceFeeRetro(NamedParameterJdbcTemplate jdbc, SingleBarServiceFeeService fees, RetroLedger retroLedger,
                                    BusinessDayResolver businessDays) {
        this.jdbc = jdbc;
        this.fees = fees;
        this.retroLedger = retroLedger;
        this.businessDays = businessDays;
    }

    /** 一个服务费版本（comprehensive_service_fee_configs 一行）。 */
    record FeeVersion(String id, String projectId, String merchantId, String ticketTypeId, int feeBps, Long fixedAmountCent, Long capCent) {
        JdbcSettlementBillRepository.ServiceFeeConfig config() {
            return new JdbcSettlementBillRepository.ServiceFeeConfig(id, feeBps, fixedAmountCent, capCent);
        }

        /** 具体度：项目 4、商户 2、票种 1（与 findComprehensiveServiceFee 的排序同义，追-37、追-38）。 */
        int rank() {
            return (projectId != null ? 4 : 0) + (merchantId != null ? 2 : 0) + (ticketTypeId != null ? 1 : 0);
        }

        /** 「8%」「8%，月封顶 30,000.00 元」「每张 10.00 元」（追-66）。 */
        String valueLabel() {
            return fixedAmountCent != null ? "每张 " + RetroText.money(fixedAmountCent)
                    : RetroText.bps(feeBps) + (capCent != null ? "，月封顶 " + RetroText.money(capCent) : "");
        }
    }

    /** 一张单店票：现归版本（最新逐票追溯记录，没有取售出时锁定的）与现行费、付款营业日、是否已整张退款、是否该月第一张。 */
    record Ticket(String ticketId, String ticketNo, String monthId, String typeId, long baseCent, Instant paidAt, LocalDate day, String configId,
                  int rank, String label, long feeCent, boolean refunded, boolean first) {
    }

    private static final String PAID_AT = TicketCustomerPaidAt.SQL.formatted("o", "COALESCE(o.paid_at, t.created_at)");

    private static final String TICKETS_SQL = """
            SELECT t.parent_ticket_id, COALESCE(ti.ticket_no, t.parent_ticket_id) AS ticket_no, t.month_id, o.ticket_type_id, t.base_cent,
                   %1$s AS paid_at, m.project_id, m.bar_merchant_id, COALESCE(r.config_id, t.config_id) AS config_id,
                   COALESCE(r.fee_cent, t.fee_cent) AS fee_cent, (t.refund_id IS NOT NULL) AS refunded,
                   c.project_id AS c_project, c.merchant_id AS c_merchant, c.ticket_type_id AS c_type, c.fee_bps, c.fixed_amount_cent,
                   c.monthly_cap_amount_cent,
                   t.parent_ticket_id = (SELECT f.parent_ticket_id FROM single_bar_service_fee_tickets f WHERE f.month_id = t.month_id
                                          ORDER BY f.created_at, f.parent_ticket_id LIMIT 1) AS first
              FROM single_bar_service_fee_tickets t
              JOIN single_bar_service_fee_months m ON m.id = t.month_id
              JOIN ticket_orders o ON o.id = t.order_id
              LEFT JOIN ticket_instances ti ON ti.id = t.parent_ticket_id
              LEFT JOIN LATERAL (SELECT x.config_id, x.fee_cent FROM single_bar_service_fee_ticket_retros x
                                  WHERE x.parent_ticket_id = t.parent_ticket_id ORDER BY x.executed_at DESC LIMIT 1) r ON TRUE
              LEFT JOIN comprehensive_service_fee_configs c ON c.id = COALESCE(r.config_id, t.config_id)
             WHERE t.month_id IN (:months)
             ORDER BY t.month_id, paid_at, t.parent_ticket_id
            """.formatted(PAID_AT);

    /** 这几个计费月的全部票（含已退的），按月、付款时刻排。 */
    List<Ticket> tickets(Collection<String> monthIds) {
        if (monthIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(TICKETS_SQL, new MapSqlParameterSource("months", monthIds), (rs, i) -> {
            Instant paidAt = rs.getTimestamp("paid_at").toInstant();
            String cProject = rs.getString("c_project");
            String cMerchant = rs.getString("c_merchant");
            String cType = rs.getString("c_type");
            boolean known = rs.getObject("fee_bps") != null || rs.getObject("fixed_amount_cent") != null;
            FeeVersion cur = known ? new FeeVersion(rs.getString("config_id"), cProject, cMerchant, cType, rs.getInt("fee_bps"),
                    (Long) rs.getObject("fixed_amount_cent", Long.class), (Long) rs.getObject("monthly_cap_amount_cent", Long.class)) : null;
            return new Ticket(rs.getString("parent_ticket_id"), rs.getString("ticket_no"), rs.getString("month_id"), rs.getString("ticket_type_id"),
                    rs.getLong("base_cent"), paidAt, businessDays.merchantBusinessDate(rs.getString("project_id"), rs.getString("bar_merchant_id"), paidAt),
                    rs.getString("config_id"), cur == null ? 0 : cur.rank(), cur == null ? "原来没配" : cur.valueLabel(), rs.getLong("fee_cent"),
                    rs.getBoolean("refunded"), rs.getBoolean("first"));
        });
    }

    /**
     * 一张票被本版本覆盖＝范围按酒吧营业日与启用时刻判（追-34、追-72）、票种对得上、现归版本的具体度不高于本版本（追-37、追-38）；不看票状态（追-104、追-105）。
     */
    static boolean covers(RetroScope scope, FeeVersion v, Ticket t) {
        return scope.covers(t.day(), t.paidAt()) && (v.ticketTypeId() == null || v.ticketTypeId().equals(t.typeId())) && t.rank() <= v.rank();
    }

    static long newFee(FeeVersion v, Ticket t) {
        return ComprehensiveServiceFee.perTicketCent(v.config(), t.baseCent(), 1);
    }

    // ================= 列单（SVC-R3） =================

    /**
     * 先粗筛范围前后各放一天付款的票反查计费月（月底晚到回流的票不漏），按编号序锁这些计费月（与过账、退票、另一份追溯串行），再取这些月的全部票；
     * 有被覆盖的未退票或第一张票被覆盖的月出一笔（含影响为 0 的，追-109）。
     */
    List<RetroDocument> documents(RetroScope scope, FeeVersion v) {
        List<String> months = jdbc.queryForList("""
                SELECT DISTINCT t.month_id FROM single_bar_service_fee_tickets t
                  JOIN single_bar_service_fee_months m ON m.id = t.month_id
                  JOIN ticket_orders o ON o.id = t.order_id
                 WHERE m.project_id = :project AND m.bar_merchant_id = :bar AND %1$s >= :lo AND %1$s < :hi
                """.formatted(PAID_AT), new MapSqlParameterSource().addValue("project", v.projectId()).addValue("bar", v.merchantId())
                .addValue("lo", Timestamp.from(scope.from().minusDays(1).atStartOfDay(LocalZone.ID).toInstant()))
                .addValue("hi", Timestamp.from(scope.to().plusDays(2).atStartOfDay(LocalZone.ID).toInstant())), String.class);
        if (months.isEmpty()) {
            return List.of();
        }
        months = jdbc.queryForList("SELECT id FROM single_bar_service_fee_months WHERE id IN (:ids) ORDER BY id FOR UPDATE",
                new MapSqlParameterSource("ids", months), String.class);
        Map<String, List<Ticket>> byMonth = new LinkedHashMap<>();
        months.forEach(m -> byMonth.put(m, new ArrayList<>()));
        tickets(months).forEach(t -> byMonth.get(t.monthId()).add(t));
        RetroText text = new RetroText(jdbc.getJdbcTemplate());
        List<RetroDocument> out = new ArrayList<>();
        for (Map.Entry<String, List<Ticket>> e : byMonth.entrySet()) {
            RetroDocument doc = document(scope, v, e.getKey(), e.getValue(), text);
            if (doc != null) {
                out.add(doc);
            }
        }
        return out;
    }

    private RetroDocument document(RetroScope scope, FeeVersion v, String monthId, List<Ticket> tickets, RetroText text) {
        boolean firstCovered = false;
        long sum = 0L;
        Set<String> labels = new LinkedHashSet<>();
        String originalConfig = null;
        List<RetroDay> days = new ArrayList<>();
        boolean any = false;
        for (Ticket t : tickets) {
            boolean covered = covers(scope, v, t);
            firstCovered |= covered && t.first();
            if (covered && (!t.refunded() || t.first())) {
                labels.add(t.label());
                originalConfig = originalConfig == null ? t.configId() : originalConfig;
            }
            if (t.refunded()) {
                continue;
            }
            long fee = covered ? newFee(v, t) : t.feeCent();
            sum += fee;
            if (covered) {
                any = true;
                // SVC-R3：每张被覆盖的未退票按其营业日一条，单票费没变（只改封顶）的记 0，不落进按计费月 1 日、按影响记的兜底。
                days.add(new RetroDay("bar", v.merchantId(), t.day(), -(fee - t.feeCent())));
            }
        }
        if (!any && !firstCovered) {
            return null;
        }
        Long cap = firstCovered ? v.capCent() : currentCap(monthId);
        long retro = cap == null ? sum : Math.min(sum, cap);
        LocalDate billing = billingMonth(monthId);
        String label = text.merchant(v.merchantId()) + " · 单店票服务费 " + RetroText.month(YearMonth.from(billing));
        return new RetroDocument(DOCUMENT_TYPE, monthId, label, billing, v.projectId(), v.merchantId(), null, "bar", v.merchantId(),
                originalConfig, String.join("、", labels), fees.monthTotal(monthId), retro, null, null, false, false, days);
    }

    private Long currentCap(String monthId) {
        return jdbc.getJdbcTemplate().queryForObject("SELECT CASE WHEN c.switched THEN c.cap ELSE m.cap_cent END FROM "
                + SingleBarServiceFeeService.MONTH_TOTAL_FROM + " WHERE m.id = ?", Long.class, monthId);
    }

    private LocalDate billingMonth(String monthId) {
        return jdbc.getJdbcTemplate().queryForObject("SELECT billing_month FROM single_bar_service_fee_months WHERE id = ?", LocalDate.class, monthId);
    }

    static String adjustmentId(String applicationId, String monthId) {
        return "sbfr_" + Hashing.idempotencyCode(applicationId + "|" + monthId);
    }

    // ================= 执行（SVC-R2 二） =================

    /** 一个计费月：逐票记追溯、按追溯后总额与已登记总额之差入账，写调整行；预览走同一段（RetroLedger 自己不推付账日），返回调整编号。 */
    String apply(RetroExecution exec, RetroDocument doc, FeeVersion v) {
        String monthId = doc.documentId();
        Map<String, Object> month = jdbc.getJdbcTemplate().queryForMap("""
                SELECT m.project_id, m.bar_merchant_id, m.billing_month, m.ar_ap_item_id,
                       EXISTS (SELECT 1 FROM settlement_bills b WHERE b.period_start = m.billing_month
                                  AND (b.project_id IS NULL OR b.project_id = m.project_id) AND b.status = 'settled') AS settled
                  FROM single_bar_service_fee_months m WHERE m.id = ? FOR UPDATE OF m
                """, monthId);
        String project = (String) month.get("project_id");
        String bar = (String) month.get("bar_merchant_id");
        YearMonth billing = YearMonth.from(((java.sql.Date) month.get("billing_month")).toLocalDate());
        String arId = (String) month.get("ar_ap_item_id");
        boolean settled = Boolean.TRUE.equals(month.get("settled"));
        boolean posted = arId != null || settled;
        long before = arId != null ? fees.registeredTotal(monthId) : settled ? 0L : fees.monthTotal(monthId);
        long retroBefore = fees.monthRetro(monthId);
        for (Ticket t : tickets(List.of(monthId))) {
            if (covers(exec.scope(), v, t) && (!t.refunded() || t.first())) {
                jdbc.update("""
                        INSERT INTO single_bar_service_fee_ticket_retros (parent_ticket_id, application_id, month_id, config_id, fee_bps,
                            fixed_amount_cent, fee_cent, prev_config_id, prev_fee_cent, locks_month_cap, month_cap_cent, executed_at)
                        VALUES (:t, :app, :m, :cfg, :bps, :fixed, :fee, :prev, :prev_fee, :first, :cap, :at)
                        """, new MapSqlParameterSource().addValue("t", t.ticketId()).addValue("app", exec.applicationId()).addValue("m", monthId)
                        .addValue("cfg", v.id()).addValue("bps", v.fixedAmountCent() == null ? v.feeBps() : null, java.sql.Types.INTEGER)
                        .addValue("fixed", v.fixedAmountCent(), java.sql.Types.BIGINT).addValue("fee", newFee(v, t))
                        .addValue("prev", t.configId() == null ? "" : t.configId()).addValue("prev_fee", t.feeCent())
                        .addValue("first", t.first()).addValue("cap", t.first() ? v.capCent() : null, java.sql.Types.BIGINT)
                        .addValue("at", Timestamp.from(exec.executedAt())));
            }
        }
        long after = fees.monthTotal(monthId);
        long diff = after - before;
        long retroDelta = fees.monthRetro(monthId) - retroBefore;
        YearMonth executionMonth = fees.businessMonth(project, bar, exec.executedAt());
        String period = executionMonth.toString();
        long carried = executionMonth.equals(billing) ? 0L : retroDelta;
        Instant now = exec.executedAt();
        String adjustment = adjustmentId(exec.applicationId(), monthId);
        SingleBarServiceFeeService.Cut cut = SingleBarServiceFeeService.Cut.NONE;
        String supplement = null;
        long reopened = 0L;
        String dueId = null;
        long due = 0L;
        if (posted && diff > 0L) {
            ArApItemRecord current = fees.currentReceivable(monthId);
            if (current == null) {
                // 原账单已付清（或 0 元没挂过）：另挂补收（地图 755「已实收不足的补收差额」）。
                supplement = retroLedger.post(exec, entry(exec, -diff, bar, project, adjustment, billing, period, null, null));
            } else {
                // 还没付（付了一部分的只管没付的那部分）：整张作废重开（追-119 所选 C；地图 755「未收部分调整为重算后的待收金额」）。
                reopened = current.unpaidAmountCent();
                cut = fees.cut(monthId, reopened, adjustment, "SBF-作废-", period, now);
                supplement = retroLedger.post(exec, entry(exec, -(reopened + diff), bar, project, adjustment, billing, period,
                        SingleBarServiceFeeService.LINE_LABEL + "（作废重开，含" + exec.feeLabel() + "追溯追收 " + RetroText.money(diff) + "）", diff));
            }
            if (arId == null && supplement != null) {
                jdbc.getJdbcTemplate().update("UPDATE single_bar_service_fee_months SET ar_ap_item_id = ? WHERE id = ?", supplement, monthId);
            }
        } else if (posted && diff < 0L) {
            // 先冲小没付的，付款日与异议截止用原来的（追-120、追-122）；冲不完的列应退（上一次的应退另走，不相扣，追-121）。
            cut = fees.cut(monthId, -diff, adjustment, "SBF-CZ-", period, now);
            due = -diff - cut.cent();
            if (due > 0L) {
                dueId = retroLedger.post(exec, entry(exec, due, bar, project, adjustment, billing, period, null, null));
            }
        }
        jdbc.update("""
                INSERT INTO single_bar_service_fee_adjustments (refund_id, month_id, accounting_period, before_cent, after_cent, pending_cut_cent,
                    refund_due_cent, reversal_item_id, restated_item_id, refund_due_item_id, retro_application_id, supplement_item_id,
                    supplement_cent, reopened_cent, carried_cent)
                VALUES (:id, :m, :period, :before, :after, :cut, :due, :rev, :restated, :due_item, :app, :supplement, :supplement_cent,
                    :reopened, :carried)
                """, new MapSqlParameterSource().addValue("id", adjustment).addValue("m", monthId).addValue("period", period)
                .addValue("before", before).addValue("after", after).addValue("cut", cut.cent()).addValue("due", due)
                .addValue("rev", cut.reversalId()).addValue("restated", cut.restatedId()).addValue("due_item", dueId)
                .addValue("app", exec.applicationId()).addValue("supplement", supplement)
                .addValue("supplement_cent", supplement == null ? 0L : diff).addValue("reopened", reopened).addValue("carried", carried));
        if (diff < 0L) {
            fees.checkArrearsAfterReduction(cut);
        }
        exec.parties().add("paid", "merchant", bar, "service_fee", -diff);
        return adjustment;
    }

    private static RetroLedger.Entry entry(RetroExecution exec, long signedCent, String bar, String project, String adjustment, YearMonth billing,
                                           String period, String displayLabel, Long retroCent) {
        return new RetroLedger.Entry(exec.applicationId(), "service_fee", signedCent, "merchant", bar, null, project, project,
                SingleBarServiceFeeService.SOURCE_TYPE, adjustment, List.of(billing.toString()), period, null,
                SingleBarServiceFeeService.LINE_LABEL, displayLabel, retroCent, null);
    }

    // ================= 已冲回、通知、账单旁注（SVC-R3、SVC-R6） =================

    /**
     * 后来退票冲回的（追-17）：该申请执行之后的退款行把这个月的追溯部分改计到退票当月（carried_cent），且没有更晚一份追溯盖过这个月；合计 −carried_cent。
     */
    Map<String, SettlementConfigRetroRecalculator.RetroReversed> reversed(String applicationId) {
        Map<String, SettlementConfigRetroRecalculator.RetroReversed> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT a.month_id, -SUM(a.carried_cent) AS reversed
                  FROM single_bar_service_fee_adjustments a
                  JOIN settlement_config_retro_applications p ON p.id = :app
                 WHERE a.retro_application_id IS NULL AND a.created_at > p.executed_at AND a.carried_cent <> 0
                   AND a.month_id IN (SELECT r.month_id FROM single_bar_service_fee_adjustments r WHERE r.retro_application_id = :app)
                   AND NOT EXISTS (SELECT 1 FROM single_bar_service_fee_adjustments later
                                     JOIN settlement_config_retro_applications q ON q.id = later.retro_application_id
                                    WHERE later.month_id = a.month_id AND q.executed_at > p.executed_at)
                 GROUP BY a.month_id
                """, new MapSqlParameterSource("app", applicationId), rs -> {
            out.put(rs.getString("month_id"), new SettlementConfigRetroRecalculator.RetroReversed(rs.getLong("reversed"), 0L, null));
        });
        return out;
    }

    /**
     * 给该酒吧的汇总短信正文（追-44；服务费是酒吧补交，方向与票款类相反，按调整行写）：作废重开、另挂补收、并进月账单、冲小、应退各一句。
     */
    String merchantNotice(String applicationId, String merchantId, String change, String range) {
        List<String> parts = new ArrayList<>();
        jdbc.query("""
                SELECT m.billing_month, a.before_cent, a.after_cent, a.supplement_item_id, a.supplement_cent, a.reopened_cent, a.pending_cut_cent,
                       a.refund_due_cent, a.reversal_item_id, (SELECT r.unpaid_amount_cent FROM ar_ap_items r WHERE r.id = a.restated_item_id) AS left_unpaid
                  FROM single_bar_service_fee_adjustments a JOIN single_bar_service_fee_months m ON m.id = a.month_id
                 WHERE a.retro_application_id = :app AND m.bar_merchant_id = :bar
                 ORDER BY m.billing_month, a.month_id
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("bar", merchantId), rs -> {
            long diff = rs.getLong("after_cent") - rs.getLong("before_cent");
            String month = RetroText.month(YearMonth.from(rs.getObject("billing_month", LocalDate.class)));
            long reopened = rs.getLong("reopened_cent");
            long cut = rs.getLong("pending_cut_cent");
            if (diff > 0L && reopened > 0L) {
                parts.add("应补交 " + RetroText.money(diff) + "；" + month + "账单 " + RetroText.money(reopened) + "作废，重开 "
                        + RetroText.money(reopened + diff));
            } else if (diff > 0L && rs.getString("supplement_item_id") != null) {
                parts.add("应补交 " + RetroText.money(diff));
            } else if (diff > 0L) {
                parts.add("应补交 " + RetroText.money(diff) + "，并入 " + month + "账单");
            } else if (diff < 0L) {
                if (cut > 0L) {
                    long left = rs.getObject("left_unpaid") == null ? 0L : rs.getLong("left_unpaid");
                    parts.add("待付由 " + RetroText.money(left + cut) + "减为 " + RetroText.money(left) + "，付款日不变");
                }
                if (rs.getLong("refund_due_cent") > 0L) {
                    parts.add("退给您 " + RetroText.money(rs.getLong("refund_due_cent")));
                }
            }
        });
        if (parts.isEmpty()) {
            return null;
        }
        return ComprehensiveServiceFeeRetroRecalculator.FEE_LABEL + "追溯：" + change + "，" + range + "，" + String.join("；", parts);
    }

    /** 冲小的异议截止取原账单的（追-122）；没有冲小的返回空（新开账单按追溯补退规则推算）。 */
    LocalDate objectionDeadline(String applicationId, String merchantId) {
        return jdbc.query("""
                SELECT s.objection_deadline FROM single_bar_service_fee_adjustments a
                  JOIN single_bar_service_fee_months m ON m.id = a.month_id
                  JOIN ar_ap_items r ON r.id = a.reversal_item_id
                  JOIN internal_payable_schedules s ON s.ar_ap_item_id = r.origin_item_id
                 WHERE a.retro_application_id = :app AND m.bar_merchant_id = :bar AND a.after_cent < a.before_cent
                 ORDER BY s.objection_deadline LIMIT 1
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("bar", merchantId),
                (rs, i) -> rs.getObject(1, LocalDate.class)).stream().findFirst().orElse(null);
    }

    /**
     * SVC-R6（追-111、追-119）：综合账单「门票综合服务费」名目后的旁注——账单被作废重开的写重开在哪个月，合了追溯的写其中追溯补收或减收多少；没有返回空串。
     */
    public String billNote(String barMerchantId, YearMonth month) {
        return jdbc.query("""
                SELECT m.posted_retro_cent,
                       (SELECT a.accounting_period FROM single_bar_service_fee_adjustments a WHERE a.month_id = m.id
                           AND a.retro_application_id IS NOT NULL AND a.reopened_cent > 0 ORDER BY a.created_at DESC LIMIT 1) AS reopened_in
                  FROM single_bar_service_fee_months m WHERE m.bar_merchant_id = :bar AND m.billing_month = :month ORDER BY m.id
                """, new MapSqlParameterSource().addValue("bar", barMerchantId).addValue("month", month.atDay(1)), (rs, i) -> {
            String reopenedIn = rs.getString("reopened_in");
            long retro = rs.getLong("posted_retro_cent");
            return reopenedIn != null ? "（原账单已作废，重开在 " + RetroText.month(YearMonth.parse(reopenedIn)) + "账单）"
                    : retro > 0L ? "（其中追溯补收 " + RetroText.money(retro) + "）"
                    : retro < 0L ? "（其中追溯减收 " + RetroText.money(retro) + "）" : "";
        }).stream().filter(n -> !n.isEmpty()).findFirst().orElse("");
    }

    // ================= 看每张票（SVC-R9） =================

    /** 一张票：票号、卖出日（付款营业日）、实付、原来那版短写、原服务费、重算服务费、是否锁封顶的那张、是否已整张退款。 */
    public record RetroServiceFeeTicket(String ticketNo, LocalDate soldOn, long baseCent, String originalLabel, long originalFeeCent,
                                        long retroFeeCent, boolean locksMonthCap, boolean refunded) {
    }

    /** 分页结果。 */
    public record RetroServiceFeeTicketPage(List<RetroServiceFeeTicket> items, int total, int page, int size) {
    }

    /**
     * 执行过的读逐票追溯记录（执行时的数）；没执行的按申请的范围与版本现算、不加锁、不落库（与预览同一取数）。月不属于该申请返回 null。
     */
    RetroServiceFeeTicketPage tickets(String applicationId, boolean executed, RetroScope scope, FeeVersion v, String monthId, int page,
                                      int size) {
        List<RetroServiceFeeTicket> rows = new ArrayList<>();
        if (executed) {
            Map<String, String> labels = new LinkedHashMap<>();
            jdbc.query("""
                    SELECT x.parent_ticket_id, x.prev_config_id, x.prev_fee_cent, x.fee_cent, x.locks_month_cap,
                           (c.fixed_amount_cent IS NOT NULL OR c.fee_bps IS NOT NULL) AS known, c.fee_bps, c.fixed_amount_cent, c.monthly_cap_amount_cent
                      FROM single_bar_service_fee_ticket_retros x LEFT JOIN comprehensive_service_fee_configs c ON c.id = x.prev_config_id
                     WHERE x.application_id = :app AND x.month_id = :m
                    """, new MapSqlParameterSource().addValue("app", applicationId).addValue("m", monthId), rs -> {
                labels.put(rs.getString("parent_ticket_id"), rs.getBoolean("known")
                        ? new FeeVersion(null, null, null, null, rs.getInt("fee_bps"), (Long) rs.getObject("fixed_amount_cent", Long.class),
                        (Long) rs.getObject("monthly_cap_amount_cent", Long.class)).valueLabel() + "|" + rs.getLong("prev_fee_cent") + "|"
                        + rs.getLong("fee_cent") + "|" + rs.getBoolean("locks_month_cap")
                        : "原来没配|" + rs.getLong("prev_fee_cent") + "|" + rs.getLong("fee_cent") + "|" + rs.getBoolean("locks_month_cap"));
            });
            if (labels.isEmpty()) {
                return null;
            }
            for (Ticket t : tickets(List.of(monthId))) {
                String row = labels.get(t.ticketId());
                if (row != null) {
                    String[] p = row.split("\\|");
                    rows.add(new RetroServiceFeeTicket(t.ticketNo(), t.day(), t.baseCent(), p[0], Long.parseLong(p[1]), Long.parseLong(p[2]),
                            Boolean.parseBoolean(p[3]), t.refunded()));
                }
            }
        } else {
            if (scope == null || v == null) {
                return null;
            }
            boolean any = false;
            for (Ticket t : tickets(List.of(monthId))) {
                if (covers(scope, v, t) && (!t.refunded() || t.first())) {
                    any = true;
                    rows.add(new RetroServiceFeeTicket(t.ticketNo(), t.day(), t.baseCent(), t.label(), t.feeCent(), newFee(v, t), t.first(),
                            t.refunded()));
                }
            }
            if (!any) {
                return null;
            }
        }
        int from = Math.min(rows.size(), (page - 1) * size);
        return new RetroServiceFeeTicketPage(rows.subList(from, Math.min(rows.size(), from + size)), rows.size(), page, size);
    }
}
