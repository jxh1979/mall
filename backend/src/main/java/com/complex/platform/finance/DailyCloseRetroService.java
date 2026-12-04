package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.settlement.RetroText;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R16（追-27；ENUM:190「……同时在原营业日的日结锁定表单上关联显示该笔补录的金额与情况，两边互相可查。」）：
 * 原营业日的日结上挂已执行追溯的差额行（只展示，不写补录单、不改锁定金额）；酒吧日结 bar、merchant 两个范围码都认。范围走
 * {@link FinanceService#requireDailyCloseInScope}。
 */
@Service
public class DailyCloseRetroService {

    private final FinanceService financeService;
    private final JdbcTemplate jdbc;

    public DailyCloseRetroService(FinanceService financeService, JdbcTemplate jdbc) {
        this.financeService = financeService;
        this.jdbc = jdbc;
    }

    /** 日结上的一行追溯差额：申请、费种、起止、笔数、补、退、状态、执行时间与一句中文。 */
    public record DailyCloseRetroAdjustment(String applicationId, String feeLabel, LocalDate retroFrom, LocalDate retroTo, int docCount,
                                            long payCent, long collectCent, String status, Instant executedAt, String text) {
    }

    @Transactional(readOnly = true)
    public List<DailyCloseRetroAdjustment> list(String dailyCloseId) {
        DailyCloseRecord close = financeService.requireDailyCloseInScope(dailyCloseId, "finance.daily_close.manage");
        String[] types = "project".equals(close.scopeType()) ? new String[]{"project"} : new String[]{"bar", "merchant"};
        return jdbc.query("""
                SELECT a.id, a.fee_label, a.retro_from, a.retro_to, a.status, a.executed_at, d.doc_count, d.pay_cent, d.collect_cent
                  FROM settlement_config_retro_days d JOIN settlement_config_retro_applications a ON a.id = d.application_id
                 WHERE a.status = 'executed' AND d.scope_type = ANY (?) AND d.scope_id = ? AND d.business_date = ?
                 ORDER BY a.executed_at, a.id
                """, (rs, i) -> {
                    String fee = rs.getString("fee_label");
                    long pay = rs.getLong("pay_cent");
                    long collect = rs.getLong("collect_cent");
                    List<String> parts = new ArrayList<>();
                    if (pay > 0) {
                        parts.add("补 " + RetroText.money(pay));
                    }
                    if (collect > 0) {
                        parts.add("退 " + RetroText.money(collect));
                    }
                    return new DailyCloseRetroAdjustment(rs.getString("id"), fee, rs.getDate("retro_from").toLocalDate(),
                            rs.getDate("retro_to").toLocalDate(), rs.getInt("doc_count"), pay, collect, rs.getString("status"),
                            rs.getTimestamp("executed_at").toInstant(), (fee == null ? "" : fee.replace("费率", "")) + "追溯 "
                                    + rs.getInt("doc_count") + " 笔 " + String.join("、", parts));
                }, types, close.scopeId(), java.sql.Date.valueOf(close.businessDate()));
    }
}
