package com.complex.platform.access.staff;

// 文件版本：V0.15

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.access.staff.dto.EmployeeNoticeAcknowledgeRequest;
import com.complex.platform.access.staff.dto.StaffDeviceBindRequest;
import com.complex.platform.access.staff.dto.StaffDeviceIntegrityReportRequest;
import com.complex.platform.access.staff.dto.StaffDeviceRebindDecisionRequest;
import com.complex.platform.access.staff.dto.StaffDeviceRevokeRequest;
import com.complex.platform.access.staff.dto.StaffRegistrationRequest;
import com.complex.platform.access.staff.dto.StaffRegistrationReviewRequest;
import com.complex.platform.auth.AuthService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.support.MigrationVersions;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

/**
 * R5 T1 员工三表集成测试：迁移落地 + 状态机闭环（注册审批 / 换机 supersedes 唯一 active /
 * 完整性失效）+ 两套凭证实体隔离 + 商户 scope 隔离 + CHECK 枚举约束 + 个人资料加密。
 * 走真实 Postgres，@Transactional 用例结束回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class StaffJdbcIntegrationTests {
    @Autowired StaffPayrollService payroll;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper payrollJson;

    @Autowired
    private StaffService service;

    @Autowired
    private JdbcStaffRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private com.complex.platform.access.AccessRepository accessRepository;

    @Autowired StaffRegistrationService registrations;
    @Autowired AuthService auth;
    @Autowired StaffWorkPhoneAttendanceService workPhoneAttendance;
    @Autowired com.complex.platform.terminal.TerminalDeviceRepository terminals;
    @Autowired com.complex.platform.governance.review.SupervisorReviewRepository reviews;
    @Autowired com.complex.platform.governance.review.SupervisorReviewService reviewService;

    @BeforeEach
    void setUp() {
        StaffTestActors.grant(jdbcTemplate,accessRepository,"usr_admin","project_main");
        StaffTestActors.grant(jdbcTemplate,accessRepository,"usr_m010_reviewer","project_main");
        StaffTestActors.grant(jdbcTemplate,accessRepository,"usr_m010_boss","project_main");
        accessRepository.saveStaffLevelAssignment(new com.complex.platform.access.StaffLevelAssignment("usr_m010_boss","lvl_m3_lower",null,"CNY",null,"project_main",null,"usr_admin",Instant.now()));
        reviews.saveDirectSuperior("usr_admin","usr_m010_boss","main","usr_admin",Instant.now());
        jdbcTemplate.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES('project_main','测试项目公司','project_company','active',now(),now()) ON CONFLICT(id) DO NOTHING");
        authenticateAsPlatformAdmin();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void listLeavesPagedReturnsRealTotalAndReachesNextPage() {
        // AUD-005 真分页: SQL COUNT + LIMIT/OFFSET, total 取真值, 第二页可达首页之后的请假单(按唯一 user 隔离)。
        java.time.Instant now = java.time.Instant.now();
        repository.saveLeaveRequest(new StaffLeaveRequestRecord("leave_pg_1", "u_aud005", "annual",
                java.time.LocalDate.parse("2026-07-01"), java.time.LocalDate.parse("2026-07-02"), "r", "pending",
                null, null, now, now));
        repository.saveLeaveRequest(new StaffLeaveRequestRecord("leave_pg_2", "u_aud005", "annual",
                java.time.LocalDate.parse("2026-07-03"), java.time.LocalDate.parse("2026-07-04"), "r", "pending",
                null, null, now.plusSeconds(1), now.plusSeconds(1)));
        var page1 = repository.listLeavesPaged(null, "u_aud005", null, 1, 1);
        var page2 = repository.listLeavesPaged(null, "u_aud005", null, 2, 1);
        assertThat(page1.total()).isEqualTo(2L);
        assertThat(page1.items()).hasSize(1);
        assertThat(page2.items()).hasSize(1);
        assertThat(page2.items()).extracting(StaffLeaveRequestRecord::id)
                .doesNotContainAnyElementsOf(page1.items().stream().map(StaffLeaveRequestRecord::id).toList());
    }

    @Test
    void migrationCreatesStaffThreeTablesAtLatestVersionAndSeedsPermissions() {
        assertThat(regclass("staff_profiles")).isEqualTo("staff_profiles");
        assertThat(regclass("staff_device_credentials")).isEqualTo("staff_device_credentials");
        assertThat(regclass("employee_notices")).isEqualTo("employee_notices");
        assertThat(currentFlywayVersion()).isEqualTo(MigrationVersions.latest());

        assertThat(permissionCodes()).contains(
                "staff.profile.submit", "staff.profile.review", "staff.profile.view",
                "staff.device.bind", "staff.device.review", "staff.device.revoke",
                "staff.notice.view");
    }

    @Test
    void registrationApproveGeneratesUserIdAndApprovalNotice() {
        StaffProfileRecord submitted = submitRegistration(null);
        assertThat(submitted.registrationStatus()).isEqualTo("submitted");
        assertThat(submitted.userId()).isNull();

        StaffProfileRecord approved = service.reviewRegistration(submitted.id(),
                new StaffRegistrationReviewRequest(key(), null, "approve", null, "Init-Pass-Staff-1"));

        assertThat(approved.registrationStatus()).isEqualTo("approved");
        assertThat(approved.userId()).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM access_users WHERE id = ?", Integer.class, approved.userId()))
                .isEqualTo(1);
        // 第 852 条：开发档同样可用手机号登录，登录名仍是账号编号。
        assertThat(auth.login(new AuthService.LoginRequest(submitted.phone(), "Init-Pass-Staff-1", null, null, null)).user())
                .returns(approved.userId(), AuthService.ApiUser::id).returns("staff_" + submitted.id(), AuthService.ApiUser::username);
        // approval_result 通知已下发（有写入方）。
        assertThat(repository.listNotices(null)).anySatisfy(n -> {
            assertThat(n.staffProfileId()).isEqualTo(submitted.id());
            assertThat(n.noticeType()).isEqualTo("approval_result");
            assertThat(n.createdBy()).isNotBlank();
        });
    }

    @Test
    void registrationApproveRequiresInitialPassword() {
        StaffProfileRecord submitted = submitRegistration(null);
        assertThatThrownBy(() -> service.reviewRegistration(submitted.id(),
                new StaffRegistrationReviewRequest(key(), null, "approve", null, null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("初始登录密码");
    }

    @Test
    void registrationRejectRequiresReason() {
        StaffProfileRecord submitted = submitRegistration(null);

        assertThatThrownBy(() -> service.reviewRegistration(submitted.id(),
                new StaffRegistrationReviewRequest(key(), null, "reject", null, null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("驳回理由");

        StaffProfileRecord rejected = service.reviewRegistration(submitted.id(),
                new StaffRegistrationReviewRequest(key(), null, "reject", "材料不全", null));
        assertThat(rejected.registrationStatus()).isEqualTo("rejected");
        assertThat(rejected.rejectReason()).isEqualTo("材料不全");
    }

    @Test
    void bindCredentialRejectsPlaceholderKeystoreValues() {
        // 1.9：占位设备凭证被拒——须为 Android Keystore 真实公钥/指纹。
        StaffProfileRecord staff = approvedProfile(null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.bindCredential(new StaffDeviceBindRequest(
                        key(), null, staff.id(), "PLACEHOLDER_PUBLIC_KEY", "PLACEHOLDER_FINGERPRINT_HASH")))
                .isInstanceOfSatisfying(com.complex.platform.common.api.ApiException.class, ex ->
                        assertThat(ex.code()).isEqualTo("DEVICE_CREDENTIAL_PLACEHOLDER"));
    }

    @Test
    void deviceRebindUnbindsOldThenActivatesNewKeepingExactlyOneActive() {
        StaffProfileRecord staff = approvedProfile(null);

        // 首次本人绑定直接生效；换机仍需审批。
        StaffDeviceCredentialRecord first = service.bindCredential(new StaffDeviceBindRequest(
                key(), null, staff.id(), "pubkey-1", "fp-hash-1"));
        assertThat(first.bindStatus()).isEqualTo("active");
        assertThat(first.supersedesCredentialId()).isNull();
        StaffDeviceCredentialRecord firstActive = first;
        assertThat(firstActive.bindStatus()).isEqualTo("active");

        // 换机：新设备绑定 → pending_review + supersedes 指向旧 active。
        StaffDeviceCredentialRecord second = service.bindCredential(new StaffDeviceBindRequest(
                key(), null, staff.id(), "pubkey-2", "fp-hash-2"));
        assertThat(second.bindStatus()).isEqualTo("pending_review");
        assertThat(second.supersedesCredentialId()).isEqualTo(first.id());

        // 审批换机 → 新 active、旧 superseded。唯一 active 始终成立。
        StaffDeviceCredentialRecord secondActive = service.approveRebind(second.id(),
                new StaffDeviceRebindDecisionRequest(key(), null));
        assertThat(secondActive.bindStatus()).isEqualTo("active");
        assertThat(repository.findCredentialById(first.id())).get()
                .extracting(StaffDeviceCredentialRecord::bindStatus).isEqualTo("superseded");
        assertThat(repository.findActiveCredential(staff.id())).get()
                .extracting(StaffDeviceCredentialRecord::id).isEqualTo(second.id());
        Long activeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_device_credentials WHERE staff_profile_id = ? AND bind_status = 'active'",
                Long.class, staff.id());
        assertThat(activeCount).isEqualTo(1);
    }

    @Test
    void uniqueActiveIndexRejectsTwoActiveCredentialsForSameStaff() {
        StaffProfileRecord staff = approvedProfile(null);
        Instant now = Instant.now();
        repository.saveCredential(new StaffDeviceCredentialRecord(
                "scred_a_" + key(), staff.id(), "pk-a", "fp-a", "active", null, "trusted",
                null, now, null, now, now));

        assertThatThrownBy(() -> repository.saveCredential(new StaffDeviceCredentialRecord(
                "scred_b_" + key(), staff.id(), "pk-b", "fp-b", "active", null, "trusted",
                null, now, null, now, now)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void integrityRootDetectedRevokesCredentialAndNotifies() {
        StaffProfileRecord staff = approvedProfile(null);
        StaffDeviceCredentialRecord cred = service.bindCredential(new StaffDeviceBindRequest(
                key(), null, staff.id(), "pubkey-r", "fp-hash-r"));

        StaffDeviceCredentialRecord revoked = service.reportIntegrity(cred.id(),
                new StaffDeviceIntegrityReportRequest(key(), null, "root_detected"));

        assertThat(revoked.bindStatus()).isEqualTo("revoked");
        assertThat(revoked.integrityStatus()).isEqualTo("root_detected");
        assertThat(revoked.revokedAt()).isNotNull();
        assertThat(repository.listNotices(null)).anySatisfy(n ->
                assertThat(n.noticeType()).isEqualTo("status_change"));
    }

    @Test
    void integrityReportRejectsCrossMerchantCredentialRevocation() {
        // P1-2 回归：商户 A 的调用者不得对商户 B 的设备凭证上报完整性异常（按 credId 跨商户吊销=DoS）。
        StaffProfileRecord mB = approvedProfile("merchant_b");
        StaffDeviceCredentialRecord cred = service.bindCredential(new StaffDeviceBindRequest(
                key(), null, mB.id(), "pubkey-xm", "fp-hash-xm"));
        // 切换为 merchant_a 调用者：跨商户凭证归属校验应拒绝。
        StaffTestActors.grant(jdbcTemplate,accessRepository,"usr_merchant_a","project_main");
        StaffTestActors.actor("usr_merchant_a","staff","project_main","merchant_a");
        StaffTestActors.alignRowToSession(jdbcTemplate);
        assertThatThrownBy(() -> service.reportIntegrity(cred.id(),
                new StaffDeviceIntegrityReportRequest(key(), null, "root_detected")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("CROSS_MERCHANT_FORBIDDEN"));
    }

    @Test
    void checkConstraintRejectsIllegalBindStatusEnum() {
        StaffProfileRecord staff = approvedProfile(null);
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO staff_device_credentials
                    (id, staff_profile_id, device_public_key, device_fingerprint_hash, bind_status, integrity_status,
                     created_at, updated_at)
                VALUES (?, ?, 'pk', 'fp', 'bogus_status', 'trusted', now(), now())
                """, "scred_bad_" + key(), staff.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void twoCredentialEntitiesAreSeparate_staffVsKioskNeverCrossReference() {
        StaffProfileRecord staff = approvedProfile(null);
        StaffDeviceCredentialRecord cred = service.bindCredential(new StaffDeviceBindRequest(
                key(), null, staff.id(), "pubkey-x", "fp-hash-x"));
        // staff_device_credentials 仅外键到 staff_profiles 与自身，绝不引用 terminal_device_credentials。
        List<String> fkTargets = jdbcTemplate.queryForList("""
                SELECT ccu.table_name
                  FROM information_schema.table_constraints tc
                  JOIN information_schema.constraint_column_usage ccu
                    ON tc.constraint_name = ccu.constraint_name
                 WHERE tc.table_name = 'staff_device_credentials'
                   AND tc.constraint_type = 'FOREIGN KEY'
                """, String.class);
        assertThat(fkTargets).containsExactlyInAnyOrder("staff_profiles", "staff_device_credentials");
        assertThat(fkTargets).doesNotContain("terminal_device_credentials", "terminal_devices");
        assertThat(cred.id()).startsWith("scred_");
    }

    @Test
    void merchantScopeIsolationOnlyReturnsOwnMerchantRows() {
        StaffProfileRecord platform = approvedProfile(null);          // merchant_id NULL
        StaffProfileRecord mA = approvedProfile("merchant_a");
        StaffProfileRecord mB = approvedProfile("merchant_b");

        // 平台 scope（null）见全量。
        List<String> all = repository.listProfiles(null).stream().map(StaffProfileRecord::id).toList();
        assertThat(all).contains(platform.id(), mA.id(), mB.id());

        // 商户 scope 仅见本户。
        List<String> onlyA = repository.listProfiles("merchant_a").stream().map(StaffProfileRecord::id).toList();
        assertThat(onlyA).contains(mA.id()).doesNotContain(mB.id(), platform.id());
    }

    @Test
    void personalValuesAreEncryptedAndCanBeReadInternally() {
        StaffProfileRecord staff = submitRegistration(null);
        assertThat(staff.phone()).matches("139\\d{8}");
        assertThat(jdbcTemplate.queryForObject("SELECT phone FROM staff_profiles WHERE id=?", String.class, staff.id()))
                .startsWith("enc:v1:").doesNotContain(staff.phone());
        assertThat(jdbcTemplate.queryForObject("SELECT id_doc FROM staff_profiles WHERE id=?", String.class, staff.id()))
                .startsWith("enc:v1:");
    }

    @Test
    void noticeConsentRequiredMustBeExplicitlyConsentedOrDeclined() {
        StaffProfileRecord staff = approvedProfile(null);
        EmployeeNoticeRecord notice = service.createNotice(staff.id(), "compliance_consent",
                "隐私政策同意", "请阅读并同意", true, "system");

        assertThatThrownBy(() -> service.acknowledge(notice.id(),
                new EmployeeNoticeAcknowledgeRequest(key(), null, null, null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("同意");

        EmployeeNoticeRecord consented = service.acknowledge(notice.id(),
                new EmployeeNoticeAcknowledgeRequest(key(), null, true, null));
        assertThat(consented.consentStatus()).isEqualTo("consented");
        assertThat(consented.consentedAt()).isNotNull();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private StaffProfileRecord submitRegistration(String merchantId) {
        authenticateAsPlatformAdmin();
        StaffProfileRecord submitted;
        if (merchantId == null) {
            var proof=StaffTestActors.deviceProof();
            var receipt=registrations.selfRegister(new com.complex.platform.access.staff.dto.StaffSelfRegistrationRequest(key(),"project_main",null,"员工"+key(),StaffTestActors.phone(),"110101199001010000",proof[0],proof[1]));
            submitted=repository.findProfileById(receipt.id()).orElseThrow();
        } else {
            jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now()) ON CONFLICT (id) DO NOTHING", "project_main", "project_main"); // 18F（第 81 条 81-R1）：商户主项目＝登记项目
            jdbcTemplate.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,project_id,status,created_at,updated_at) VALUES(?,?,'retail','project_main','project_main','active',now(),now()) ON CONFLICT(id) DO NOTHING",merchantId,merchantId);
            submitted=service.submitRegistration(new StaffRegistrationRequest(key(),null,"project_main",merchantId,"员工"+key(),StaffTestActors.phone(),"110101199001010000",null));
        }
        StaffTestActors.actor("usr_m010_reviewer","platform_admin","project_main",null);
        StaffTestActors.alignRowToSession(jdbcTemplate);
        return submitted;
    }

    private StaffProfileRecord approvedProfile(String merchantId) {
        // 非注册用例直接建立已经批准的员工夹具，避免把注册审批混入待验证的设备/通知行为。
        String user="staff_fixture_"+key();
        StaffTestActors.grant(jdbcTemplate,accessRepository,user,"project_main");
        Instant now=Instant.now();
        var profile=repository.saveProfile(new StaffProfileRecord("staff_"+key(),"project_main",merchantId,user,"员工",null,null,null,"approved","usr_m010_reviewer",now,null,"active",now,now));
        authenticateAsStaff(user,merchantId);
        return profile;
    }

    private StaffShiftRecord seedPublishedShift(com.complex.platform.access.staff.dto.StaffShiftRequest request) {
        return repository.upsertShift(new StaffShiftRecord("shift_"+key(),request.userId(),request.workDate(),request.startAt(),request.endAt(),request.pointSpaceIds(),request.note(),"usr_admin",Instant.now(),Instant.now()));
    }

    private void approveShift(String reviewId) {
        var previous=SecurityContextHolder.getContext().getAuthentication();
        StaffTestActors.actor("usr_m010_boss","staff","project_main",null);
        reviewService.approve(reviewId,new com.complex.platform.governance.review.SupervisorReviewApprovalRequest(key(),"批准排班",List.of(),null,"approved","同意"));
        SecurityContextHolder.getContext().setAuthentication(previous);
    }

    @org.junit.jupiter.api.Test
    void v210ShiftAttendanceStrictJudgement() {
        var staff=approvedProfile(null);
        Instant now=Instant.now();
        java.time.LocalDate today=java.time.LocalDate.ofInstant(now,com.complex.platform.common.LocalZone.ID);
        var shift=seedPublishedShift(new com.complex.platform.access.staff.dto.StaffShiftRequest(key(),staff.userId(),today,now.minusSeconds(3600),now.plusSeconds(7*3600),List.of("sp_point_3"),"已发布班次"));
        assertThatThrownBy(() -> service.upsertShift(new com.complex.platform.access.staff.dto.StaffShiftRequest(key(),staff.userId(),today,shift.startAt(),now.plusSeconds(8*3600),List.of(),"已开始后改班"))).isInstanceOf(ApiException.class);
        String device="phone_"+key();
        terminals.save(new com.complex.platform.terminal.TerminalDeviceRecord(device,device,device,"staff_work_phone","project",null,null,null,null,null,null,null,staff.id(),"bound",now,null,null,null,null,now,now));
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute("com.complex.platform.gate.verified_terminal",new com.complex.platform.gate.TerminalIdentityHolder.VerifiedTerminal("staff_work_phone",device,true));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        assertThat(service.listMyShifts().items()).hasSize(1);
        var checkIn=service.punch(new com.complex.platform.access.staff.dto.StaffAttendancePunchRequest(key(),"check_in","nfc","space:sp_point_3","sp_point_3",null));
        assertThat(checkIn.judgement()).isEqualTo("late");
        assertThatThrownBy(() -> service.punch(new com.complex.platform.access.staff.dto.StaffAttendancePunchRequest(key(),"check_out","qr","space:sp_point_3","sp_point_3",null)))
                .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("DEVICE_RETURN_REQUIRED"));
        workPhoneAttendance.returned(terminals.findByDeviceId(device).orElseThrow(),Instant.now(),false);
        assertThat(service.listMyAttendance().items()).hasSize(2);
        assertThat(service.listMyAttendance().items()).filteredOn(r->"check_out".equals(r.punchType()))
                .extracting(StaffAttendanceRecord::judgement).containsExactly("early_leave");
    }

    @org.junit.jupiter.api.Test
    void submitLeaveRejectsOverlapWithActiveLeave() {
        // 审计 B-P2(本轮修):与未撤销(pending/approved)请假重叠的新请假被拒,防重复扣薪。
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord first = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-09-10"),
                        java.time.LocalDate.parse("2099-09-12"), "事假"));
        actAsLeaveSupervisor();
        service.reviewLeave(first.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(
                key(), "approve", "准"));
        authenticateAsPlatformAdmin();
        // 09-11 落在 09-10..12 内 → 重叠拒绝
        assertThatThrownBy(() -> service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-09-11"),
                        java.time.LocalDate.parse("2099-09-13"), "重叠")))
                .isInstanceOf(ApiException.class);
        // 09-20 不重叠 → 放行
        com.complex.platform.access.staff.StaffLeaveRequestRecord third = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-09-20"),
                        java.time.LocalDate.parse("2099-09-21"), "另一段"));
        assertThat(third.status()).isEqualTo("pending");
    }

    @org.junit.jupiter.api.Test
    void leaveRevokeRequiresEmployeeRequestThenSupervisorApprovalAndKeepsOriginalRecord() {
        // 2026-10-18 操作员裁决：销假改为「本人申请＋主管批准」。只有已批准的请假可申请销假、理由必填、只能对本人的假申请；
        // 申请后（待销假审批）假仍有效；有排班管理权的主管批准后原请假单转「已销假」，审批人与审批意见不变，
        // 撤销后同日期不再计请假、可再次请假；没有定格工资单时不生成补差（BSM L1481）。
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord leave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-09-10"),
                        java.time.LocalDate.parse("2099-09-11"), "事假"));
        assertThatThrownBy(() -> service.requestLeaveRevoke(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "未批准不能申请销假")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        actAsLeaveSupervisor();
        service.reviewLeave(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(
                key(), "approve", "准"));
        authenticateAsPlatformAdmin();
        // 他人（持 staff.leave.submit 的真实员工）不能替本人申请销假。
        String other = "usr_leave_other_" + key();
        StaffTestActors.grant(jdbcTemplate, accessRepository, other, "project_main");
        StaffTestActors.actor(other, "staff", "project_main", null);
        StaffTestActors.alignRowToSession(jdbcTemplate);
        assertThatThrownBy(() -> service.requestLeaveRevoke(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "替别人销假")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PERMISSION_DENIED"));
        assertThat(repository.findLeaveById(leave.id()).orElseThrow().status()).isEqualTo("approved");
        // 本人申请：理由必填。
        authenticateAsPlatformAdmin();
        assertThatThrownBy(() -> service.requestLeaveRevoke(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), " ")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        com.complex.platform.access.staff.StaffLeaveRequestRecord requested = service.requestLeaveRevoke(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "计划取消，已到岗"));
        assertThat(requested.status()).isEqualTo("revoke_requested");
        assertThat(requested.revokeRequestedBy()).isEqualTo("usr_admin");
        assertThat(requested.revokeRequestReason()).isEqualTo("计划取消，已到岗");
        assertThat(requested.revokeRequestedAt()).isNotNull();
        assertThat(requested.revokedBy()).isNull();
        // 主管批准前假仍有效：考勤仍记请假、同日期仍算重叠。
        assertThat(repository.approvedLeaveDates("usr_admin", java.time.LocalDate.parse("2099-09-01"),
                java.time.LocalDate.parse("2099-09-30")))
                .containsExactly(java.time.LocalDate.parse("2099-09-10"), java.time.LocalDate.parse("2099-09-11"));
        assertThat(repository.hasActiveLeaveOverlap("usr_admin", java.time.LocalDate.parse("2099-09-10"),
                java.time.LocalDate.parse("2099-09-11"))).isTrue();
        // 无排班主管权限的真实 staff → 不能批准。
        authenticateAsStaff("usr_norole_leave_" + key(), "mrc_self");
        assertThatThrownBy(() -> service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "无权批准")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PERMISSION_DENIED"));
        authenticateAsPlatformAdmin();
        assertThatThrownBy(() -> service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "cancel", null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        // 由另一名排班主管批准：原「主管批准」的审批人与审批意见必须留在单上，申请人/申请理由与批准人/批准说明另记。
        String supervisor = "usr_leave_sup_" + key();
        StaffTestActors.grant(jdbcTemplate, accessRepository, supervisor, "project_main");
        StaffTestActors.actor(supervisor, "platform_admin", "seed-org", null);
        StaffTestActors.alignRowToSession(jdbcTemplate);
        com.complex.platform.access.staff.StaffLeaveRequestRecord revoked = service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "已到岗属实"));
        assertThat(revoked.status()).isEqualTo("revoked");
        assertThat(revoked.reviewedBy()).as("销假不得覆盖原审批人").isEqualTo("usr_leave_reviewer");
        assertThat(revoked.reviewNote()).as("销假不得覆盖原审批意见").isEqualTo("准");
        assertThat(jdbcTemplate.queryForMap("SELECT reviewed_by, review_note FROM staff_leave_requests WHERE id = ?", leave.id()))
                .containsEntry("reviewed_by", "usr_leave_reviewer").containsEntry("review_note", "准");
        assertThat(revoked.revokeRequestedBy()).isEqualTo("usr_admin");
        assertThat(revoked.revokeRequestReason()).isEqualTo("计划取消，已到岗");
        assertThat(revoked.revokedBy()).isEqualTo(supervisor);
        assertThat(revoked.revokeReason()).isEqualTo("已到岗属实");
        assertThat(revoked.revokedAt()).isNotNull();
        assertThat(repository.findLeaveById(leave.id()).orElseThrow().revokedBy()).isEqualTo(supervisor);
        assertThat(revoked.leaveType()).isEqualTo("personal");
        assertThat(revoked.startDate()).isEqualTo(java.time.LocalDate.parse("2099-09-10"));
        assertThat(revoked.endDate()).isEqualTo(java.time.LocalDate.parse("2099-09-11"));
        assertThat(revoked.reason()).isEqualTo("事假");
        assertThat(repository.findLeaveById(leave.id()).orElseThrow().status()).isEqualTo("revoked");
        assertThatThrownBy(() -> service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "重复销假")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        authenticateAsPlatformAdmin();
        assertThatThrownBy(() -> service.requestLeaveRevoke(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "已销假不能再申请")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        assertThat(repository.approvedLeaveDates("usr_admin", java.time.LocalDate.parse("2099-09-01"),
                java.time.LocalDate.parse("2099-09-30"))).isEmpty();
        assertThat(repository.hasActiveLeaveOverlap("usr_admin", java.time.LocalDate.parse("2099-09-10"),
                java.time.LocalDate.parse("2099-09-11"))).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM staff_payroll_corrections WHERE source_adjustment_id = ?",
                Integer.class, leave.id())).isZero();
    }

    @org.junit.jupiter.api.Test
    void leaveRevokeRequestRejectedKeepsLeaveEffectiveAndCanBeRequestedAgain() {
        // 2026-10-18 操作员裁决：主管驳回销假申请 → 假仍有效（回到已批准，考勤仍记请假），申请留痕保留，本人可再次申请。
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord leave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-12-10"),
                        java.time.LocalDate.parse("2099-12-11"), "事假"));
        actAsLeaveSupervisor();
        service.reviewLeave(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "准"));
        authenticateAsPlatformAdmin();
        service.requestLeaveRevoke(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "计划有变"));
        actAsLeaveSupervisor();
        com.complex.platform.access.staff.StaffLeaveRequestRecord rejected = service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "reject", "当日仍需休假"));
        assertThat(rejected.status()).isEqualTo("approved");
        assertThat(rejected.revokedBy()).isNull();
        assertThat(rejected.revokedAt()).isNull();
        assertThat(rejected.revokeRequestedBy()).as("驳回后申请留痕保留").isEqualTo("usr_admin");
        assertThat(rejected.revokeRequestReason()).isEqualTo("计划有变");
        assertThat(rejected.reviewedBy()).isEqualTo("usr_leave_reviewer");
        assertThat(rejected.reviewNote()).isEqualTo("准");
        assertThat(repository.approvedLeaveDates("usr_admin", java.time.LocalDate.parse("2099-12-01"),
                java.time.LocalDate.parse("2099-12-31")))
                .containsExactly(java.time.LocalDate.parse("2099-12-10"), java.time.LocalDate.parse("2099-12-11"));
        assertThat(repository.hasActiveLeaveOverlap("usr_admin", java.time.LocalDate.parse("2099-12-10"),
                java.time.LocalDate.parse("2099-12-11"))).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM staff_payroll_corrections WHERE source_adjustment_id = ?",
                Integer.class, leave.id())).isZero();
        // 驳回后的假不是待销假审批，主管不能直接销；本人可再次申请。
        assertThatThrownBy(() -> service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", null)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        authenticateAsPlatformAdmin();
        assertThat(service.requestLeaveRevoke(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "再次申请")).status())
                .isEqualTo("revoke_requested");
    }

    @org.junit.jupiter.api.Test
    void leaveRevokeHoldsPayrollEmployeeLockBeforeCheckingLockedMonths() {
        // BSM L1481：销假判「已定格月份」与工资定格（持 staff-payroll:<user> 事务级咨询锁）并发时，销假必须先取同一把锁再查定格月份，
        // 否则 READ COMMITTED 下会出现事假已销、工资照扣且永不补差。@Transactional 用例内事务未提交，锁仍在 pg_locks 可见。
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord leave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-10-10"),
                        java.time.LocalDate.parse("2099-10-11"), "事假"));
        actAsLeaveSupervisor();
        service.reviewLeave(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "准"));
        authenticateAsPlatformAdmin();
        service.requestLeaveRevoke(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest(key(), "计划取消"));
        actAsLeaveSupervisor();
        service.revokeLeave(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "准予销假"));
        Integer held = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_locks
                 WHERE locktype = 'advisory' AND granted AND pid = pg_backend_pid() AND objsubid = 1
                   AND classid::bigint = ((hashtextextended('staff-payroll:usr_admin', 0) >> 32) & 4294967295)
                   AND objid::bigint = (hashtextextended('staff-payroll:usr_admin', 0) & 4294967295)
                """, Integer.class);
        assertThat(held).as("销假事务须持有 staff-payroll:usr_admin 咨询锁").isEqualTo(1);
    }

    @org.junit.jupiter.api.Test
    void leaveRevokeNeedsEmployeeRequestBeforeSupervisorApproval() {
        // 2026-10-18 操作员裁决：销假改为「本人申请＋主管批准」——未经员工本人申请销假的已批准请假，主管不得直接销假。
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord leave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-11-10"),
                        java.time.LocalDate.parse("2099-11-11"), "事假"));
        actAsLeaveSupervisor();
        service.reviewLeave(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "准"));
        actAsLeaveSupervisor();
        assertThatThrownBy(() -> service.revokeLeave(leave.id(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", "未经本人申请直接销假")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        assertThat(repository.findLeaveById(leave.id()).orElseThrow().status()).as("未申请销假的假仍为已批准").isEqualTo("approved");
    }

    @org.junit.jupiter.api.Test
    void v211PayrollLeaveMonthView() {
        // 月结后原件不覆盖；后到奖金形成独立补发。员工只见已定格工资。
        // 请假主管审,通过区间月视图记 leave;月视图六态口径。
        authenticateAsPlatformAdmin();
        String month = "2099-08";

        jdbcTemplate.update("INSERT INTO staff_profiles(id,project_id,user_id,name,company_id,registration_status,status,employment_status,created_at,updated_at) SELECT ?,'project_main','usr_admin','工资算法测试员工','project_main','approved','active','employed',now(),now() WHERE NOT EXISTS(SELECT 1 FROM staff_profiles WHERE user_id='usr_admin')","test_pay_"+key());
        PayrollApprovedCloseFixture.prepare(jdbcTemplate,payrollJson,"usr_admin",month,800000);
        service.addCommission(new com.complex.platform.access.staff.dto.StaffCommissionRequest(
                key(), "usr_admin", month, "manual", null, 120000L, "订位提成"));
        // CG-12：奖惩入账改走 HR 会签＋三级复核链（HrApprovalChainJdbcIntegrationTests），薪资算法用例直接落已生效记录。
        repository.insertPayrollAdjustment("adj_" + key(), "usr_admin", month, "bonus", 50000L, "月度之星", "usr_admin", java.time.Instant.now());
        repository.insertPayrollAdjustment("adj_" + key(), "usr_admin", month, "penalty", 20000L, "迟到3次", "usr_admin", java.time.Instant.now());
        // 事由缺失必须拒绝(钱路留痕硬约束)。
        assertThatThrownBy(() -> service.addPayrollAdjustment(
                new com.complex.platform.access.staff.dto.StaffPayrollAdjustmentRequest(
                        key(), "usr_admin", month, "penalty", 100L, " ")))
                .isInstanceOf(ApiException.class);

        // 月结前员工不可见(拍板:月结后才可见)。
        assertThat(service.listMyPayroll(month).items()).isEmpty();

        PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,"usr_admin",month,"monthly");
        com.complex.platform.access.staff.StaffPayrollStatementRecord statement =
                service.listMyPayroll(month).items().stream()
                        .filter(row -> row.userId().equals("usr_admin")).findFirst().orElseThrow();
        assertThat(statement.baseCent()).isEqualTo(800000L);
        assertThat(statement.commissionCent()).isEqualTo(120000L);
        assertThat(statement.bonusCent()).isEqualTo(50000L);
        assertThat(statement.penaltyCent()).isEqualTo(20000L);
        assertThat(statement.taxCent()).isEqualTo(0L);   // 此算法用例使用已批准0分税额原件；实际核税链另测
        assertThat(statement.totalCent()).isEqualTo(800000L + 120000L + 50000L - 20000L);

        // 补录奖金形成独立补发，原单保持。
        repository.insertPayrollAdjustment("adj_" + key(), "usr_admin", month, "bonus", 10000L, "补录", "usr_admin", java.time.Instant.now());
        PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,"usr_admin",month,"supplemental");
        java.util.List<com.complex.platform.access.staff.StaffPayrollStatementRecord> after =
                service.listMyPayroll(month).items().stream()
                        .filter(row -> row.userId().equals("usr_admin")).toList();
        assertThat(after).hasSize(2);
        assertThat(after.stream().mapToLong(StaffPayrollStatementRecord::totalCent).sum()).isEqualTo(800000L+120000L+60000L-20000L);
        assertThat(after.stream().filter(row->row.id().equals(statement.id())).findFirst().orElseThrow()).isEqualTo(statement);

        // 请假:提交→主管通过→月视图该日=leave。
        com.complex.platform.access.staff.StaffLeaveRequestRecord leave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "annual", java.time.LocalDate.parse("2099-08-10"),
                        java.time.LocalDate.parse("2099-08-11"), "年假"));
        assertThat(leave.status()).isEqualTo("pending");
        actAsLeaveSupervisor();
        service.reviewLeave(leave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(
                key(), "approve", "准"));
        authenticateAsPlatformAdmin();

        // 排班一天(2099-08-05)不打卡=缺勤;请假日=leave;其余无排班=rest。
        seedPublishedShift(new com.complex.platform.access.staff.dto.StaffShiftRequest(
                key(), "usr_admin", java.time.LocalDate.parse("2099-08-05"),
                Instant.parse("2099-08-05T02:00:00Z"), Instant.parse("2099-08-05T10:00:00Z"),
                List.of("sp_p1"), null));
        java.util.List<com.complex.platform.access.staff.StaffAttendanceDayRecord> view =
                service.myAttendanceMonthView(month);
        assertThat(view).hasSize(31);
        java.util.Map<String, java.util.List<String>> byDay = new java.util.LinkedHashMap<>();
        for (com.complex.platform.access.staff.StaffAttendanceDayRecord d : view) {
            byDay.put(d.date().toString(), d.dayStatus());
        }
        assertThat(byDay.get("2099-08-05")).containsExactly("absent");
        assertThat(byDay.get("2099-08-10")).containsExactly("leave");
        assertThat(byDay.get("2099-08-11")).containsExactly("leave");
        assertThat(byDay.get("2099-08-20")).containsExactly("rest");

        // 事假按实际排班工时扣；没有排班的事假日不扣，病假和年假也不扣。
        // 本例仅 8/5 有排班，8/15..16 事假和 8/18 病假均不产生工时扣款。
        com.complex.platform.access.staff.StaffLeaveRequestRecord personalLeave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "personal", java.time.LocalDate.parse("2099-08-15"),
                        java.time.LocalDate.parse("2099-08-16"), "私事"));
        actAsLeaveSupervisor();
        service.reviewLeave(personalLeave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(
                key(), "approve", "准"));
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord sickLeave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "sick", java.time.LocalDate.parse("2099-08-18"),
                        java.time.LocalDate.parse("2099-08-18"), "感冒"));
        actAsLeaveSupervisor();
        service.reviewLeave(sickLeave.id(), new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(
                key(), "approve", "准"));
        authenticateAsPlatformAdmin();

        com.complex.platform.access.staff.StaffPayrollStatementRecord withLeave = service.listMyPayroll(month).items().stream()
                .filter(row -> row.id().equals(statement.id())).findFirst().orElseThrow();
        assertThat(withLeave.leaveDeductionCent()).isZero(); // 事假日期没有排班工时，不按固定月天数扣款；按工时扣款另有回归覆盖。
        assertThat(withLeave.totalCent()).isEqualTo(withLeave.baseCent() + withLeave.commissionCent()
                + withLeave.bonusCent() - withLeave.penaltyCent() - withLeave.leaveDeductionCent()
                - withLeave.taxCent());

        // HP-H11：服务台账不再自动推定劳务税目。完整批准链、金额和锁版由 PayrollTaxVersionJdbcIntegrationTests 覆盖。
        jdbcTemplate.update("INSERT INTO staff_commission_ledger (id,user_id,month,source_type,source_id,amount_cent,created_at) VALUES (?,'usr_admin',?,'service_order','svo_tax',3000000,now())",
                "cml_tax_"+key(),month);
        assertThatThrownBy(()->service.closePayroll(new com.complex.platform.access.staff.dto.StaffPayrollCloseRequest(key(),month)))
                .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("PAYROLL_CONFIRMED_FACTS_REQUIRED"));
        assertThat(service.listMyPayroll(month).items().stream().filter(row->row.id().equals(statement.id())).findFirst().orElseThrow()).isEqualTo(withLeave);
    }

    @org.junit.jupiter.api.Test
    void v214StaffRowsDeriveProjectAndScopedListsExcludeOtherProjects() {
        // P0 租户隔离(V214):员工行数据写入时按员工档案推导 project_id;
        // 主管/后台列表 scoped 查询只见本项目行(null 项目行照 3.2 口径同样不可见)。
        authenticateAsPlatformAdmin();
        StaffProfileRecord staff = approvedProfile(null); // 档案 project_main
        String userId = staff.userId();
        java.time.LocalDate day = java.time.LocalDate.parse("2099-07-01");
        Instant start = Instant.parse("2099-07-01T02:00:00Z");

        // 排班:写入即带员工项目。
        seedPublishedShift(new com.complex.platform.access.staff.dto.StaffShiftRequest(
                key(), userId, day, start, start.plusSeconds(8 * 3600), List.of("sp_p1"), null));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT project_id FROM staff_shift_schedules WHERE user_id = ?", String.class, userId))
                .isEqualTo("project_main");
        assertThat(repository.listShifts(day, null, "project_main"))
                .extracting(StaffShiftRecord::userId).contains(userId);
        assertThat(repository.listShifts(day, null, "prj_other"))
                .extracting(StaffShiftRecord::userId).doesNotContain(userId);

        // 奖惩:写入即带员工项目;usr_admin(无档案)行 project 为 NULL → scoped 不可见。
        repository.insertPayrollAdjustment("adj_" + key(), userId, "2099-07", "bonus", 1000L, "隔离测试", "usr_admin", java.time.Instant.now());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT project_id FROM staff_payroll_adjustments WHERE user_id = ?", String.class, userId))
                .isEqualTo("project_main");

        // 请假(usr_admin 提交,无档案 → project NULL):平台全量可见,任一项目 scoped 均不可见。
        authenticateAsPlatformAdmin();
        com.complex.platform.access.staff.StaffLeaveRequestRecord leave = service.submitLeave(
                new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                        key(), "annual", day, day, "隔离测试"));
        assertThat(repository.listLeaves(null, null, null))
                .extracting(StaffLeaveRequestRecord::id).contains(leave.id());
        assertThat(repository.listLeaves(null, null, "project_main"))
                .extracting(StaffLeaveRequestRecord::id).doesNotContain(leave.id());

        // 薪资单:月结按档案推导 project;scoped 只见本项目员工。
        PayrollApprovedCloseFixture.prepare(jdbcTemplate,payrollJson,userId,"2099-07",500000);
        PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,userId,"2099-07","monthly");
        assertThat(repository.listPayrollStatements("2099-07", null, "project_main"))
                .extracting(StaffPayrollStatementRecord::userId).contains(userId);
        assertThat(repository.listPayrollStatements("2099-07", null, "prj_other"))
                .extracting(StaffPayrollStatementRecord::userId).doesNotContain(userId);

        // 考勤日列表:直插他项目行,scoped 只见本项目。
        jdbcTemplate.update("""
                INSERT INTO staff_attendance_records (id, user_id, punch_type, punched_at, method,
                        judgement, created_at, project_id)
                VALUES (?, ?, 'check_in', '2099-07-01T03:00:00Z', 'manual', 'normal', now(), 'prj_other')
                """, "att_" + key(), userId);
        assertThat(repository.listAttendanceOn(day, "project_main"))
                .extracting(StaffAttendanceRecord::userId).doesNotContain(userId);
        assertThat(repository.listAttendanceOn(day, "prj_other"))
                .extracting(StaffAttendanceRecord::userId).contains(userId);
    }

    @org.junit.jupiter.api.Test
    void idempotencyPreventsDuplicateAdjustmentCommissionAndLeave() {
        // P0 真幂等(2026-07-03):奖惩/提成/请假重复提交=命中重放,不重复入账/建单。
        authenticateAsPlatformAdmin();
        // CG-12：奖惩只发起复核；同幂等键重复提交=命中重放，只建一张复核单 / 一条待入账申请。
        var adjReq = new com.complex.platform.access.staff.dto.StaffPayrollAdjustmentRequest(
                key(), "usr_admin", "2099-06", "bonus", 1000L, "幂等测试奖金");
        var first = service.addPayrollAdjustment(adjReq);
        assertThat(service.addPayrollAdjustment(adjReq).reviewId()).isEqualTo(first.reviewId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_payroll_adjustment_requests WHERE user_id='usr_admin' AND reason='幂等测试奖金'",
                Integer.class)).isEqualTo(1);

        var cmlReq = new com.complex.platform.access.staff.dto.StaffCommissionRequest(
                key(), "usr_admin", "2099-06", "manual", null, 2000L, "幂等测试提成");
        service.addCommission(cmlReq);
        service.addCommission(cmlReq);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_commission_ledger WHERE user_id='usr_admin' AND note='幂等测试提成'",
                Integer.class)).isEqualTo(1);

        var leaveReq = new com.complex.platform.access.staff.dto.StaffLeaveRequest(
                key(), "annual", java.time.LocalDate.parse("2099-06-01"),
                java.time.LocalDate.parse("2099-06-02"), "幂等测试请假");
        com.complex.platform.access.staff.StaffLeaveRequestRecord l1 = service.submitLeave(leaveReq);
        com.complex.platform.access.staff.StaffLeaveRequestRecord l2 = service.submitLeave(leaveReq);
        assertThat(l2.id()).isEqualTo(l1.id());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_leave_requests WHERE reason='幂等测试请假'", Integer.class)).isEqualTo(1);
    }

    @org.junit.jupiter.api.Test
    void failurePathsRecordDeclaredFailureAuditEvents() {
        // P1 审计闭合:失败路径按 openapi x-audit-event-failure 落审计事件后再抛。
        authenticateAsPlatformAdmin();
        assertThatThrownBy(() -> service.addPayrollAdjustment(
                new com.complex.platform.access.staff.dto.StaffPayrollAdjustmentRequest(
                        key(), "usr_admin", "2099-05", "penalty", 100L, " ")))
                .isInstanceOf(ApiException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE event_name='staff.payroll.adjustment_add_failed' AND event_result='failure'",
                Integer.class)).isGreaterThanOrEqualTo(1);

        assertThatThrownBy(() -> service.closePayroll(
                new com.complex.platform.access.staff.dto.StaffPayrollCloseRequest(key(), "not-a-month")))
                .isInstanceOf(ApiException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE event_name='staff.payroll.month_close_failed' AND event_result='failure'",
                Integer.class)).isGreaterThanOrEqualTo(1);

        assertThatThrownBy(() -> service.reviewLeave("lv_missing_" + key(),
                new com.complex.platform.access.staff.dto.StaffLeaveReviewRequest(key(), "approve", null)))
                .isInstanceOf(ApiException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE event_name='staff.leave.review_failed' AND event_result='failure'",
                Integer.class)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void batchShiftsFillWholeWeekAndRollOvernightEndToNextDay() {
        // 2026-08-02 用户拍板:排班员一次排出一周的班,而不是一人一天点一次;
        // 跨零点班只填时段(22:00-06:00),系统看到结束早于开始就把 end_at 顺延到次日;
        // 重复排同一开始时刻=覆盖不新增;天数上限拦手滑。
        authenticateAsPlatformAdmin();
        java.time.ZoneId zone = com.complex.platform.common.LocalZone.ID;
        java.time.LocalDate monday = java.time.LocalDate.of(2099, 8, 3).with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.MONDAY)); // 未来周一

        com.complex.platform.access.staff.dto.StaffShiftBatchResult week = service.batchUpsertShifts(
                new com.complex.platform.access.staff.dto.StaffShiftBatchRequest(
                        key(), List.of("usr_admin"), monday, 7, List.of(),
                        "22:00", "06:00", List.of("sp_point_1"), "夜班周排"));
        assertThat(week.shifts()).hasSize(7);
        assertThat(week.createdCount()).isEqualTo(7);
        assertThat(week.updatedCount()).isZero();
        assertThat(week.publicationStatus()).isEqualTo("pending_review");
        // U16-006：批量提交同样落 staff.shift.submitted（一批一条）。
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM audit_events WHERE event_name='staff.shift.submitted' AND business_id=?",
                Integer.class, week.reviewId())).isEqualTo(1);
        approveShift(week.reviewId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_shift_schedules WHERE user_id='usr_admin' AND work_date BETWEEN ? AND ?",
                Integer.class, java.sql.Date.valueOf(monday), java.sql.Date.valueOf(monday.plusDays(6)))).isEqualTo(7);

        // 核心断言:22:00→06:00 跨零点——开始落当日 22:00,结束落「次日」06:00(所在地日历日)。
        com.complex.platform.access.staff.StaffShiftRecord first = week.shifts().get(0);
        assertThat(first.workDate()).isEqualTo(monday);                    // work_date=班次开始那天
        assertThat(first.startAt()).isEqualTo(monday.atTime(22, 0).atZone(zone).toInstant());
        assertThat(first.endAt()).isEqualTo(monday.plusDays(1).atTime(6, 0).atZone(zone).toInstant());
        assertThat(java.time.LocalDate.ofInstant(first.endAt(), zone)).isEqualTo(monday.plusDays(1));
        assertThat(week.shifts()).allSatisfy(shift ->
                assertThat(java.time.LocalDate.ofInstant(shift.endAt(), zone))
                        .isEqualTo(shift.workDate().plusDays(1)));

        // 同一批再排一次 = 覆盖,不翻倍(唯一键 user_id+start_at 承接)。
        com.complex.platform.access.staff.dto.StaffShiftBatchResult again = service.batchUpsertShifts(
                new com.complex.platform.access.staff.dto.StaffShiftBatchRequest(
                        key(), List.of("usr_admin"), monday, 7, List.of(),
                        "22:00", "06:00", List.of("sp_point_2"), "夜班周排(改点位)"));
        assertThat(again.createdCount()).isZero();
        assertThat(again.updatedCount()).isEqualTo(7);
        approveShift(again.reviewId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_shift_schedules WHERE user_id='usr_admin' AND work_date BETWEEN ? AND ?",
                Integer.class, java.sql.Date.valueOf(monday), java.sql.Date.valueOf(monday.plusDays(6)))).isEqualTo(7);

        // 只勾周一/周三/周五 → 只排 3 天;白班 09:00-18:00 不跨零点,结束当天。
        com.complex.platform.access.staff.dto.StaffShiftBatchResult picked = service.batchUpsertShifts(
                new com.complex.platform.access.staff.dto.StaffShiftBatchRequest(
                        key(), List.of("usr_admin"), monday, 7, List.of(1, 3, 5),
                        "09:00", "18:00", List.of(), "白班"));
        assertThat(picked.shifts()).hasSize(3);
        assertThat(picked.shifts().stream().map(shift -> shift.workDate().getDayOfWeek()).toList())
                .containsExactly(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.WEDNESDAY, java.time.DayOfWeek.FRIDAY);
        assertThat(java.time.LocalDate.ofInstant(picked.shifts().get(0).endAt(), zone)).isEqualTo(monday);

        // 天数上限:32 天被中文文案拒绝,不会手滑生成上万条。
        assertThatThrownBy(() -> service.batchUpsertShifts(
                new com.complex.platform.access.staff.dto.StaffShiftBatchRequest(
                        key(), List.of("usr_admin"), monday, 32, List.of(),
                        "09:00", "18:00", List.of(), null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("1 到 31");

        // 员工列表为空同样拒绝(排班员没选人就点了生成)。
        assertThatThrownBy(() -> service.batchUpsertShifts(
                new com.complex.platform.access.staff.dto.StaffShiftBatchRequest(
                        key(), List.of(" "), monday, 7, List.of(),
                        "09:00", "18:00", List.of(), null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("至少一名员工");
    }

    private String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** 第十八批 GU 段 1027-R1：本人的请假、销假由另一名主管审。 */
    private void actAsLeaveSupervisor() {
        StaffTestActors.grant(jdbcTemplate, accessRepository, "usr_leave_reviewer", "project_main");
        StaffTestActors.actor("usr_leave_reviewer", "platform_admin", "seed-org", null);
        StaffTestActors.alignRowToSession(jdbcTemplate);
    }

    private void authenticateAsPlatformAdmin() {
        AuthService.UserRecord user = new AuthService.UserRecord(
                "usr_admin", "seed-admin", "hash", "platform_admin", "seed-org", null, "active",
                Instant.parse("2026-06-14T00:00:00Z"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                user, "token", List.of(new SimpleGrantedAuthority("ROLE_P0_SMOKE"))));
        StaffTestActors.alignRowToSession(jdbcTemplate); // XM-M001-AF：账号行与会话一致
    }

    private String regclass(String tableName) {
        return jdbcTemplate.queryForObject("SELECT to_regclass('public." + tableName + "')::text", String.class);
    }

    private String currentFlywayVersion() {
        return jdbcTemplate.queryForObject("""
                SELECT version FROM flyway_schema_history WHERE success = true
                 ORDER BY installed_rank DESC LIMIT 1
                """, String.class);
    }

    private List<String> permissionCodes() {
        return jdbcTemplate.queryForList("SELECT permission_code FROM permissions", String.class);
    }
    @org.junit.jupiter.api.Test
    void closePayrollScopedRunOnlyTouchesCallerProjectNeverOtherProjects() {
        authenticateAsPlatformAdmin();
        String month="2099-09",userMain="usr_scope_main_"+key(),userOther="usr_scope_other_"+key();
        jdbcTemplate.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES('prj_other','complex','其他综合体','active',now(),now()) ON CONFLICT(id) DO NOTHING");
        seedProfile("project_main",userMain);seedProfile("prj_other",userOther);
        PayrollApprovedCloseFixture.prepare(jdbcTemplate,payrollJson,userMain,month,300000);
        PayrollApprovedCloseFixture.prepare(jdbcTemplate,payrollJson,userOther,month,700000);
        String hr="scope_hr_"+key(),role="scope_hr_role_"+key();
        accessRepository.createUser(new com.complex.platform.access.AccessUser(hr,hr,"staff","project_main",null,"active",Instant.now()));
        jdbcTemplate.update("INSERT INTO roles(id,role_name,description,data_scope,status,created_at) VALUES(?,?,'工资范围回归','project','active',now())",role,role);
        jdbcTemplate.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,'staff.payroll.manage')",role);
        accessRepository.assignUserRole(hr,role);
        authenticateAsStaff(hr,null);
        PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,userMain,month,"monthly");
        assertThat(statementTotal(month,userMain)).isEqualTo(300000L);
        assertThat(statementExists(month,userOther)).isFalse();
        assertThatThrownBy(()->PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,userOther,month,"monthly"))
            .isInstanceOf(ApiException.class);
        // 平台有范围的经办可办理另一原件；任何范围都不能覆盖已定格工资。
        authenticateAsPlatformAdmin();
        PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,userOther,month,"monthly");
        assertThat(statementTotal(month,userOther)).isEqualTo(700000L);
        assertThatThrownBy(()->PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,userOther,month,"monthly"))
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("PAYROLL_ALREADY_LOCKED"));
        authenticateAsStaff(hr,null);
        var visible=service.listPayroll(month,1,1);
        assertThat(visible.total()).isEqualTo(1);
        assertThat(visible.items()).extracting(StaffPayrollStatementRecord::userId).containsExactly(userMain);
        assertThat(service.listPayroll(month,2,1).items()).isEmpty();
        assertThat(statementTotal(month,userOther)).isEqualTo(700000L);
    }

    private void seedProfile(String projectId, String userId) {
        jdbcTemplate.update("""
                INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id,
                        registration_status, status, created_at, updated_at)
                VALUES (?, ?, NULL, ?, 'scoped', ?, 'approved', 'active', now(), now())
                """, "stf_" + key(), projectId, userId, projectId);
    }

    private boolean statementExists(String month, String userId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM staff_payroll_statements WHERE month = ? AND user_id = ?",
                Integer.class, month, userId) > 0;
    }

    private Long statementTotal(String month, String userId) {
        return jdbcTemplate.queryForObject(
                "SELECT total_cent FROM staff_payroll_statements WHERE month = ? AND user_id = ?",
                Long.class, month, userId);
    }

    // ── BYOD 二期 Wave1(2026-07-19 拍板):本人提成明细 + 本人档案自助 ──

    @org.junit.jupiter.api.Test
    void wave1MyCommissionLinesReturnOwnLinesGroupableBySource() {
        authenticateAsPlatformAdmin();  // currentActor().id() = usr_admin
        String month = "2099-09";
        jdbcTemplate.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at) "
                + "VALUES (?, 'usr_admin', ?, 'service_order', 'svo_1', 60000, '服务点单份额', now())", "cml_" + key(), month);
        jdbcTemplate.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at) "
                + "VALUES (?, 'usr_admin', ?, 'manual', 'm_1', 40000, '订位', now())", "cml_" + key(), month);
        jdbcTemplate.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, created_at) "
                + "VALUES (?, 'usr_other', ?, 'service_order', 'svo_x', 999999, now())", "cml_" + key(), month);

        java.util.List<com.complex.platform.access.staff.StaffCommissionLineRecord> lines =
                service.listMyCommissions(month).items();
        // 只返本人(不含 usr_other 的 999999),两条合计 1000 元。
        assertThat(lines).allMatch(l -> l.amountCent() != 999999L);
        assertThat(lines.stream().mapToLong(
                com.complex.platform.access.staff.StaffCommissionLineRecord::amountCent).sum())
                .isEqualTo(100000L);
        assertThat(lines.stream().map(
                com.complex.platform.access.staff.StaffCommissionLineRecord::sourceType).toList())
                .contains("service_order", "manual");
        // 月份格式校验。
        assertThatThrownBy(() -> service.listMyCommissions("2099/09")).isInstanceOf(ApiException.class);

        jdbcTemplate.update("DELETE FROM staff_commission_ledger WHERE month = ?", month);
    }

    @org.junit.jupiter.api.Test
    void wave1MyProfileSelfViewTokenDerivedOnly() {
        authenticateAsPlatformAdmin();  // usr_admin
        jdbcTemplate.update("DELETE FROM staff_profiles WHERE user_id = 'usr_admin'");
        // 无档案 → not found。
        assertThatThrownBy(() -> service.getMyProfile()).isInstanceOf(ApiException.class);

        seedProfile("prj_self", "usr_admin");
        assertThat(service.getMyProfile().name()).isEqualTo("scoped");

        jdbcTemplate.update("DELETE FROM staff_profiles WHERE user_id = 'usr_admin'");
    }

    @org.junit.jupiter.api.Test
    void approvedStaffGetsSelfServiceRoleAndSeesOnlyOwnRecords() {
        // 既有缺口修复(2026-07-19)回归:审批通过为员工分配 role_staff_self →
        // 真实员工(userType=staff)token 可用 BYOD 自助端点(此前仅 platform_admin 桥可用),且只见本人。

        // 前置:无角色的真实 staff token → 自助端点被拒(证明权限门真实、非默认放行,即修复前的缺口态)。
        authenticateAsStaff("usr_norole_" + key(), "mrc_self");
        assertThatThrownBy(() -> service.listMyShifts())
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("PERMISSION_DENIED"));

        // 审批两名员工 A/B(同商户)。
        authenticateAsPlatformAdmin();
        StaffProfileRecord a = submitRegistration("mrc_self");
        StaffProfileRecord b = submitRegistration("mrc_self");
        String userA = service.reviewRegistration(a.id(),
                new StaffRegistrationReviewRequest(key(), null, "approve", null, "Init-Pass-A-1")).userId();
        String userB = service.reviewRegistration(b.id(),
                new StaffRegistrationReviewRequest(key(), null, "approve", null, "Init-Pass-B-1")).userId();

        // 审批即写 user_roles → role_staff_self。
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_roles WHERE user_id = ? AND role_id = 'role_staff_self'",
                Integer.class, userA)).isEqualTo(1);

        // 为 A/B 各定格一张薪资单 + 各排今天一个班次(走服务方法,避免硬钉表列)。
        String month = "2099-11";
        PayrollApprovedCloseFixture.prepare(jdbcTemplate,payrollJson,userA,month,111000);
        PayrollApprovedCloseFixture.prepare(jdbcTemplate,payrollJson,userB,month,222000);
        for(String employee:List.of(userA,userB))PayrollApprovedCloseFixture.closeWithApprovedZeroTax(jdbcTemplate,payrollJson,payroll,employee,month,"monthly");
        Instant now = Instant.now();
        java.time.LocalDate today = java.time.LocalDate.ofInstant(now, com.complex.platform.common.LocalZone.ID);
        seedPublishedShift(new com.complex.platform.access.staff.dto.StaffShiftRequest(
                key(), userA, today, now.minusSeconds(3600), now.plusSeconds(7 * 3600), List.of(), null));
        seedPublishedShift(new com.complex.platform.access.staff.dto.StaffShiftRequest(
                key(), userB, today, now.minusSeconds(3600), now.plusSeconds(7 * 3600), List.of(), null));

        // 以真实员工 A 的 token:自助端点放行,且只见自己的记录(看不到 B)。
        authenticateAsStaff(userA, "mrc_self");
        assertThat(service.listMyPayroll(month).items())
                .extracting(com.complex.platform.access.staff.StaffPayrollStatementRecord::userId)
                .containsExactly(userA);
        assertThat(service.listMyShifts().items())
                .extracting(com.complex.platform.access.staff.StaffShiftRecord::userId)
                .containsExactly(userA);
    }

    /** 以真实员工(account_type=staff)身份认证:走 role\u2192permission 解析,不再享 platform_admin 桥的通配放行。 */
    private void authenticateAsStaff(String userId, String merchantId) {
        AuthService.UserRecord user = new AuthService.UserRecord(
                userId, "staff_" + userId, "hash", "staff", "project_main", merchantId, "active",
                Instant.parse("2026-07-19T00:00:00Z"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                user, "token", List.of(new SimpleGrantedAuthority("ROLE_STAFF"))));
        StaffTestActors.alignRowToSession(jdbcTemplate); // XM-M001-AF：账号行与会话一致
    }

    @org.junit.jupiter.api.Test
    void d2FixListNoticesNowRequiresNoticeViewPermission() {
        // D② 修复回归:listNotices(待办消息中心列表)此前实现漏 @GuardedAction 守卫 → 任何认证主体可列员工通知;
        // 现已把 staff.notice.view 守卫归位到 listNotices。无角色真实 staff → 被拒。
        authenticateAsStaff("usr_norole_notice_" + key(), "mrc_self");
        assertThatThrownBy(() -> service.listNotices())
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("PERMISSION_DENIED"));
    }

    @org.junit.jupiter.api.Test
    void d2FixUpsertShiftNoLongerRequiresNoticeViewOnlyShiftManage() {
        // D② 修复回归:错扣在 upsertShift 上的 @GuardedAction(staff.notice.view) 已移走 →
        // 排班只需 staff.shift.manage,不再连带要求 notice.view。构造仅持 shift.manage 的真实 staff。
        String mgr = "usr_shiftmgr_" + key();
        accessRepository.createUser(new com.complex.platform.access.AccessUser(
                mgr, "sm_" + key(), "staff", "project_main", null, "active", Instant.now()));
        String roleId = "role_shiftmgr_test_" + key();
        jdbcTemplate.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at) "
                + "VALUES (?, ?, 'shift mgr regression role', 'project', 'active', now())", roleId, "SHIFTMGR_" + key());
        jdbcTemplate.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'staff.shift.manage')", roleId);
        accessRepository.assignUserRole(mgr, roleId);

        reviews.saveDirectSuperior(mgr,"usr_m010_boss","main","usr_admin",Instant.now());
        seedProfile("project_main",mgr);
        authenticateAsStaff(mgr, null);
        Instant now = Instant.now().plusSeconds(86400);
        java.time.LocalDate today = java.time.LocalDate.ofInstant(now, com.complex.platform.common.LocalZone.ID);
        // 有 shift.manage、无 notice.view → 不再被 notice.view 拦,排班成功。
        com.complex.platform.access.staff.StaffShiftRecord saved = service.upsertShift(
                new com.complex.platform.access.staff.dto.StaffShiftRequest(
                        key(), mgr, today, now, now.plusSeconds(7 * 3600), List.of(), null));
        assertThat(saved.userId()).isEqualTo(mgr);
        // U16-006：排班提交成功事件为 operation 级 staff.shift.submitted，不借用 governance.supervisor_review.evaluated。
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM audit_events WHERE event_name='staff.shift.submitted' AND business_id=?",
                Integer.class, saved.id())).isEqualTo(1);
    }

    @org.junit.jupiter.api.Test
    void listProfilesRequiresProfileViewNotReachableBySelfServiceStaff() {
        // 复核发现的同类 authz 漏洞:GET /staff/profiles 实际调 listProfiles(boolean) 重载,
        // 该重载此前漏 @GuardedAction(守卫只加在无参重载、控制器未调它) → 任何认证主体
        // (含仅 role_staff_self 的员工)可列全员档案(含 phoneHash/idDocHash)=PII 泄露。
        authenticateAsPlatformAdmin();
        StaffProfileRecord p = submitRegistration("mrc_self");
        String staffUser = service.reviewRegistration(p.id(),
                new StaffRegistrationReviewRequest(key(), null, "approve", null, "Init-Pass-P-1")).userId();

        // 真实员工(role_staff_self,不含 staff.profile.view)→ 列全员档案被拒。
        authenticateAsStaff(staffUser, "mrc_self");
        assertThatThrownBy(() -> service.listProfiles(false))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("PERMISSION_DENIED"));

        // 平台管理员(通配)→ 成功。
        authenticateAsPlatformAdmin();
        assertThat(service.listProfiles(false)).isNotNull();
    }
}
