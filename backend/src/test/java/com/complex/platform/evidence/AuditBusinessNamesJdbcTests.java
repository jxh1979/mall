package com.complex.platform.evidence;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.crypto.PiiCipher;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EQ 段第 544 条 544-R1（已-15「改成店名、人名、单号、百分比」；裁决 98 推出「配置项写名称；原编号括在后面，便于回系统反查」；PGM:686 客人姓名、
 * 内部结算价不写）：操作留痕业务对象的显示文字，真库逐类核。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class AuditBusinessNamesJdbcTests {

    @Autowired private AuditBusinessNames names;
    @Autowired private AuditLabels labels;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher piiCipher;

    private final String s = String.valueOf(System.nanoTime());

    /** 标签字典里的每种业务类型与每种版本表都真查一次：取名用的表、列、键不存在或类型不对就报 SQL 错；取名表里的业务类型都在字典里（防写错）。 */
    @Test
    void everyNameSourceExistsInTheRealSchema() {
        Set<String> types = labels.list("business_types").stream().map(AuditLabels.AuditLabel::code).collect(Collectors.toCollection(TreeSet::new));
        assertThat(types).containsAll(AuditBusinessNames.COLUMNS.keySet());
        types.addAll(AuditBusinessNames.VERSIONS.keySet());
        SoftAssertions softly = new SoftAssertions();
        for (String type : types) {
            softly.assertThatCode(() -> assertThat(text(type, "查不到的编号:查不到的角色")).isNull()).as(type).doesNotThrowAnyException();
        }
        softly.assertAll();
    }

    /** 费率与规则版本写实际生效的内容加生效日：按每张固定额的不写成 0%，不计入的不写成 100%，不收的税写「没有这笔费用」。 */
    @Test
    @Transactional
    void ratesAndRulesReadAsTheyTakeEffect() {
        String merchant = merchant();
        String fee = "cfc_abn_" + s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_layer, fee_bps, fixed_amount_cent, effective_from, status, is_draft)"
                + " VALUES (?, ?, 'meituan', 'sales', 0, 350, DATE '2026-05-01', 'active', TRUE)", fee, project());
        assertThat(text("channel_fee", fee)).isEqualTo("每张 3.50 元，2026 年 5 月 1 日起生效（" + fee + "）");
        assertThat(text("channel_fee_configs", fee)).isEqualTo(text("channel_fee", fee));

        String rule = "mrar_abn_" + s;
        jdbc.update("INSERT INTO merchant_revenue_attribution_rules (id, rule_scope, merchant_id, revenue_source, attribution_mode)"
                + " VALUES (?, 'merchant', ?, 'bar', 'exclude')", rule, merchant);
        assertThat(text("attribution_rule", rule)).isEqualTo("不计入（" + rule + "）");

        String tax = "stc_abn_" + s;
        jdbc.update("INSERT INTO settlement_tax_configs (id, business_entity_id, income_type, tax_type, applicable, rate_bps, rounding_mode,"
                + " effective_from) VALUES (?, ?, 'ticket', 'cultural_fee', FALSE, 300, 'HALF_UP', DATE '2026-05-01')", tax, "be_abn_" + s);
        assertThat(text("entity_tax_rate", tax)).isEqualTo("没有这笔费用，2026 年 5 月 1 日起生效（" + tax + "）");
    }

    /** 内部结算价按版本行编号、按条目编号都取条目名，不写价格（PGM:686）。 */
    @Test
    @Transactional
    void internalPriceItemReadsAsItemNameWithoutPrice() {
        String id = "ipc_abn_" + s;
        String code = "ipi_abn_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent) VALUES (?, ?, ?, 'drink', '结算威士忌', 7654300)",
                id, code, merchant());
        assertThat(text("internal_price_item", id)).isEqualTo("结算威士忌（" + id + "）");
        assertThat(text("internal_price_catalog", code)).isEqualTo("结算威士忌（" + code + "）");
    }

    /** 1103-R5（PGM:287 界面全中文）：改平台管理员人数上限的留痕以参数键为业务编号，写中文名。 */
    @Test
    void platformAdminLimitReadsInChinese() {
        assertThat(text("staff_policy", "platform_admin_limit")).isEqualTo("平台管理员人数上限");
    }

    /** 空间写空间名：新建、修改空间的留痕以空间编号为业务编号。 */
    @Test
    @Transactional
    void spaceReadsAsItsName() {
        String space = "sp_abn_" + s;
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '一层北区铺位', 'shop', 'active', now(), now())", space, project());
        assertThat(text("space", space)).isEqualTo("一层北区铺位（" + space + "）");
    }

    /** 结算开票明细与经销商发票一样写发票号；还没登记开票的没有号，照写原编号。 */
    @Test
    @Transactional
    void settlementInvoiceItemReadsAsInvoiceNo() {
        String item = "sii_abn_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status)"
                + " VALUES (?, ?, DATE '2026-05-01', DATE '2026-05-31', 'confirmed')", "stb_abn_" + s, project());
        jdbc.update("INSERT INTO settlement_invoice_items (id, bill_id, project_id, period_start, period_end, income_type, invoice_item_name,"
                + " amount_cent, status) VALUES (?, ?, ?, DATE '2026-05-01', DATE '2026-05-31', 'ticket', '综合体验服务费', 10000, 'pending')",
                item, "stb_abn_" + s, project());
        assertThat(text("settlement_invoice_item", item)).isNull();
        jdbc.update("UPDATE settlement_invoice_items SET status = 'issued', invoice_no = '26442000000012345678' WHERE id = ?", item);
        assertThat(text("settlement_invoice_item", item)).isEqualTo("26442000000012345678（" + item + "）");
    }

    /** 员工档案、账号角色写「姓名（账号）」；权益会话这类带领取码的对象取不到名字，照写原编号。 */
    @Test
    @Transactional
    void staffReadAsNameWithAccountAndClaimCodesNeverAppear() {
        String user = "usr_abn_" + s;
        String role = "role_abn_" + s;
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'approved', 'active', now(), now())", "sp_abn_" + s, project(), user, piiCipher.encrypt("赵六"));
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) VALUES (?, ?, '留痕对象回归', 'project', 'active', now())",
                role, "留痕值班经理" + s);
        assertThat(text("access_user", user)).isEqualTo("赵六（" + user + "）");
        assertThat(text("staff_profile", "sp_abn_" + s)).isEqualTo("赵六（" + user + "）");
        assertThat(text("user_role", user + ":" + role)).isEqualTo("赵六（" + user + "） 留痕值班经理" + s);

        jdbc.update("INSERT INTO entitlement_sessions (id, session_code, entitlement_ref, merchant_id, expires_at) VALUES (?, ?, 'ref', ?, now())",
                "es_abn_" + s, "code_abn_" + s, merchant());
        assertThat(text("entitlement_session", "es_abn_" + s)).isNull();
    }

    private String text(String businessType, String businessId) {
        UUID id = UUID.randomUUID();
        return names.names(List.of(new AuditEvent(id, Instant.EPOCH, "ticket_refund.approved", "success", "staff", null, null, null, null,
                businessType, businessId, null, null, Map.of(), null))).get(id);
    }

    private String project() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '留痕对象综合体', 'active', now(), now())"
                + " ON CONFLICT (id) DO NOTHING", "prj_abn_" + s);
        return "prj_abn_" + s;
    }

    private String merchant() {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '留痕对象酒吧', 'bar', ?, 'active', now(), now()) ON CONFLICT (id) DO NOTHING", "mch_abn_" + s, project());
        return "mch_abn_" + s;
    }
}
