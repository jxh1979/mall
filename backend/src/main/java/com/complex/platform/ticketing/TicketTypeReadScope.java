package com.complex.platform.ticketing;

// 文件版本：V0.01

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
 * 第十八批 DL 段第 614 条 614-R1：商户账号的票务读范围。
 *
 * <p>依据：2026-12-01 改-4（全表 365 号）操作员答「按建议」——「商户账号只能读本店的票种与价格；别家单店票、草稿一律不显示」；BSM:707「④看不到别的商户和
 * 别的项目的数据」；ENUM:52 通票分账规则对参与酒吧主理人可见；DEC-R4-2026-08-04-65「仅其他酒吧分得的具体金额不开放」。
 *
 * <p>口径：商户账号（currentMerchantIdQuietly 非空，含派驻期内取派驻酒吧）的可见集合＝本店的单一酒吧门票（状态不限）＋含本店提供权益的非草稿通票
 * （提供方取 COALESCE(merchant_id, exclusive_merchant_id)，同 TicketConcessionApplicationService.claim）。权益模板只留本店提供的与两者都为空的旧模板
 * （V075 发放回退到出票方商户）。平台管理员（D-032）、最高权限与没有商户号的账号不收窄。
 */
@Component
class TicketTypeReadScope {

    private static final String VISIBLE = """
            SELECT id FROM ticket_types WHERE bar_id = :m
            UNION
            SELECT b.ticket_type_id FROM ticket_type_entitlements b
              JOIN entitlement_templates et ON et.id = b.entitlement_template_id
              JOIN ticket_types t ON t.id = b.ticket_type_id
             WHERE COALESCE(et.merchant_id, et.exclusive_merchant_id) = :m AND t.bar_id IS NULL AND t.status <> 'draft'
            """;

    private final AuthorizationService auth;
    private final NamedParameterJdbcTemplate jdbc;

    TicketTypeReadScope(AuthorizationService auth, NamedParameterJdbcTemplate jdbc) {
        this.auth = auth;
        this.jdbc = jdbc;
    }

    /** 票种、派生价、动态价清单：商户账号只留可见集合内的票。 */
    <T> List<T> byTicketType(List<T> rows, Function<T, String> ticketTypeId) {
        Optional<Set<String>> visible = visible();
        return visible.isEmpty() ? rows : rows.stream().filter(row -> visible.get().contains(ticketTypeId.apply(row))).toList();
    }

    /** 权益模板清单：商户账号只留本店提供的与没有提供方的。 */
    List<EntitlementTemplateRecord> templates(List<EntitlementTemplateRecord> rows) {
        Optional<String> own = auth.currentMerchantIdQuietly();
        if (own.isEmpty()) {
            return rows;
        }
        return rows.stream().filter(template -> {
            String provider = template.merchantId() != null ? template.merchantId() : template.exclusiveMerchantId();
            return provider == null || provider.equals(own.get());
        }).toList();
    }

    /** 单票详情与价格试算：商户账号查可见集合以外的票（含不存在的编号）一律 403；编号为空交原校验。 */
    void requireVisible(String ticketTypeId) {
        if (ticketTypeId == null) {
            return;
        }
        Optional<Set<String>> visible = visible();
        if (visible.isPresent() && !visible.get().contains(ticketTypeId)) {
            throw ApiException.forbidden(TicketTypeWriteScope.SCOPE_FORBIDDEN, "商户账号只能查看本店的门票和含本店权益的通票");
        }
    }

    /** 空＝不收窄。 */
    private Optional<Set<String>> visible() {
        return auth.currentMerchantIdQuietly()
                .map(merchant -> new HashSet<>(jdbc.queryForList(VISIBLE, Map.of("m", merchant), String.class)));
    }
}
