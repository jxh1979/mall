package com.complex.platform.settlement;

// 文件版本：V0.06

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.ticketing.VerificationReversedEvent;
import java.time.Instant;
import java.time.YearMonth;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import static com.complex.platform.common.Strings.trimToNull;

/**
 * 结算状态机重构(AUD-013)：核销冲正 → 追加一条<b>不可变负向</b>结算事实（严格取原核销行的反）。
 *
 * <p>监听 ticketing 域 {@link VerificationReversedEvent}（携带原 verificationId），读原核销结算行
 * {@code ST-VS-<verificationId>}，append 负向行 {@code ST-VR-<reversalId>}：金额/次数/客数皆取反 →
 * 任一聚合 SUM 对"核销+冲正"配对天然净为 0，已核销消费不再向商户结算。
 *
 * <p><b>月份归属（未过账净额重算 vs 已过账调整）</b>：
 * <ul>
 *   <li>原核销所属月账单<b>未过账</b>(无单/draft/confirmed) → 负向行落<b>原月</b>(business_at=原核销时刻)，
 *       该月重算天然净掉正向；</li>
 *   <li>原月账单<b>已过账</b>(settled/reversed，商户已收款不可改历史) → 负向行落<b>当月</b>(business_at=now)，
 *       作为当期红冲从当月分池扣回（不删历史行，符合"已过账生成调整"口径）。</li>
 * </ul>
 *
 * <p><b>AFTER_COMMIT + REQUIRES_NEW</b>：与 {@link SettlementSettledConsumer} 同——冲正主链提交后触发、开新事务，
 * 下游失败不回滚冲正。<b>幂等</b>：transaction_no {@code ST-VR-<reversalId>} 全局唯一 → 重放 DO NOTHING。
 * 原结算行缺失（原正向从未落账）→ no-op（无正向可冲，净额已正确）。
 */
@Component
public class SettlementReversedConsumer {

    private static final String TRANSACTION_TYPE_VERIFICATION_REVERSED = "verification_reversed";
    private static final String STATUS_DRAFT = "draft";

    private final JdbcSettlementTransactionRepository transactionRepository;
    private final JdbcSettlementBillRepository billRepository;
    private final BusinessDayResolver businessDays;

    public SettlementReversedConsumer(JdbcSettlementTransactionRepository transactionRepository,
                                      JdbcSettlementBillRepository billRepository, BusinessDayResolver businessDays) {
        this.transactionRepository = transactionRepository;
        this.billRepository = billRepository;
        this.businessDays = businessDays;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onVerificationReversed(VerificationReversedEvent event) {
        if (event == null) {
            return;
        }
        String verificationId = trimToNull(event.verificationId());
        String reversalId = trimToNull(event.reversalId());
        if (verificationId == null || reversalId == null) {
            return; // 无锚点无法冲正取反/幂等 → 跳过（不阻断冲正主链）。
        }
        var original = transactionRepository.findVerificationSettledByVerificationId(verificationId);
        if (original == null) {
            return; // 原正向结算事实缺失（direct 出票无快照/事件曾丢失）→ 无正向可冲，净额已正确。
        }

        Instant businessAt = reversalBusinessAt(original.projectId(), original.businessAt(), Instant.now());

        transactionRepository.insertImmutableFact(new SettlementTransactionRecord(
                "st_vr_" + reversalId,
                "ST-VR-" + reversalId,
                TRANSACTION_TYPE_VERIFICATION_REVERSED,
                original.entitlementId(),
                original.orderId(),
                original.ticketTypeId(),
                verificationId,               // verification_id：溯源被冲正的原核销
                original.entitlementType(),
                -1,                           // verified_count：冲减一次核销
                original.totalTimes(),
                -original.numPeople(),        // num_people：冲减客数
                -original.verifiedAmountCent(),   // allocated：取反（CHECK 要求冲正行 <=0）
                -original.verifiedAmountCent(),   // verified：严格取原核销行金额的反
                0L,                           // unverified：增量/冲正行恒 0
                original.beneficiaryType(),
                original.merchantId(),
                original.projectId(),
                STATUS_DRAFT,
                original.entitlementValidTo(),
                original.exclusiveMerchantId(),
                businessAt,
                -original.discountAmountCent(),  // D6：折扣额取原行反（CHECK 要求冲正行 <=0），配对天然净掉
                // P6：综合服务费取原 ST-VS 行【实收】之反(<=0),config_id 沿用原行 → 本冲正行进「商户×规则」月累计=
                //   天然释放封顶额度;Σ(核销+冲正)对跨月红冲精确对冲(固定额/封顶/比例三模式全守恒)。原行 fee 缺失(遗留)→ 0。
                -original.compServiceFeeCent(),
                original.compServiceFeeConfigId(),
                // V355(B-7):原行归某主体时,冲正行必须原样带上主体 id,否则撞 chk_st_beneficiary 直接落不下。
                original.beneficiaryEntityId(),
                // S3:父票锚点原样沿用被冲那行 —— 冲正把该票的综合服务费净额抵回 0,锚点复位,
                //   这张票下一次核销可以重新收一道(否则冲掉首笔核销 = 这张票永远免这道费)。
                original.parentTicketId(),
                // S6:赠送权益预估成本取原 ST-VS 行之反(<=0),config_id 沿用原行 → 本冲正行进「项目×规则」
                //   月累计=天然释放封顶额度;该票 G 净额抵回 0 → 锚点复位,下一次核销可重新计提。
                -original.giftCostCent(),
                original.giftCostConfigId(),
                -original.routeFeeCent(),     // 第十八批第 3 条：通路费取原行之反
                negate(original.domainShareCent())));  // 176-R1：域份额取原行之反（null 仍 null）
    }

    /**
     * TK-05-R4（BSM:804「已完成分账的票发生退款时，按与结算相反的顺序逐段冲回：先冲回域内实际提供方已收份额，再冲回域间份额，最后处理第三方
     * 渠道费用……所退票已计收的门票综合服务费随票全额退回……每一段冲回都生成反向结算记录，不覆盖原归属、原计算与原结算记录」）：
     * 通票分账在每次核销时形成核销结算事实（ST-VS，带提供方、业态归属与综合服务费），月结由事实逐段拆出提供方份额、业态（域间）份额与渠道费。
     * 退款实际成功后，对所退权益上每一次成功核销追加一条严格取反的冲回事实（ST-RR，原行不改），月结按同一链路逐段反向冲回；
     * 原核销所属月已结付的落当月，由当月单列追收（{@link #reversalBusinessAt}）。普通退款只发生在完全未核销的票上，没有可冲的核销，天然 no-op。
     * 幂等：transaction_no 由退款与原核销确定，重放 DO NOTHING。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onTicketRefunded(com.complex.platform.ticketing.TicketRewardFacts.Refunded event) {
        String refundId = event == null ? null : trimToNull(event.refundId());
        if (refundId == null) {
            return;
        }
        for (String verificationId : transactionRepository.findSettledVerificationsOfSucceededRefund(refundId)) {
            var original = transactionRepository.findVerificationSettledByVerificationId(verificationId);
            if (original == null) {
                continue; // 该次核销未形成分账事实（补偿补发行、direct 出票）→ 无可冲。
            }
            String key = java.util.UUID.nameUUIDFromBytes((refundId + "|" + verificationId)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().replace("-", "");
            transactionRepository.insertImmutableFact(new SettlementTransactionRecord(
                    "st_rr_" + key, "ST-RR-" + key, TRANSACTION_TYPE_VERIFICATION_REVERSED,
                    original.entitlementId(), original.orderId(), original.ticketTypeId(), verificationId,
                    original.entitlementType(), -1, original.totalTimes(), -original.numPeople(),
                    -original.verifiedAmountCent(), -original.verifiedAmountCent(), 0L,
                    original.beneficiaryType(), original.merchantId(), original.projectId(), STATUS_DRAFT,
                    original.entitlementValidTo(), original.exclusiveMerchantId(),
                    reversalBusinessAt(original.projectId(), original.businessAt(), Instant.now()),
                    -original.discountAmountCent(), -original.compServiceFeeCent(), original.compServiceFeeConfigId(),
                    original.beneficiaryEntityId(), original.parentTicketId(), -original.giftCostCent(), original.giftCostConfigId(),
                    -original.routeFeeCent(), negate(original.domainShareCent())));
        }
    }

    private static Long negate(Long value) {
        return value == null ? null : -value;
    }

    /**
     * 原核销所属月已过账 → 红冲落当月(now)；否则落原月(原核销时刻)由该月重算净掉。
     * FS-021-R2：生产月结出的是平台单（project_id 为空、覆盖全部项目），交易行却带核销项目——项目单与平台单任一已过账即算已过账。
     * 第十八批 X 段 189-R1（BSM:1682「全系统的钱账统一按「营业日」归集」）：原月按营业日定、与月结月窗同口径——项目单按原行项目的营业日，
     * 平台单按唯一启用综合体的营业日（没有或不止一个时出厂），各查各的单。到期归集（{@link SettlementExpiryJob}）晚于原月过账才落的份额同此。
     */
    public Instant reversalBusinessAt(String projectId, Instant originalBusinessAt, Instant now) {
        boolean posted = (projectId != null && posted(projectId, projectId, originalBusinessAt))
                || posted(null, businessDays.soleProject(), originalBusinessAt);
        return posted ? now : originalBusinessAt;
    }

    /** billProjectId 为空＝平台单；原月＝dayProject 综合体营业日下 at 所在营业日的月。 */
    private boolean posted(String billProjectId, String dayProject, Instant at) {
        YearMonth month = YearMonth.from(businessDays.businessDate(dayProject, null, at));
        String status = billRepository.findBillStatusByPeriod(billProjectId, month.atDay(1), month.atEndOfMonth());
        return status != null && !STATUS_DRAFT.equals(status) && !"confirmed".equals(status);
    }
}
