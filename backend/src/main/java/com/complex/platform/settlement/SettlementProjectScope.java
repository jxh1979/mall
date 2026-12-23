package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import java.time.LocalDate;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DD 段第 458 条 458-R1、458-R2：通票结算审阅（结算流水、月度结算单头、结算单审阅明细）与开票清单（列表、汇总、导出、可编辑版重取）的项目范围。
 *
 * <p>依据：PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总。」
 * 「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」；PGM:682「外部审计/监管只能查看划定的范围与时间段」；
 * PGM:744「前端隐藏只是辅助，后端接口必须独立校验。」；第十八批裁决 71（最高权限看全部）；第 370 条 370-R1（不归属项目的数据只对能看全部启用综合体的账号出现）；
 * 第十八批裁决 102（全平台单与其开票条目按出单那刻判）；PGM:448「全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看」。
 *
 * <p>口径：平台管理员与最高权限不收窄；其余账号（项目员工、内部稽核、外部审计；商户账号与外部人员由 projectReach 定为只到本人项目）只看按入口权限码
 * 可触及综合体的记录；综合体为空的平台单（生产月结只出平台单）与其生成的开票条目按出单那刻启用的综合体判：出单那刻已启用（status 为 active 且建立时刻不晚于出单那刻）的
 * 综合体都在可触及范围内才出现——开第二个综合体之前出的单原综合体照看，之后出的只给能看全部项目的账号；其余综合体为空的行（平台级核销流水、非结算单来源的开票条目）
 * 仍只在启用中的综合体都在可触及范围内时出现；没有项目归属的账号由 projectReach 抛 403 PROJECT_SCOPE_REQUIRED。
 * SQL 里的项目集合参数名固定为 project_scope。
 */
@Component
class SettlementProjectScope {

    private final AuthorizationService authorizationService;
    private final NamedParameterJdbcTemplate jdbc;

    SettlementProjectScope(AuthorizationService authorizationService, NamedParameterJdbcTemplate jdbc) {
        this.authorizationService = authorizationService;
        this.jdbc = jdbc;
    }

    /** 查看类清单的项目集合：null＝不收窄（平台管理员、最高权限）；否则为可触及的综合体（可能为空）。 */
    Set<String> readProjects(String permissionCode) {
        AuthorizationService.ProjectReach reach = authorizationService.projectReach(authorizationService.currentActor(), permissionCode);
        return reach.platformAdmin() ? null : reach.organizationIds();
    }

    /**
     * column 所指综合体可见的条件；projects 非 null。综合体为空的行：issuedAt 为 null 时按启用中的综合体判（都在可触及范围内才可见）；否则按出单那刻
     * 启用的综合体判（458-R3，第十八批裁决 102）——status 为 active 且建立时刻不晚于出单那刻的综合体都在可触及范围内才可见，同一时刻建的算已开。
     * issuedAt 是这一行出单那刻的 SQL 表达式，必须带表名或别名，否则在 projects 子查询里会被解析成 pj.created_at，条件悄悄退回成「查询那刻」。
     */
    static String visible(String column, String issuedAt, Set<String> projects) {
        return projects.isEmpty() ? "FALSE"
                : "(" + column + " IN (:project_scope) OR (" + column + " IS NULL AND NOT EXISTS (SELECT 1 FROM projects pj WHERE pj.status = 'active'"
                + (issuedAt == null ? "" : " AND pj.created_at <= " + issuedAt) + " AND pj.id NOT IN (:project_scope))))";
    }

    /** 拼在 WHERE 之后的收窄条件；projects 为 null 时不收窄；综合体为空的行按启用中的综合体判。 */
    static String and(String column, Set<String> projects) {
        return and(column, null, projects);
    }

    /** 同上，综合体为空的行按出单那刻 issuedAt 启用的综合体判（458-R3）。 */
    static String and(String column, String issuedAt, Set<String> projects) {
        return projects == null ? "" : " AND " + visible(column, issuedAt, projects);
    }

    /**
     * 结算单审阅明细按编号直取前的项目闸（PGM:744）；查不到单交服务层照旧 404 SETTLEMENT_BILL_NOT_FOUND。第 579 条（第十八批裁决 77）：划了时段的外审
     * 再核账期整段落在时段内（同单头清单 andPeriod），否则 403 OUT_OF_AUDIT_DATA_WINDOW。
     */
    void requireBill(String billId, Set<String> projects) {
        if (projects == null) {
            return;
        }
        jdbc.query("SELECT " + visible("project_id", "settlement_bills.created_at", projects) + ", period_start, period_end FROM settlement_bills"
                + " WHERE id = :id", new MapSqlParameterSource("id", billId).addValue("project_scope", projects), rs -> {
            if (!rs.getBoolean(1)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权查看其他综合体的结算单");
            }
            AuditDataWindow.requireCovers(rs.getObject(2, LocalDate.class));
            AuditDataWindow.requireCovers(rs.getObject(3, LocalDate.class));
        });
    }
}
