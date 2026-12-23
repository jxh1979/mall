package com.complex.platform.bar;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffProfileRecord;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.gate.GuardedAction;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EI 段第 741 条 741-R4（操作员规矩：账单转坏账的，定金先冻结，由财务决定退还还是没收）：冻结＝已支付、还没挂退款，
 * 且所在台组有账单已转坏账（{@link BarDepositSettlementService#badDebt}），不另设状态。财务批准退回走原路待退，没收同关台没收；欠款账单不动。
 * 转坏账的人与订台客人本人不能处置（最高权限本人除外）。
 */
@Service
public class BarFrozenDepositService {

    static final String MANAGE = "finance.ar_ap.manage";
    private static final String DECIDE_FAILED = "bar.frozen_deposit.decide_failed";

    /** 冻结定金一行：unpaidAmountCent 为转坏账账单此刻仍未收的金额；badDebtConfirmedBy 为转坏账人「姓名（账号）」，多人用顿号隔开。 */
    public record FrozenDeposit(String reservationId, String barName, String tableName, long depositAmountCent, String depositChannel,
            long unpaidAmountCent, String badDebtConfirmedBy) {
    }

    /** decision：refund（原路退回）/ forfeit（没收）；理由必填。 */
    public record DecisionRequest(String idempotencyKey, String decision, String reason) {
    }

    /** refundId：批准退回时生成的原路待退记录，没收为空。 */
    public record Decided(String reservationId, String decision, String refundId) {
    }

    private record Row(String reservationId, String sessionId, String merchantId, String barName, String tableName, String projectId) {
    }

    private static final String ROWS = """
            SELECT DISTINCT ON (r.id) r.id, s.id AS session_id, r.merchant_id, m.merchant_name, t.table_name,
                   COALESCE(sp.project_id, m.project_id) AS project_id
              FROM bar_reservations r
              LEFT JOIN bar_table_sessions s ON s.reservation_id = r.id
              LEFT JOIN bar_tables t ON t.id = COALESCE(s.table_id, r.table_id)
              LEFT JOIN spaces sp ON sp.id = t.space_id
              LEFT JOIN merchants m ON m.id = r.bar_id
             WHERE %s
             ORDER BY r.id, s.opened_at DESC""";

    private final JdbcTemplate jdbc;
    private final BarRepository repository;
    private final BarDepositSettlementService deposits;
    private final BarEntryService entries;
    private final FinanceService finance;
    private final AuthorizationService authorization;
    private final JdbcStaffRepository staff;
    private final CustomerRepository customers;
    private final AuditedOperationExecutor operations;

    public BarFrozenDepositService(JdbcTemplate jdbc, BarRepository repository, BarDepositSettlementService deposits, BarEntryService entries,
            FinanceService finance, AuthorizationService authorization, JdbcStaffRepository staff, CustomerRepository customers,
            AuditedOperationExecutor operations) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.deposits = deposits;
        this.entries = entries;
        this.finance = finance;
        this.authorization = authorization;
        this.staff = staff;
        this.customers = customers;
        this.operations = operations;
    }

    /** 本人应收应付管理权限可触及综合体的冻结定金；商户账号只看本商户。 */
    public PageResponse<FrozenDeposit> list() {
        return operations.readPage(AuditedOperation.of("bar.frozen_deposit.viewed", "bar.frozen_deposit.view_failed", MANAGE, "bar_reservation"), () -> {
            AuthorizationService.ProjectReach reach = authorization.projectReach(authorization.currentActor(), MANAGE);
            Optional<String> merchant = authorization.currentMerchantIdQuietly();
            return rows("""
                    s.id IS NOT NULL AND r.deposit_status = 'paid' AND r.deposit_amount_cent > 0
                    AND EXISTS (SELECT 1 FROM bar_order_suspensions x WHERE x.bar_id = r.bar_id AND x.bad_debt_confirmed_at IS NOT NULL)""").stream()
                    .filter(row -> reach.covers(row.projectId()) && merchant.map(id -> id.equals(row.merchantId())).orElse(true))
                    .flatMap(row -> frozen(row).stream().map(reservation -> view(row, reservation)))
                    .toList();
        });
    }

    @GuardedAction(capability = MANAGE)
    @Transactional
    public Decided decide(String reservationId, DecisionRequest request) {
        // 范围闸在幂等之前（同一幂等键重放也要再过）
        Row row = operations.recordingFailure(DECIDE_FAILED, MANAGE, "bar_reservation", reservationId, request.idempotencyKey(),
                () -> requireScope(reservationId));
        Map<String, Object> detail = new LinkedHashMap<>();
        return operations.executeWrite("decideBarFrozenDeposit:" + reservationId, request.idempotencyKey(), request, Decided.class,
                AuditedOperation.of("bar.frozen_deposit.decided", DECIDE_FAILED, MANAGE, "bar_reservation"),
                () -> dispose(row, request, detail), ignored -> reservationId, detail);
    }

    private Decided dispose(Row row, DecisionRequest request, Map<String, Object> detail) {
        String reason = requireText(request.reason(), "reason");
        String decision = requireText(request.decision(), "decision");
        if (!List.of("refund", "forfeit").contains(decision)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "处理决定只能是原路退回或没收");
        }
        // 更新时间与行锁一并取得，两名财务同时处置只成一个；锁住后再判是否仍冻结。
        jdbc.update("UPDATE bar_reservations SET updated_at = now() WHERE id = ?", row.reservationId());
        BarReservationRecord reservation = frozen(row)
                .orElseThrow(() -> ApiException.conflict("BAR_DEPOSIT_NOT_FROZEN", "这笔定金没有冻结或已处置，请刷新后再看"));
        List<BarBillRecord> badDebts = deposits.badDebtBills(row.sessionId());
        requireNotOwnMatter(reservation, badDebts);
        detail.put("decision", decision);
        detail.put("reason", reason);
        detail.put("deposit_amount_cent", reservation.depositAmountCent());
        detail.put("unpaid_amount_cent", unpaidCent(badDebts));
        if ("forfeit".equals(decision)) {
            deposits.forfeit(reservation, request.idempotencyKey(), Map.of("reason", reason));
            return new Decided(reservation.id(), decision, null);
        }
        String refundId = finance.recordRejectedTicketPaymentRefund("bar_deposit_rejection", reservation.id(), reservation.depositAmountCent(),
                reservation.depositChannel(), entries.originalPaymentRef(reservation), reservation.merchantId(), reservation.barId(),
                row.projectId(), "账单转坏账，财务批准原路退回定金");
        detail.put("refund_id", refundId);
        return new Decided(reservation.id(), decision, refundId);
    }

    /** 仍冻结时返回订台现状：已支付、还没挂退款，且台组有账单已转坏账。 */
    private Optional<BarReservationRecord> frozen(Row row) {
        return row.sessionId() == null || !deposits.badDebt(row.sessionId()) ? Optional.empty()
                : deposits.unsettledDeposits(row.sessionId()).stream().filter(r -> r.id().equals(row.reservationId())).findFirst();
    }

    private Row requireScope(String reservationId) {
        Row row = rows("r.id = ?", reservationId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("BAR_RESERVATION_NOT_FOUND", "酒吧订台不存在或已被删除"));
        if (!authorization.canReachProject(authorization.currentActor(), row.projectId(), MANAGE)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处置其他综合体的订台定金");
        }
        if (!authorization.currentMerchantIdQuietly().map(id -> id.equals(row.merchantId())).orElse(true)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        return row;
    }

    /** 自己确认的坏账、自己订的台不能自己处置；最高权限本人除外（规矩 3）。 */
    private void requireNotOwnMatter(BarReservationRecord reservation, List<BarBillRecord> badDebts) {
        AccessActor actor = authorization.currentActor();
        if (authorization.isMasterAuthority(actor)) {
            return;
        }
        if (confirmers(badDebts).contains(actor.id())) {
            throw ApiException.conflict("BAR_FROZEN_DEPOSIT_SELF_APPROVAL", "转坏账是您本人确认的，请换一名财务处置这笔定金");
        }
        String guest = Optional.ofNullable(reservation.customerId()).flatMap(customers::findCustomerById).map(CustomerRecord::phone)
                .or(() -> repository.findReservationCustomerPhone(reservation.id())).orElse(null);
        if (guest != null && staff.findProfileByUserId(actor.id()).map(StaffProfileRecord::phone).filter(guest::equals).isPresent()) {
            throw ApiException.conflict("BAR_FROZEN_DEPOSIT_SELF_APPROVAL", "您的手机号与订台客人相同，请换一名财务处置这笔定金");
        }
    }

    private FrozenDeposit view(Row row, BarReservationRecord reservation) {
        List<BarBillRecord> badDebts = deposits.badDebtBills(row.sessionId());
        return new FrozenDeposit(reservation.id(), row.barName(), row.tableName(), reservation.depositAmountCent(), reservation.depositChannel(),
                unpaidCent(badDebts), confirmers(badDebts).stream().map(this::nameOf).collect(Collectors.joining("、")));
    }

    private static long unpaidCent(List<BarBillRecord> bills) {
        return bills.stream().filter(bill -> !List.of("settled", "merged", "void").contains(bill.settlementStatus()))
                .mapToLong(bill -> bill.payableAmountCent() + bill.tipAmountCent() - bill.paidAmountCent()).sum();
    }

    private List<String> confirmers(List<BarBillRecord> badDebts) {
        return badDebts.stream().flatMap(bill -> jdbc.queryForList("""
                SELECT bad_debt_confirmed_by FROM bar_order_suspensions
                 WHERE (order_id = ? OR bill_id = ?) AND bad_debt_confirmed_at IS NOT NULL""", String.class, bill.orderId(), bill.id()).stream())
                .distinct().toList();
    }

    private String nameOf(String userId) {
        String username = jdbc.queryForList("SELECT username FROM access_users WHERE id = ?", String.class, userId).stream().findFirst().orElse(userId);
        return staff.findProfileByUserId(userId).map(StaffProfileRecord::name).filter(name -> !name.isBlank())
                .map(name -> name + "（" + username + "）").orElse(username);
    }

    private List<Row> rows(String where, Object... args) {
        return jdbc.query(ROWS.formatted(where), (rs, n) -> new Row(rs.getString("id"), rs.getString("session_id"), rs.getString("merchant_id"),
                rs.getString("merchant_name"), rs.getString("table_name"), rs.getString("project_id")), args);
    }
}
