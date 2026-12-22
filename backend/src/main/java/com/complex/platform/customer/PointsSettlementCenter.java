package com.complex.platform.customer;

// 文件版本：V0.02

import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1P-R2（追-175）：积分兑换券由哪家公司出钱＝当时生效的全国积分参数里的积分发行费收款主体（全国积分结算中心）。
 * 没有生效的全国参数时返回空、不拦核销（积分转可用本来就要求有它）。
 */
@Component
public class PointsSettlementCenter {

    private final TicketRewardConfigService configs;

    public PointsSettlementCenter(TicketRewardConfigService configs) {
        this.configs = configs;
    }

    public String entityId(Instant at) {
        return effective(at).map(c -> c.values().receiverEntityId()).orElse(null);
    }

    /** 当时生效的全国积分参数。 */
    public Optional<TicketRewardConfig> effective(Instant at) {
        return configs.effectiveOptional("national", null, null, null, at);
    }
}
