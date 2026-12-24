package com.complex.platform.finance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.complex.platform.access.AccessActor;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.dto.RefundAuthorityLimitRequest;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

/**
 * B1d② 退款分级授权按综合体(project)隔离的 JDBC 验证（V174 唯一键含 project_id）：
 * 验 ON CONFLICT 表达式与唯一索引匹配（saveLimit 可幂等 upsert）、不同综合体（及全局）同自然键互不覆盖、
 * listLimits 按 project 过滤（该综合体 + 全局）。第 1136 条起保存只落草案，运行时读取的用例先把草案改成在用。@Transactional 回滚隔离，不污染共享库。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class RefundAuthorizationJdbcIntegrationTests {

    @Autowired
    private RefundAuthorizationRepository repository;

    @Autowired
    private RefundAuthorizationConfigService configService;

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private void inUse(RefundAuthorityLimitRecord limit) {
        jdbc.update("UPDATE refund_authority_limits SET is_draft = FALSE WHERE id = ?", repository.saveLimit(limit).id());
    }

    private RefundAuthorityLimitRecord limit(String subjectId, String projectId, long amount) {
        return new RefundAuthorityLimitRecord(
                "rl_" + subjectId + "_" + (projectId == null ? "global" : projectId),
                "staff", subjectId, "ticket", amount, projectId, "active", null, null);
    }

    @Test
    void limitsPerProjectCoexistAndUpsertIsIdempotentPerNaturalKey() {
        String subjectId = "b1d2_limit_subject";
        // 同 subject/domain，三个 project 槽（P1/P2/全局）应各自独立成行（唯一键含 COALESCE(project_id)）。
        repository.saveLimit(limit(subjectId, "proj_p1", 10_000L));
        repository.saveLimit(limit(subjectId, "proj_p2", 20_000L));
        repository.saveLimit(limit(subjectId, null, 5_000L));
        // 同自然键再 upsert（P1 改额度）→ 仍一行、额度更新（ON CONFLICT DO UPDATE 命中唯一索引）。
        repository.saveLimit(limit(subjectId, "proj_p1", 11_000L));

        List<RefundAuthorityLimitRecord> all = repository.listLimits(null).stream()
                .filter(l -> subjectId.equals(l.subjectId())).toList();
        assertThat(all).hasSize(3);
        assertThat(all).extracting(RefundAuthorityLimitRecord::projectId)
                .containsExactlyInAnyOrder("proj_p1", "proj_p2", null);
        assertThat(all.stream().filter(l -> "proj_p1".equals(l.projectId())).findFirst().orElseThrow().limitAmountCent())
                .isEqualTo(11_000L);

        // listLimits(P1) 只见 P1 + 全局，不见 P2（按综合体隔离 + 全局回退）。
        List<RefundAuthorityLimitRecord> p1 = repository.listLimits("proj_p1").stream()
                .filter(l -> subjectId.equals(l.subjectId())).toList();
        assertThat(p1).extracting(RefundAuthorityLimitRecord::projectId)
                .containsExactlyInAnyOrder("proj_p1", null);
    }

    /** 第 1136 条：同一起用日先后批了两版，旧版停用和新版起用记同一时刻，列表照样先列后批的那一版。 */
    @Test
    void versionsOfTheSameDayListTheLaterApprovedFirst() {
        for (String[] row : List.of(new String[] {"a_old_1136", "inactive", "2026-06-01T10:00:00Z"}, new String[] {"z_new_1136", "active", "2026-06-01T16:00:00Z"})) {
            jdbc.update("INSERT INTO refund_authority_limits(id, subject_type, subject_id, refund_domain, limit_amount_cent, effective_from, status, activated_at, updated_at)"
                    + " VALUES (?, 'staff', 'subject_1136', 'ticket', 100, DATE '2026-06-01', ?, CAST(? AS TIMESTAMPTZ), TIMESTAMPTZ '2026-06-01T16:00:00Z')", (Object[]) row);
        }
        assertThat(repository.listLimits(null)).filteredOn(l -> "subject_1136".equals(l.subjectId()))
                .extracting(RefundAuthorityLimitRecord::id).containsExactly("z_new_1136", "a_old_1136");
    }

    /** 第十八批 ED 段第 893 条（PGM:303）：员工号、综合体号按平台真实格式，编号超过主键列宽时照样能存，两个综合体各落各行。 */
    @Test
    void realLengthKeysKeepOneRowPerProject() {
        String user = "usr_" + java.util.UUID.randomUUID();
        List<String> projects = List.of("project_admin_web_1794000000123_k3f9x2ab", "project_admin_web_1794000050456_p7q1z8cd");
        AccessActor actor = new AccessActor("usr_893", "usr_893", "staff", null, null, "active");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, "token", List.of()));
        String today = LocalDate.now(LocalZone.ID).toString();
        assertThatCode(() -> projects.forEach(project -> configService.upsertLimit(
                new RefundAuthorityLimitRequest("limit-893", "staff", user, "ticket", 10_000L, 0L, 10_000L, project, today), actor.id())))
                .doesNotThrowAnyException();
        for (String project : projects) {
            assertThat(repository.listLimits(project)).filteredOn(l -> user.equals(l.subjectId()))
                    .extracting(RefundAuthorityLimitRecord::projectId).containsExactly(project);
        }
    }

    @Test
    void runtimeFindActiveLimitPicksExactProjectThenGlobalNeverAnotherProject() {
        String subjectId = "aud008_rt_subject";
        inUse(limit(subjectId, "proj_rt_p1", 10_000L));
        inUse(limit(subjectId, "proj_rt_p2", 100L));
        inUse(limit(subjectId, null, 5_000L));   // 全局
        // 精确综合体各自命中，绝不跨到另一综合体（AUD-008 对抗核心）。
        assertThat(repository.findActiveLimit("staff", subjectId, "ticket", "proj_rt_p2")
                .orElseThrow().limitAmountCent()).isEqualTo(100L);
        assertThat(repository.findActiveLimit("staff", subjectId, "ticket", "proj_rt_p1")
                .orElseThrow().limitAmountCent()).isEqualTo(10_000L);
        // 无专属综合体 → 回退全局；无综合体上下文(null) → 只命中全局。
        assertThat(repository.findActiveLimit("staff", subjectId, "ticket", "proj_rt_absent")
                .orElseThrow().limitAmountCent()).isEqualTo(5_000L);
        assertThat(repository.findActiveLimit("staff", subjectId, "ticket", null)
                .orElseThrow().limitAmountCent()).isEqualTo(5_000L);
    }

    @Test
    void runtimeFindActiveLimitWithoutGlobalReturnsEmptyForUnknownProject() {
        String subjectId = "aud008_rt_noglobal";
        inUse(limit(subjectId, "proj_only_p1", 10_000L));
        // 无全局行、目标综合体无行 → 空（默认落复核，最安全）；null 上下文亦空，绝不误命中 proj_only_p1。
        assertThat(repository.findActiveLimit("staff", subjectId, "ticket", "proj_other")).isEmpty();
        assertThat(repository.findActiveLimit("staff", subjectId, "ticket", null)).isEmpty();
    }

    @Test
    void saveLimitReadsBackExactProjectRowNotAnother() {
        String subjectId = "aud008_wb_subject";
        repository.saveLimit(limit(subjectId, "proj_wb_p1", 10_000L));
        RefundAuthorityLimitRecord savedP2 = repository.saveLimit(limit(subjectId, "proj_wb_p2", 100L));
        // 写后读回按完整自然键：拿到刚写的 P2 行，不是既存 P1 行。
        assertThat(savedP2.projectId()).isEqualTo("proj_wb_p2");
        assertThat(savedP2.limitAmountCent()).isEqualTo(100L);
    }
}
