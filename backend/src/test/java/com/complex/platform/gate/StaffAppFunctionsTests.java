package com.complex.platform.gate;

// 文件版本：V0.08

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 第十八批 M 段第 116 条（PGM:747「……员工自有手机只开放低风险功能（公告、我的工单、帮客人订位、查看考勤、请假、查自己薪资等）。」；
 * BSM:1894-1896「……必须在现场完成的操作（代客下单、出示公司收款码、完成履约、扫码核销）在公司工作手机上做」）：私人手机接口清单。
 */
class StaffAppFunctionsTests {

    @Test
    void privatePhoneAllowsLowRiskOffSiteCalls() {
        for (String[] call : new String[][] {
                {"GET", "/api/v1/staff/leaves/mine"},
                {"GET", "/api/v1/staff/payroll/mine"},
                {"GET", "/api/v1/staff/payroll/mine/statements/s1"},
                {"POST", "/api/v1/staff/shifts"},
                // 第十八批 CJ 段第 417 条 417-R1（BSM:1474「主管在手机上也能排」）：主管排班读可排员工与可选点位两个清单。
                {"GET", "/api/v1/staff/shift-staff-options"},
                {"GET", "/api/v1/staff/shift-point-options"},
                {"POST", "/api/v1/bar/reservations"},
                {"POST", "/api/v1/facility/work-orders/w1/review"},
                {"GET", "/api/v1/merchant-service/work-orders/assigned-to-me"},
                {"POST", "/api/v1/staff/lockers/scan-token"},
                // 第十八批 BB 段 266-R1（PGM:586）：私人手机按登录人上报本机完整性。
                {"POST", "/api/v1/staff/device-credentials/report-integrity"}}) {
            assertThat(StaffAppFunctions.allows("staff_private_phone", call[0], call[1])).as(call[0] + " " + call[1]).isTrue();
        }
    }

    @Test
    void privatePhoneRejectsOnSiteAndManagementCalls() {
        for (String[] call : new String[][] {
                {"POST", "/api/v1/staff/leaves/x/review"},
                {"GET", "/api/v1/staff/shifts"},
                {"GET", "/api/v1/bar/reservations"},
                {"POST", "/api/v1/facility/work-orders/w1/assign"},
                {"POST", "/api/v1/staff/registrations"},
                {"GET", "/api/v1/services/payment-code/mine"},
                {"POST", "/api/v1/vouchers/redemptions/preview"},
                {"POST", "/api/v1/vouchers/redemptions"}}) {
            assertThat(StaffAppFunctions.allows("staff_private_phone", call[0], call[1])).as(call[0] + " " + call[1]).isFalse();
        }
    }

    /**
     * 第十八批 M 段第 112 条：工作手机「礼物/券核销」（112-R1）与「一体机模式（权益领取）」（112-R2）是公司设备的入口；
     * 扫码核销属必须在公司工作手机上做的现场操作（BSM:931、BSM:1896），不给私人手机。
     */
    @Test
    void voucherRedeemAndKioskClaimAreCompanyDeviceFunctions() {
        assertThat(StaffAppFunctions.ALL).contains("voucher_redeem", "kiosk_claim");
        assertThat(StaffAppFunctions.functionsFor("staff_private_phone")).doesNotContain("voucher_redeem", "kiosk_claim");
    }

    /**
     * 第十八批 BS 段第 373 条 373-R5（第十八批裁决 76「巡检员用工作手机按顺序扫码后记结果」；BSM:1891 工作手机用于「……巡检……扫码」）：
     * 游乐巡检走点是工作手机功能，不进私人手机与平板清单。
     */
    @Test
    void amusementInspectionWalkIsAWorkPhoneFunction() {
        assertThat(StaffAppFunctions.ALL).contains("amusement_inspection");
        assertThat(StaffAppFunctions.functionsFor("staff_private_phone")).doesNotContain("amusement_inspection");
        assertThat(StaffAppFunctions.functionsFor("tablet")).doesNotContain("amusement_inspection");
        assertThat(StaffAppFunctions.allows("staff_private_phone", "POST",
                "/api/v1/amusement/projects/amu_1/inspection-points/1/check")).isFalse();
    }

    /**
     * 第十八批 CV 段第 444 条 444-R3（BSM:1272「记录巡检、暂停、关闭、故障、超容和游客争议。」；契约 createAmusementIncident 等四个操作的终端为工作手机与后台网页，第十八批裁决 97⑨）：
     * 游乐事故与设备故障登记是工作手机功能，紧跟游乐巡检走点，不进私人手机与平板清单。
     */
    @Test
    void amusementIncidentIsAWorkPhoneFunction() {
        assertThat(StaffAppFunctions.ALL).containsSubsequence("amusement_inspection", "amusement_incident");
        assertThat(StaffAppFunctions.functionsFor("staff_work_phone")).contains("amusement_incident");
        assertThat(StaffAppFunctions.functionsFor("staff_private_phone")).doesNotContain("amusement_incident");
        assertThat(StaffAppFunctions.functionsFor("tablet")).doesNotContain("amusement_incident");
        assertThat(StaffAppFunctions.allows("staff_private_phone", "POST", "/api/v1/amusement/incidents")).isFalse();
    }

    /** 第十八批 O 段第 129 条（BSM:800「核销必须在线、不做离线核销」）：离线同步通道已下线，功能清单不再有「同步待提交任务」。 */
    @Test
    void offlineSyncIsNoLongerAStaffAppFunction() {
        assertThat(StaffAppFunctions.ALL).doesNotContain("sync_tasks");
    }

    /**
     * 第十八批 O 段第 130 条（BSM:1901「只做酒吧点酒下单，绑定酒吧和卡座，校验最低消费，支持扫码支付。」；PGM:634「平板只负责酒吧点酒下单。」）：
     * 平板只给酒吧点酒下单与平板点单 POS，另放行取本清单、首次绑定本店与登记签名公钥。
     */
    @Test
    void tabletOnlyGetsBarOrderingAndPayment() {
        assertThat(StaffAppFunctions.functionsFor("tablet")).containsExactly("bar_order", "tablet_pos");
        for (String[] call : new String[][] {
                {"GET", "/api/v1/bar/catalog/images/a.png"},
                {"POST", "/api/v1/bar/orders"},
                {"POST", "/api/v1/bar/orders/o1/bill"},
                // 第 1338 条 1338-R1（BSM:959 按桌结账）：选中有人的桌先列本桌未结清的单。
                {"GET", "/api/v1/bar/orders"},
                {"GET", "/api/v1/bar/table-sessions"},
                // 第十八批 EI 段 739-R5（BSM:1065）：有低消的台位开台与首单一次提交。
                {"POST", "/api/v1/bar/table-sessions"},
                {"POST", "/api/v1/bar/bills/b1/pay-intents"},
                {"POST", "/api/v1/bar/bills/b1/settle"},
                {"POST", "/api/v1/terminals/devices/bind"},
                {"GET", "/api/v1/terminals/staff-app-functions"}}) {
            assertThat(StaffAppFunctions.allows("tablet", call[0], call[1])).as(call[0] + " " + call[1]).isTrue();
        }
        for (String[] call : new String[][] {
                {"POST", "/api/v1/inventory/saved-bottles"},
                {"POST", "/api/v1/ticketing/verifications"},
                {"GET", "/api/v1/bar/reservations"},
                {"POST", "/api/v1/bar/table-sessions/s1/transfer"},
                {"POST", "/api/v1/bar/table-sessions/s1/service-close"},
                {"POST", "/api/v1/services/orders"}}) {
            assertThat(StaffAppFunctions.allows("tablet", call[0], call[1])).as(call[0] + " " + call[1]).isFalse();
        }
        assertThat(StaffAppFunctions.allows("staff_work_phone", "POST", "/api/v1/ticketing/verifications")).isTrue();
    }

    @Test
    void otherTerminalsGetAllFunctions() {
        assertThat(StaffAppFunctions.functionsFor("staff_work_phone")).isEqualTo(StaffAppFunctions.ALL);
        assertThat(StaffAppFunctions.functionsFor(null)).isEqualTo(StaffAppFunctions.ALL);
    }
}
