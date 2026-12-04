package com.complex.platform.amusement;
import org.springframework.beans.factory.annotation.Value;

import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 游乐巡检到期调度作业（T3.1，同 TicketOrderExpiryJob/DashboardAggregationJob 模式）：
 * 业务逻辑在可直接调用的 {@link AmusementService#generateDueInspectionTasks(Instant)}，此处仅薄 @Scheduled 包装，
 * 便于单测直调对拍。定时任务通过 @ConditionalOnProperty 默认关闭（需显式开
 * amusement.inspection-task.scheduled.enabled=true 才注册），测试期不乱跑。
 *
 * <p>修复背景（深挖/审计 A4 相关）：V143 已建 amusement_inspection_tasks 表并承诺「按周期生成定期检修任务」，
 * 但生成调度此前一行未写（有表无逻辑），巡检到期只能在核销时被动拦截、无主动提醒。本作业激活该表。
 */
@Component
public class AmusementInspectionTaskJob {

    private final AmusementService service;
    private final Clock clock;
    private final boolean scheduledEnabled;

    /** 第十八批 BS 段第 373 条 373-R2：每轮生成到期任务后判当班未抽检（沿用本作业开关与间隔）；单测未注入即不判。 */
    @Autowired(required = false)
    AmusementSpotCheckService spotChecks;

    /** 第十八批 CV 段第 443 条 443-R1：每轮补记游乐设备停运与停用事件（沿用本作业开关与间隔）；单测未注入即不记。 */
    @Autowired(required = false)
    AmusementDeviceStopEventRecorder stopEvents;

    @Autowired
    public AmusementInspectionTaskJob(
            AmusementService service,
            @Value("${amusement.inspection-task.scheduled.enabled:false}") boolean scheduledEnabled) {
        this(service, Clock.systemUTC(), scheduledEnabled);
    }

    AmusementInspectionTaskJob(AmusementService service, Clock clock) {
        this(service, clock, true);
    }

    AmusementInspectionTaskJob(AmusementService service, Clock clock, boolean scheduledEnabled) {
        this.service = service;
        this.clock = clock;
        this.scheduledEnabled = scheduledEnabled;
    }

    /** @Scheduled 薄包装：默认关闭，仅在 amusement.inspection-task.scheduled.enabled=true 时注册。 */
    @ConditionalOnProperty(name = "amusement.inspection-task.scheduled.enabled", havingValue = "true")
    @Scheduled(fixedDelayString = "${amusement.inspection-task.scheduled.fixed-delay-ms:300000}")
    public void scheduledGenerateDueTasks() {
        if (!scheduledEnabled) {
            return;
        }
        Instant now = Instant.now(clock);
        service.generateDueInspectionTasks(now);
        if (spotChecks != null) {
            spotChecks.detectMisses(now);
        }
        if (stopEvents != null) {
            stopEvents.sync(now);
        }
    }
}
