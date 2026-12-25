package com.complex.platform.ticketing;

// 文件版本：V0.03

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DD 段第 456 条 456-R1：票务订单、已发放权益、核销记录三个后台清单的项目范围；第 878 条加票实例、门票转赠两个清单。
 *
 * <p>依据：PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总。」
 * 「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」；PGM:682「外部审计/监管只能查看划定的范围与时间段」；
 * 第十八批裁决 71（最高权限看全部）。
 *
 * <p>口径（同页退款单台账与安全事件台账，第 4 条）：商户账号（含派驻期内）已由调用方按本商户筛过，不再收窄；平台管理员与最高权限不限；
 * 其余账号只留按入口权限码可触及综合体的记录——订单按订单所属综合体，已发放权益与核销记录按所属订单的综合体（同 TicketVerificationService.requestProjectId）；
 * 订单没有综合体的不列；没有项目归属的账号由 projectReach 抛 403 PROJECT_SCOPE_REQUIRED。
 */
@Component
class TicketListProjectScope {

    private final AuthorizationService authorizationService;
    private final NamedParameterJdbcTemplate jdbc;

    TicketListProjectScope(AuthorizationService authorizationService, NamedParameterJdbcTemplate jdbc) {
        this.authorizationService = authorizationService;
        this.jdbc = jdbc;
    }

    List<TicketOrderRecord> orders(List<TicketOrderRecord> rows) {
        AuthorizationService.ProjectReach reach = reach("ticket.order.read");
        return reach == null ? rows : rows.stream().filter(order -> reach.covers(order.projectId())).toList();
    }

    List<IssuedEntitlementRecord> entitlements(List<IssuedEntitlementRecord> rows) {
        return keep(rows, IssuedEntitlementRecord::orderId, reach("ticket.verify.view"),
                "SELECT id FROM ticket_orders WHERE project_id IN (:projects)");
    }

    List<VerificationRecord> verifications(List<VerificationRecord> rows) {
        return keep(rows, VerificationRecord::entitlementId, reach("verification.view"),
                "SELECT e.id FROM issued_entitlements e JOIN ticket_orders o ON o.id = e.order_id WHERE o.project_id IN (:projects)");
    }

    List<TicketInstanceRecord> instances(List<TicketInstanceRecord> rows) {
        return ofOrders(rows, TicketInstanceRecord::id, "ticket.verify.view");
    }

    List<TicketTransferResponse> transfers(List<TicketTransferResponse> rows) {
        return ofOrders(rows, TicketTransferResponse::parentTicketId, "ticket.transfer.read");
    }

    /**
     * 第 1339 条 1339-R1：冲正入口按内部编号找原核销记录，没有再按核销号找（检票屏幕只显示核销号），返回内部编号。
     * 商户账号只到本商户，其余只到按冲正权限码可触及的综合体（PGM:659；PGM:528 红线④「看不到别的商户和别的项目的数据」）。
     */
    String verificationToReverse(String idOrNumber) {
        Map<String, Object> found = jdbc.queryForList("""
                SELECT v.id, v.merchant_id, o.project_id
                  FROM ticket_verifications v
                  LEFT JOIN issued_entitlements e ON e.id = v.entitlement_id
                  LEFT JOIN ticket_orders o ON o.id = e.order_id
                 WHERE v.id = :ref OR v.verification_no = :ref
                 ORDER BY (v.id = :ref) DESC
                 LIMIT 1
                """, Map.of("ref", idOrNumber)).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("VERIFICATION_NOT_FOUND", "核销记录不存在或已被删除"));
        Optional<String> merchant = authorizationService.currentMerchantIdQuietly();
        if (merchant.isPresent() && !merchant.get().equals(found.get("merchant_id"))) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的权益");
        }
        AuthorizationService.ProjectReach reach = reach("ticket.verify.reverse");
        if (reach != null && !reach.covers((String) found.get("project_id"))) {
            throw ApiException.forbidden("FORBIDDEN", "无权冲正该综合体的核销");
        }
        return (String) found.get("id");
    }

    /** 第 878 条：票实例与转赠行上没有商户，商户账号也在这里按所属订单筛（同订单清单：受理商户或单店票所属酒吧）。 */
    private <T> List<T> ofOrders(List<T> rows, Function<T, String> ticketId, String code) {
        String tickets = "SELECT t.id FROM ticket_instances t JOIN ticket_orders o ON o.id = t.order_id WHERE ";
        Optional<String> merchant = authorizationService.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            Set<String> own = new HashSet<>(jdbc.queryForList(tickets + "o.merchant_id = :merchant OR o.bar_id = :merchant",
                    Map.of("merchant", merchant.get()), String.class));
            return rows.stream().filter(row -> own.contains(ticketId.apply(row))).toList();
        }
        return keep(rows, ticketId, reach(code), tickets + "o.project_id IN (:projects)");
    }

    /** null＝不收窄（商户账号、平台管理员、最高权限）。 */
    private AuthorizationService.ProjectReach reach(String code) {
        if (authorizationService.currentMerchantIdQuietly().isPresent()) {
            return null;
        }
        AuthorizationService.ProjectReach reach = authorizationService.projectReach(authorizationService.currentActor(), code);
        return reach.platformAdmin() ? null : reach;
    }

    // ponytail: 一次取齐可见综合体下的全部编号后在内存里筛；量大了再把项目条件下推到各清单的 SQL。
    private <T> List<T> keep(List<T> rows, Function<T, String> key, AuthorizationService.ProjectReach reach, String visibleIdsSql) {
        if (reach == null) {
            return rows;
        }
        Set<String> projects = reach.organizationIds();
        if (projects.isEmpty()) {
            return List.of(); // IN 空集合会展开成 IN () 报语法错
        }
        Set<String> visible = new HashSet<>(jdbc.queryForList(visibleIdsSql, Map.of("projects", projects), String.class));
        return rows.stream().filter(row -> visible.contains(key.apply(row))).toList();
    }
}
