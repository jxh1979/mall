package com.complex.platform.voucher;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1P-R3（追-172）：按内部结算价结的店内实物券，一张领几件就必须引用几件装的价目；折扣券没有件数不查。
 * 后台真实请求形状（蛇形键）。旧码第一条 200，红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class VoucherDefinitionPack395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String merchant = "vdp_cat_" + s;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() {
        String project = "vdp_prj_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','件数综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'件数餐厅','catering',?,'active',now(),now())",
                merchant, project);
        admin = new StaffRequestFixture(jdbc).staff("usr_vdp_admin_" + s, "platform_admin", project, null, "customer.voucher.manage");
    }

    @Test
    void goodsVoucherMustReferenceSamePack() throws Exception {
        String can = catalog("vdp_can_" + s, "啤酒一罐", 500, 1);
        String sixPack = catalog("vdp_six_" + s, "6 罐装", 3000, 6);

        goods("a", 6, can).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VOUCHER_CATALOG_PACK_MISMATCH"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM voucher_definitions WHERE name = ?", Integer.class, "件数券a" + s))
                .as("不落定义").isZero();
        goods("b", 6, sixPack).andExpect(status().isOk());
        goods("c", 1, can).andExpect(status().isOk());
        goods("d", 1, sixPack).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VOUCHER_CATALOG_PACK_MISMATCH"));

        Map<String, Object> discount = new HashMap<>(Map.of("idempotency_key", "vdp-disc-" + s, "name", "件数折扣券" + s,
                "voucher_kind", "merchant_discount", "redeem_method", "in_store_staff", "settlement_mode", "internal_price",
                "merchant_id", merchant, "face_value_cent", 3000, "catalog_item_code", sixPack, "valid_days", 30));
        mockMvc.perform(post("/api/v1/vouchers/definitions").with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(discount)))
                .andExpect(status().isOk());
    }

    private ResultActions goods(String tag, int quantity, String sku) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", "vdp-goods-" + tag + "-" + s, "name", "件数券" + tag + s,
                "voucher_kind", "in_store_goods", "redeem_method", "in_store_staff", "settlement_mode", "internal_price",
                "merchant_id", merchant, "inventory_item_id", "vdp_item_" + s, "stock_location_id", "vdp_loc_" + s,
                "stock_quantity", quantity, "catalog_item_code", sku));
        body.put("valid_days", 30);
        return mockMvc.perform(post("/api/v1/vouchers/definitions").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private String catalog(String sku, String name, long price, int pack) {
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, pack_quantity)"
                + " VALUES (?, ?, ?, 'beer', ?, ?, 'active', FALSE, ?)", "ipc_" + sku, sku, merchant, name, price, pack);
        return sku;
    }
}
