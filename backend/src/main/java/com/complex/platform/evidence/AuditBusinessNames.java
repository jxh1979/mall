package com.complex.platform.evidence;

// 文件版本：V0.03

import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import com.complex.platform.settlement.PassPoolOverflowSummary;
import com.complex.platform.settlement.RetroText;
import java.sql.Date;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 EQ 段第 544 条 544-R1（已-15「改成店名、人名、单号、百分比」；裁决 98 推出「单据写单号，人写人名，店写店名，配置项写名称；原编号括在后面，
 * 便于回系统反查」）：操作留痕的业务对象显示文字，页面与导出共用，只读。
 *
 * <p>没登记的类型照写原编号。客人及其储值、积分、订台、存酒等对象不取名（PGM:686「客人的姓名与手机号默认脱敏」）；券码、转赠领取码、权益会话码能当凭证用，
 * 绝不取出来写；内部结算价、送酒预扣额属敏感经营数据（PGM:686），不写金额。</p>
 */
@Repository
public class AuditBusinessNames {

    /** 占位编号和参数键，不查库。 */
    private static final Map<String, String> PLACEHOLDERS = Map.of("global", "全局", "__global__", "全局", "__DEFAULT__", "全平台默认",
            "all", "全部", "list", "全部", "default", "默认", "new", "新建", "unknown", "未知",
            "platform_admin_limit", "平台管理员人数上限");

    /** 以综合体、商户、公司、经销商、游乐项目、合作机构为编号的配置和档案，不分业务类型。 */
    private static final String MASTERS = """
            SELECT id AS code, name FROM projects WHERE id IN (:ids)
            UNION ALL SELECT id, merchant_name FROM merchants WHERE id IN (:ids)
            UNION ALL SELECT id, entity_name FROM business_entities WHERE id IN (:ids)
            UNION ALL SELECT id, dealer_name FROM dealers WHERE id IN (:ids)
            UNION ALL SELECT id, project_name FROM amusement_projects WHERE id IN (:ids)
            UNION ALL SELECT id, org_name FROM external_partner_orgs WHERE id IN (:ids)
            """;

    /** 业务类型 → 取名的「表.名字列」，键不是 id 的写「表.名字列@键」。 */
    static final Map<String, String> COLUMNS = Map.ofEntries(
            Map.entry("amusement_device", "amusement_devices.name"),
            Map.entry("amusement_incident", "amusement_incidents.title"),
            Map.entry("amusement_safety_notice", "amusement_safety_notices.title"),
            Map.entry("amusement_safety_template", "amusement_safety_templates.template_name"),
            Map.entry("approval_line", "approval_lines.line_name@line_code"),
            Map.entry("ar_ap_item", "ar_ap_items.item_no"),
            Map.entry("bar_bill", "bar_bills.bill_no"),
            Map.entry("bar_combo", "bar_combos.combo_name"),
            Map.entry("bar_order_item", "bar_order_items.product_name"),
            Map.entry("bar_product", "bar_products.product_name"),
            Map.entry("bar_product_category", "bar_product_categories.category_name"),
            Map.entry("bar_table", "bar_tables.table_name"),
            Map.entry("bar_void_reason_code", "bar_void_reason_codes.label_zh@code"),
            Map.entry("birthday_rule", "customer_birthday_rules.rule_name"),
            Map.entry("compliance_expiry_item", "compliance_expiry_items.item_name"),
            Map.entry("contract_approval_flow", "contract_approval_flows.name"),
            Map.entry("contract_key_date", "contract_key_dates.title"),
            Map.entry("customer_birthday_rule", "customer_birthday_rules.rule_name"),
            Map.entry("customer_member_level", "customer_member_levels.level_name"),
            Map.entry("dealer_contract", "dealer_contracts.contract_no"),
            Map.entry("dealer_invoice", "dealer_invoices.invoice_no"),
            Map.entry("dealer_order", "dealer_orders.order_no"),
            Map.entry("dealer_return", "dealer_returns.return_no"),
            Map.entry("dividend_statement", "dividend_statements.period_label"),
            Map.entry("employee_notice", "employee_notices.title"),
            Map.entry("energy_meter", "energy_meters.name"),
            Map.entry("entitlement_template", "entitlement_templates.name"),
            Map.entry("facility_equipment", "facility_equipment.name"),
            Map.entry("facility_inspection", "facility_inspection_tasks.title"),
            Map.entry("facility_inspection_task", "facility_inspection_tasks.title"),
            Map.entry("facility_inspection_template", "facility_inspection_templates.name"),
            Map.entry("facility_work_order", "facility_work_orders.code"),
            Map.entry("finance_reconciliation_batch", "finance_reconciliation_batches.batch_no"),
            Map.entry("floor_plan", "mall_floor_plans.plan_name"),
            Map.entry("floor_plan_shape", "floor_plan_shapes.label"),
            Map.entry("inventory_item", "inventory_items.item_name"),
            Map.entry("inventory_purchase_request", "inventory_purchase_requests.request_no"),
            Map.entry("inventory_stock_batch", "inventory_stock_batches.batch_no"),
            Map.entry("inventory_supplier", "inventory_suppliers.supplier_name"),
            Map.entry("inventory_trace_code", "inventory_trace_codes.trace_code"),
            Map.entry("invoice_subject_rule", "invoice_subject_rules.invoice_item_name"),
            Map.entry("leasing_brand", "leasing_brands.brand_name"),
            Map.entry("mdm_app_whitelist", "mdm_app_whitelist.app_label"),
            Map.entry("member_level", "customer_member_levels.level_name"),
            Map.entry("merchant_bill", "merchant_bills.bill_no"),
            Map.entry("merchant_service_work_order", "merchant_service_work_orders.title"),
            Map.entry("merchant_work_order", "merchant_service_work_orders.title"),
            Map.entry("notification_windows", "notification_windows.description@window_key"),
            Map.entry("partner_voucher_config", "entitlement_templates.name"),
            Map.entry("permission_template", "permission_templates.template_name"),
            Map.entry("production_readiness_item", "production_readiness_items.item_name"),
            Map.entry("role", "roles.role_name"),
            Map.entry("service_catalog_item", "service_catalog_items.name"),
            Map.entry("settlement_invoice_item", "settlement_invoice_items.invoice_no"),
            Map.entry("space", "spaces.space_name"),
            Map.entry("space_expiry_color_rule", "space_expiry_color_rules.category_name"),
            Map.entry("space_type", "space_type_dictionary.type_name"),
            Map.entry("stocktake", "stocktake.stocktake_no"),
            Map.entry("supplier_qualification", "supplier_qualifications.qualification_no"),
            Map.entry("supply_contract", "supply_contracts.contract_no"),
            Map.entry("supply_entity", "supply_entities.name"),
            Map.entry("terminal_device", "terminal_devices.device_code"),
            Map.entry("terminal_kiosk_config", "terminal_devices.device_code"),
            Map.entry("terminal_kiosk_heartbeat", "terminal_devices.device_code"),
            Map.entry("ticket_dynamic_pricing_rule", "ticket_dynamic_pricing_rules.rule_name"),
            Map.entry("ticket_order", "ticket_orders.order_no"),
            Map.entry("ticket_type", "ticket_types.ticket_name"),
            Map.entry("ticket_verification", "ticket_verifications.verification_no"),
            Map.entry("turnover_rent_rule", "turnover_rent_rules.rule_name"),
            Map.entry("turnover_rent_rules", "turnover_rent_rules.rule_name"),
            Map.entry("warehouse", "warehouses.name"));

    /** 写「姓名（账号）」的两种：员工档案（编号是档案编号）、账号角色（编号是「账号:角色编号」，后面带角色名）。 */
    private static final Map<String, String> STAFF = Map.of(
            "staff_profile", "SELECT id AS code, user_id, '' AS tail FROM staff_profiles WHERE id IN (:ids)",
            "user_role", "SELECT x AS code, split_part(x, ':', 1) AS user_id, ' ' || r.role_name AS tail FROM unnest(ARRAY[:ids]) AS x"
                    + " JOIN roles r ON r.id = split_part(x, ':', 2)");

    /** 没有自己名称的费率与规则版本 → 版本表；结算配置的留痕里业务类型有配置类型、表名两种写法，都认。 */
    static final Map<String, String> VERSIONS = new HashMap<>(Map.of(
            "attribution_rule", "merchant_revenue_attribution_rules",
            "merchant_revenue_attribution_rules", "merchant_revenue_attribution_rules",
            "entity_tax_rate", "settlement_tax_configs",
            "dividend_tax_rate", "dividend_tax_rate_versions",
            "internal_pay_day_rule", "internal_pay_day_rules",
            "bar_payroll_rule", "bar_payroll_rules",
            "payroll_tax_version", "payroll_tax_versions",
            "payroll_tax_brackets", "payroll_tax_brackets"));

    static {
        for (SingleRowConfig config : SingleRowConfig.values()) {
            VERSIONS.put(config.configType(), config.table());
            VERSIONS.put(config.table(), config.table());
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditDisplayNames displayNames;

    AuditBusinessNames(NamedParameterJdbcTemplate jdbc, AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.displayNames = displayNames;
    }

    /**
     * 留痕编号 → 业务对象整段显示文字：「名字（原编号）」「姓名（账号）」或占位编号的中文。没有业务编号、没登记、取不到名字或名字就是编号的不在表里，
     * 调用处照写原编号。
     */
    Map<UUID, String> names(Collection<AuditEvent> events) {
        Map<String, Set<String>> idsByType = events.stream()
                .filter(event -> event.businessId() != null && !PLACEHOLDERS.containsKey(event.businessId()))
                .collect(Collectors.groupingBy(event -> Objects.toString(event.businessType(), ""),
                        Collectors.mapping(AuditEvent::businessId, Collectors.toSet())));
        Set<String> ids = idsByType.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
        Map<String, String> common = ids.isEmpty() ? new HashMap<>() : withCode(query(MASTERS, ids));
        withCode(displayNames.staffNames(ids)).forEach(common::putIfAbsent);
        Map<String, Map<String, String>> byType = new HashMap<>();
        idsByType.forEach((type, typeIds) -> byType.put(type, ofType(type, typeIds)));
        Map<UUID, String> texts = new HashMap<>();
        for (AuditEvent event : events) {
            String id = event.businessId();
            String text = id == null ? null : PLACEHOLDERS.containsKey(id) ? PLACEHOLDERS.get(id)
                    : common.containsKey(id) ? common.get(id) : byType.get(Objects.toString(event.businessType(), "")).get(id);
            if (text != null) {
                texts.put(event.id(), text);
            }
        }
        return texts;
    }

    private Map<String, String> ofType(String type, Set<String> ids) {
        if (STAFF.containsKey(type)) {
            return staffTexts(STAFF.get(type), ids);
        }
        String sql = nameSql(type);
        if (sql != null) {
            return withCode(query(sql, ids));
        }
        return VERSIONS.containsKey(type) ? withCode(versionTexts(VERSIONS.get(type), ids)) : Map.of();
    }

    /** 有名字的业务类型的取名 SQL（只拼本类常量），没有的为 null。 */
    private static String nameSql(String type) {
        return switch (type) {
            case "ticket_type_rule_version" -> "SELECT v.id AS code, t.ticket_name || ' 第 ' || v.version_no || ' 版' AS name"
                    + " FROM ticket_type_rule_versions v JOIN ticket_types t ON t.id = v.ticket_type_id WHERE v.id IN (:ids)";
            case "merchant_rate", "ticket_distribution_merchant_rates" -> "SELECT r.id AS code, m.merchant_name AS name"
                    + " FROM ticket_distribution_merchant_rates r JOIN merchants m ON m.id = r.merchant_id WHERE r.id IN (:ids)";
            // 留痕里既有版本行编号也有条目编号；同一条目有多个版本的取最近改的条目名。
            case "internal_price_item", "internal_price_catalog" -> "SELECT code, name FROM (SELECT id AS code, item_name AS name, updated_at"
                    + " FROM internal_price_catalog WHERE id IN (:ids) UNION ALL SELECT item_code, item_name, updated_at"
                    + " FROM internal_price_catalog WHERE item_code IN (:ids)) p ORDER BY updated_at";
            default -> {
                if (!COLUMNS.containsKey(type)) {
                    yield null;
                }
                String[] parts = COLUMNS.get(type).split("[.@]");
                String key = parts.length > 2 ? parts[2] : "id";
                yield "SELECT " + key + " AS code, " + parts[1] + " AS name FROM " + parts[0] + " WHERE " + key + " IN (:ids)";
            }
        };
    }

    private Map<String, String> staffTexts(String sql, Set<String> ids) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, new MapSqlParameterSource("ids", ids));
        Map<String, String> staff = withCode(displayNames.staffNames(rows.stream().map(row -> (String) row.get("user_id")).filter(Objects::nonNull)
                .toList()));
        Map<String, String> texts = new HashMap<>();
        rows.stream().filter(row -> staff.containsKey(row.get("user_id")))
                .forEach(row -> texts.put((String) row.get("code"), staff.get(row.get("user_id")) + row.get("tail")));
        return texts;
    }

    /** 「数值，X 年 X 月 X 日起生效」；没有生效日的只写数值，没有数值（含不许写金额的）的只写生效日，两样都没有的不放。 */
    private Map<String, String> versionTexts(String table, Set<String> ids) {
        Map<String, String> texts = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM " + table + " WHERE id IN (:ids)", new MapSqlParameterSource("ids", ids))) {
            String value = switch (table) {
                case "channel_fee_configs" -> PassPoolOverflowSummary.channelValue(row);
                case "comprehensive_service_fee_configs" -> PassPoolOverflowSummary.serviceFeeValue(row);
                case "bar_commission_rate_configs" -> percent(row, "rate_bp");
                case "dividend_tax_rate_versions" -> percent(row, "rate_bps");
                case "settlement_tax_configs" -> Boolean.TRUE.equals(row.get("applicable")) ? percent(row, "rate_bps") : "没有这笔费用";
                case "merchant_revenue_attribution_rules" -> switch ((String) row.get("attribution_mode")) {
                    case "gross" -> "全额计入";
                    case "exclude" -> "不计入";
                    default -> percent(row, "share_bps");
                };
                default -> null;
            };
            String from = row.get("effective_from") instanceof Date day ? RetroText.date(day.toLocalDate()) + "起生效" : null;
            texts.put((String) row.get("id"), value == null ? from : from == null ? value : value + "，" + from);
        }
        return texts;
    }

    private static String percent(Map<String, Object> row, String column) {
        return RetroText.bps(((Number) row.get(column)).longValue());
    }

    private Map<String, String> query(String sql, Set<String> ids) {
        Map<String, String> names = new HashMap<>();
        jdbc.query(sql, new MapSqlParameterSource("ids", ids), (RowCallbackHandler) rs -> names.put(rs.getString("code"), rs.getString("name")));
        return names;
    }

    /** 编号 → 「名字（编号）」；名字为空或就是编号的去掉。 */
    private static Map<String, String> withCode(Map<String, String> names) {
        names.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue().isBlank() || entry.getValue().equals(entry.getKey()));
        names.replaceAll((code, name) -> name + "（" + code + "）");
        return names;
    }
}
