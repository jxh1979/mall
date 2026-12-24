package com.complex.platform.settlement;

// 文件版本：V0.05

import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 第十八批 BA 段第 355 条 355-R1 内部结算价按生效起始日期生效的定时作业（BSM:521「……按指定日期生效，不即改即生效」）。同
 * {@link com.complex.platform.finance.FinanceFinalMarkOverdueJob} 范式：业务规则在 {@link InternalPriceScheduledActivationService#activateDue}，
 * 这里只做 @Scheduled 薄包装，默认关闭，prod 开启（每 5 分钟对齐整点一轮，见下）。
 * 第十八批 BQ 段第 371 条 371-R1：同一开关、同一周期，内部结算价之后转正结算配置中心到日的单行涉钱配置
 * （{@link SettlementConfigScheduledActivationService#activateDue}）。
 * 第十八批 DU 段第 728 条 728-R1（BSM:521「新版本只对生效日之后发生的业务适用，已发生的业务一律按当时生效的版本计算」；ENUM:187「全系统的钱账统一按
 * 「营业日」归集」；JDR-15 准点切换、JDR-16 按范围营业日起点；收掉控制席自定 48 的约 10 分钟偏差）：由固定间隔（原默认每 10 分钟一轮）改为对齐整点的
 * cron，每 5 分钟的第 1 秒触发，不写 zone（按 JVM 默认时区）。营业日起点只能配整点（cutoff_hour 0～23），各时区偏移都是 15 分钟的倍数，所以各范围
 * （酒吧按该酒吧，其他商户与项目按所属综合体，全平台按平台默认）的营业日起点都落在格点上：起点前已批准的以后日期版本在生效日营业日起点后 1 秒内转正，
 * 另每 5 分钟一轮兜底，失败下一轮再试。经本作业到日转正的十类：① 分配方式 ticket_distribution_configs；② 门票综合服务费
 * comprehensive_service_fee_configs；③ 通票凑整参数 ticket_combo_discount_configs；④ 渠道费用（销售渠道费与支付通路费）channel_fee_configs；
 * ⑤ 卡座提成费率 bar_commission_rate_configs；⑥ 赠送权益预估成本 pass_gift_cost_configs；⑦ 高价值判定阈值 high_value_thresholds；
 * ⑧ 通票分账通告期 ticket_distribution_notice_period；⑨ 非积分商户账单异议期 settlement_objection_period_policy；
 * ⑩ 内部结算价 internal_price_catalog（连同四处业务快照）。后来加的见 {@link SettlementConfigScheduledActivationService#DATED}。
 */
// ponytail: 上限＝营业日起点后 1 秒；定时线程都被别的作业占着时再晚几秒；营业日配置切换当天起点不在整点的（生效时刻落在新起点之后）
// 最多晚约 5 分钟。要更准再改成按各范围下一起点到点预排。
@Component
public class InternalPriceScheduledActivationJob {

    private final InternalPriceScheduledActivationService activation;
    private final SettlementConfigScheduledActivationService configActivation;
    private final boolean scheduledEnabled;

    public InternalPriceScheduledActivationJob(InternalPriceScheduledActivationService activation,
            SettlementConfigScheduledActivationService configActivation,
            @Value("${settlement.internal-price-activation.scheduled.enabled:false}") boolean scheduledEnabled) {
        this.activation = activation;
        this.configActivation = configActivation;
        this.scheduledEnabled = scheduledEnabled;
    }

    @ConditionalOnProperty(name = "settlement.internal-price-activation.scheduled.enabled", havingValue = "true")
    @Scheduled(cron = "${settlement.internal-price-activation.scheduled.cron:1 0/5 * * * *}")
    public void scheduledActivate() {
        if (scheduledEnabled) {
            activation.activateDue(Instant.now());
            configActivation.activateDue(Instant.now());
        }
    }
}
