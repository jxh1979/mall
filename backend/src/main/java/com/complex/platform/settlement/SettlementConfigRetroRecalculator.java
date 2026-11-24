package com.complex.platform.settlement;

// 文件版本：V0.01

import java.time.LocalDate;
import java.util.List;

/**
 * 第十八批 CR 段第 395 条 395-R2（BSM:521「经最高权限审批后才可执行，追溯的范围与影响金额逐笔留痕。」；第十八批裁决 82「申请时系统按新版本逐笔重算、
 * 列出逐笔影响金额；最高权限批准后……自动补记调整、多退少补；原单锁定版本不改」）：一类涉钱配置一个重算器——列出可申请追溯的已生效版本，
 * 列出追溯范围内该版本应适用的已出单据并按新版本重算，执行前核范围内数据已标最终，执行时按差额补记调整。由 {@link SettlementConfigRetroService}
 * 按配置类型取用，其余配置类型按设计一类一段另行接入。
 */
public interface SettlementConfigRetroRecalculator {

    /** 结算配置中心的配置组码（与转正泛化的 configType 同词）。 */
    String configType();

    /** 可申请追溯的已生效版本（非草案、已生效、填了生效起始日期；待生效的追溯范围还没过完，不列，控制席自定 85），新到旧。 */
    List<RetroVersion> versions();

    /** 指定的已生效版本；不存在、是草案、待生效、已下线或没有生效起始日期时返回 null。 */
    RetroVersion version(String configId);

    /** [from, to]（按营业日）内按该版本范围应适用的已出单据：单据现记金额与按该版本重算的金额。 */
    List<RetroDocument> recalculate(String configId, LocalDate from, LocalDate to);

    /** 执行前（ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」）：[from, to] 内所涉单位各营业日须已标最终，否则 409。 */
    void requireFinal(String configId, LocalDate from, LocalDate to);

    /** 按影响金额（正＝少补，负＝多退）补记调整，关联追溯申请编号；返回调整记录编号。 */
    String post(String applicationId, RetroDocument document, long impactCent);

    /** 可申请追溯的版本：summary 为中文说明（范围、取值），effectiveFrom 为该版本生效起始日期。 */
    record RetroVersion(String configType, String configId, String summary, LocalDate effectiveFrom) {
    }

    /**
     * 追溯范围内的一笔单据：originalConfigId 为单据固化的配置版本（单据未记版本编号的为空），payeeId 与 unitId 为补记调整的对象与所属单位。
     */
    record RetroDocument(String documentType, String documentId, LocalDate businessDate, String originalConfigId,
                         long documentAmountCent, long retroAmountCent, String payeeId, String unitId) {
    }
}
