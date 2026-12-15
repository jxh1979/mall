package com.complex.platform.ticketing;

// 文件版本：V0.02

import java.time.LocalDate;
import java.util.List;

/**
 * 第十八批 DH 段第 395 条 E1-GC-R5（追-136；2026-12-02 GC-Q1「这次都拦」；ENUM:52「试算不通过的配置无效、不得生效」）：票务域只问
 * 「这样改了以后，可售通票最不利的一张票可分配池会不会变成负数」，试算由结算配置中心承接（同 {@link SingleBarServiceFeeConfigPort} 范式）。
 *
 * <p>第十八批 DP 段第 512 条 512-R1（规矩 62「改佣金、支付通路费、门票综合服务费、预估成本、内部结算价、票价、上架票种、恢复在售、改权益组成会超池时
 * 可提申请……有平台审批权限的人批了才生效……批准的超出额记下来，之后的改动不得再超过它；最高权限本人改的直接生效」）：另问「会不会让第一段应分合计
 * 超过可分配池、且超过已批的超出额」。
 */
public interface PassPoolFloorPort {

    /**
     * 在保存点里先跑 change，再按待生效配置的生效日逐日试算 projectId、ticketTypeId（空＝不限）范围内的可售通票，试完回滚；
     * 有变负的 409 PASS_POOL_NEGATIVE。
     */
    void requireNonNegative(String projectId, String ticketTypeId, Runnable change);

    /**
     * 发起档（2026-12-10 18DP 控制席判定第 1 点）：同 {@link #requireNonNegative} 先报负池；再按生效档同口径返回超池且超过批准额的逐票明细
     * （不拦，改动照存、照送审），没有返回空表。
     */
    List<OverflowLine> overflows(String projectId, String ticketTypeId, Runnable change);

    /**
     * 生效档：负池照报 PASS_POOL_NEGATIVE（最高权限也拦）；超池且超过批准额的，非最高权限 409 PASS_POOL_OVERFLOW，
     * 最高权限本人直接生效并自动记一份已批准的超池审批申请（changeType、changeId 记这项改动）。
     * 第十八批 DP 段第 512 条 512-R3：changeType＝distribution_scheme（分账方案转正）超池时最高权限也 409，不记批准（2026-12-10 18DP 控制席判定第 3 点）。
     */
    void requireWithinPool(String changeType, String changeId, String projectId, String ticketTypeId, Runnable change);

    /**
     * 一张票在一个综合体超池的明细（分）：最低实付价、第一段应分合计、最不利一份池、每份超出、已批超出（当期已批短期经营激励与已批超池审批取大），
     * 自哪个营业日起；schemeVersionId＝那天在用的方案版本。
     */
    record OverflowLine(String ticketTypeId, String ticketName, String projectId, String projectName, String schemeVersionId,
                        long lowestPriceCent, long firstSegmentCent, long poolCent, long excessCent, long approvedExcessCent,
                        LocalDate fromDate) {
    }
}
