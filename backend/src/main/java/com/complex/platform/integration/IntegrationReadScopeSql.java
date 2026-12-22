package com.complex.platform.integration;

// 文件版本：V0.01

import com.complex.platform.evidence.AuditEventService.ReadScope;
import com.complex.platform.evidence.JdbcAuditEventRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/**
 * 第 685 条（PGM:659「所有业务数据默认按项目隔离」）：第三方对接各清单的读范围，接在各清单的 WHERE 之后。最高权限与平台管理员不收窄；商户账号只看本商户的；
 * 其余按可触及的综合体，归不到综合体的只给能触及全部启用综合体的账号（同第 370 条 370-R1）。
 */
final class IntegrationReadScopeSql {

    /** 回流单 s 的综合体，依次取商户、内容里的本地票单、所退原单。各按唯一键取一行，不连表：回流单唯一键是四项，按三项连会一行变多行。 */
    private static final String SYNC_PROJECT = """
            COALESCE((SELECT project_id FROM merchants WHERE id = s.merchant_id),
                     (SELECT project_id FROM ticket_orders WHERE id = s.provider_payload_json->>'local_ticket_order_id'),
                     (SELECT COALESCE(m.project_id, t.project_id)
                        FROM integration_order_syncs o
                        LEFT JOIN merchants m ON m.id = o.merchant_id
                        LEFT JOIN ticket_orders t ON t.id = o.provider_payload_json->>'local_ticket_order_id'
                       WHERE o.provider_code = s.provider_code AND o.business_type = s.business_type AND o.sync_type = 'order'
                         AND o.external_business_id = s.original_external_business_id))""";

    /** 任务、差异 r 跟着同渠道、同业务类型、同外部单号的回流单走；同号的下单、退款、核销回流是同一单，综合体相同，取 max 只为得一行。 */
    private static final String SAME_ORDER = " FROM integration_order_syncs s WHERE s.provider_code = r.provider_code"
            + " AND s.business_type = r.business_type AND s.external_business_id = r.external_business_id";
    private static final String ORDER_PROJECT = "(SELECT max(" + SYNC_PROJECT + ")" + SAME_ORDER + ")";
    private static final String ORDER_OF_MERCHANT = "EXISTS (SELECT 1" + SAME_ORDER + " AND s.merchant_id = :merchant_scope)";

    private IntegrationReadScopeSql() {
    }

    static String orderSyncs(ReadScope scope) {
        return and(scope, "s.merchant_id = :merchant_scope", SYNC_PROJECT);
    }

    static String tasks(ReadScope scope) {
        return and(scope, ORDER_OF_MERCHANT, ORDER_PROJECT);
    }

    /** 停车差异没有回流单，综合体写在内容里（ParkingVendorService.difference；人工登记不收 parking）。 */
    static String differences(ReadScope scope) {
        return and(scope, ORDER_OF_MERCHANT, "COALESCE(" + ORDER_PROJECT
                + ", CASE WHEN r.business_type = 'parking' THEN r.provider_payload_json->>'project_id' END)");
    }

    /** 停车按综合体一批，随本批差异取；其余批次跨综合体，归不到。 */
    static String batches(ReadScope scope) {
        return and(scope, "FALSE", "(SELECT max(d.provider_payload_json->>'project_id') FROM integration_reconciliation_differences d"
                + " WHERE d.batch_id = r.id AND d.business_type = 'parking')");
    }

    /** 读取台账、视频锚点：没有归属信息。 */
    static String unattributed(ReadScope scope) {
        return and(scope, "FALSE", "NULL");
    }

    static MapSqlParameterSource params(ReadScope scope) {
        return new MapSqlParameterSource("merchant_scope", scope.merchantId()).addValue("project_scope", scope.projectIds());
    }

    private static String and(ReadScope scope, String ofMerchant, String project) {
        if (scope.merchantId() != null) {
            return " AND " + ofMerchant;
        }
        if (scope.projectIds() == null) {
            return "";
        }
        // 归不到综合体时 IN 得空值，改看是否触及全部启用综合体。
        return scope.projectIds().isEmpty() ? " AND FALSE" : " AND COALESCE(" + project + " IN (:project_scope), "
                + JdbcAuditEventRepository.ALL_ACTIVE_PROJECTS_IN_SCOPE + ")";
    }
}
