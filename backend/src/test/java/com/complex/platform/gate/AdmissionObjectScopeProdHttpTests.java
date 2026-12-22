package com.complex.platform.gate;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.AdmissionReviewFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 FS 段第 677 条（PGM:528「下列七类是红线，任何层级的审批都不得绕过：……④看不到别的商户和别的项目的数据」；PGM:659「所有业务数据默认按项目隔离」）：
 * 受控动作的对象归别家商户时，准入闸直接 403 拒绝并留失败痕，不建待审复核单。修复前一律 409 ADMISSION_BLOCKED，在别家的单据上建出复核单。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class AdmissionObjectScopeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String[] PERMISSIONS = {"bar.bill.adjust", "bar.bill.reopen", "bar.product.sold_out", "bar.order_item.void",
            "bar.shift.close", "amusement.incident.close", "amusement.safety_inspection.approve_reopen", "amusement.maintenance.confirm",
            "amusement.group_booking.approve"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();
    private final String seq = Long.toString(System.nanoTime());
    private AdmissionReviewFixture admission;

    @AfterTransaction
    void cleanAccounts() {
        admission.clean();
    }

    /** 甲店（酒吧单据与游乐项目都归它）与另一综合体的乙店；乙店营业执照已过期，巡检恢复营业的资质闸才会命中。 */
    @BeforeEach
    void seed() {
        admission = new AdmissionReviewFixture(jdbc);
        for (String tag : new String[] {"a", "b"}) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    id("prj_" + tag), "准入范围综合体" + seq);
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                    + " VALUES(?,?,'bar',?,'active',now(),now())", id("mer_" + tag), "准入范围酒吧" + seq, id("prj_" + tag));
        }
        String owner = id("mer_a");
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,'散台区','unit','active',now(),now())", id("space"), id("prj_a"), owner);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'散台','loose_table',6,0,0,'CNY','active',now(),now(),?)",
                id("table"), owner, owner, "T" + seq, id("space"));
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,?,'staff','submitted',5000,now(),now())", id("order"), owner, owner, id("table"));
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,payable_amount_cent,paid_amount_cent,"
                + "payment_status,settlement_status,created_at,updated_at) VALUES(?,?,?,?,?,?,5000,5000,0,'unpaid','unsettled',now(),now())",
                id("bill"), "B" + seq, id("order"), owner, owner, id("table"));
        jdbc.update("INSERT INTO bar_shifts(id,project_id,merchant_id,bar_id,cashier_user_id,status,opened_at,opened_by_user_id,created_at,updated_at)"
                + " VALUES(?,?,?,?,'cashier','open',now(),'cashier',now(),now())", id("shift"), id("prj_a"), owner, owner);
        jdbc.update("INSERT INTO bar_products(id,bar_id,merchant_id,product_name,product_type,price_cent,status,created_at,updated_at)"
                + " VALUES(?,?,?,'果盘','snack',300,'active',now(),now())", id("product"), owner, owner);
        String ride = id("ride");
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,merchant_id,created_at,updated_at)"
                + " VALUES(?,?,10,'open',?,now(),now())", ride, "准入范围游乐项目" + seq, owner);
        jdbc.update("INSERT INTO amusement_sessions(id,project_id,start_time,end_time,capacity,used_capacity,status,created_at,updated_at)"
                + " VALUES(?,?,now(),now()+interval '1 hour',10,0,'open',now(),now())", id("session"), ride);
        jdbc.update("INSERT INTO amusement_group_bookings(id,project_id,session_id,booking_type,customer_name,party_size,reserved_capacity,"
                + "booking_status,created_at,updated_at) VALUES(?,?,?,'group','团体客',2,2,'pending_approval',now(),now())", id("booking"), ride, id("session"));
        jdbc.update("INSERT INTO amusement_incidents(id,project_id,amusement_project_id,severity,incident_type,status,title,description,"
                + "reported_by_user_id,reported_channel,occurred_at,evidence_attachment_ids,created_at,updated_at,merchant_id)"
                + " VALUES(?,?,?,'high','accident','created','游客擦伤','排队区滑倒','reporter','web',now(),'[]'::jsonb,now(),now(),?)",
                id("incident"), ride, ride, owner);
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at)"
                + " VALUES(?,?,'general','active',now(),now())", id("vendor"), "准入范围检修公司" + seq);
        jdbc.update("INSERT INTO amusement_maintenance_record(id,project_id,maintenance_vendor_id,maintenance_at,result,source_terminal,status,"
                + "merchant_id,created_at) VALUES(?,?,?,now(),'pass','web','submitted',?,now())", id("maintenance"), ride, id("vendor"), owner);
        jdbc.update("INSERT INTO amusement_safety_inspections(id,project_id,items_json,overall_result,inspection_status,rectification_status,"
                + "reopen_status,inspected_at,created_at,updated_at) VALUES(?,?,'[{\"item_code\":\"point_1\",\"result\":\"pass\"}]'::jsonb,'pass',"
                + "'submitted','not_required','pending_approval',now(),now(),now())", id("inspection"), ride);
        jdbc.update("INSERT INTO compliance_expiry_items(id,subject_type,subject_id,merchant_id,item_type,item_name,valid_to,expiry_action,status,"
                + "owner_user_id,source_type,human_confirmed,created_at,updated_at) VALUES(?,'merchant',?,?,'business_license','营业执照',"
                + "DATE '2020-01-01','remind_only','active','owner','manual',TRUE,now(),now())", id("license"), id("mer_b"), id("mer_b"));
    }

    /** 乙店员工持全部权限码，对甲店的单据办每一种受控动作：403，不建复核单。 */
    @ParameterizedTest
    @ValueSource(strings = {"bar/bills/bill/adjustments", "bar/bills/bill/reopen", "bar/products/product/sold-out", "bar/orders/order/void-item",
            "bar/shifts/shift/close", "amusement/incidents/incident/close", "amusement/incidents/incident/approve-reopen",
            "amusement/maintenance-records/maintenance/confirm-resume", "amusement/group-bookings/booking/approve",
            "amusement/safety-inspections/inspection/approve-reopen"})
    void otherMerchantStaffIsRejectedWithoutReview(String action) throws Exception {
        assertRejectedWithoutReview(id("mer_b"), action);
    }

    /** 不挂商户的员工办不了酒吧单据（BarBillingService.checkMerchantOwnership），同样不送审。 */
    @Test
    void staffWithoutMerchantIsRejectedWithoutReview() throws Exception {
        assertRejectedWithoutReview(null, "bar/bills/bill/adjustments");
    }

    private void assertRejectedWithoutReview(String merchant, String action) throws Exception {
        RequestPostProcessor outsider = admission.webApplicant(new WebLoginFixture(mockMvc, jdbc), id("usr"), id("sup"), id("prj_b"), merchant, PERMISSIONS);
        String[] part = action.split("/");
        String object = id(part[2]);
        var response = mockMvc.perform(post("/api/v1/%s/%s/%s/%s".formatted(part[0], part[1], object, part[3])).with(outsider)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("idempotency_key", id("key"), "reason", "办错了单",
                        "adjustment_type", "waiver", "amount_cent", 100, "sold_out", true, "sold_out_type", "temporary", "resolution", "已处置"))))
                .andReturn().getResponse();
        assertThat(json.readTree(response.getContentAsByteArray()).path("detail_code").asText()).isEqualTo("CROSS_MERCHANT_FORBIDDEN");
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id=?", Integer.class, object)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='admission.scope_rejected' AND event_result='failure'"
                + " AND business_id=?", Integer.class, object)).isOne();
    }

    private String id(String kind) {
        return "gs_" + kind + "_" + seq;
    }
}
