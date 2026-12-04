package com.complex.platform.ticketing;

// 文件版本：V0.01

/**
 * 第十八批 DH 段第 395 条 E1-GC-R5（追-136；2026-12-02 GC-Q1「这次都拦」；ENUM:52「试算不通过的配置无效、不得生效」）：票务域只问
 * 「这样改了以后，可售通票最不利的一张票可分配池会不会变成负数」，试算由结算配置中心承接（同 {@link SingleBarServiceFeeConfigPort} 范式）。
 */
public interface PassPoolFloorPort {

    /**
     * 在保存点里先跑 change，再按待生效配置的生效日逐日试算 projectId、ticketTypeId（空＝不限）范围内的可售通票，试完回滚；
     * 有变负的 409 PASS_POOL_NEGATIVE。
     */
    void requireNonNegative(String projectId, String ticketTypeId, Runnable change);
}
