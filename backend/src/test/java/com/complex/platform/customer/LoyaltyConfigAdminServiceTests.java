package com.complex.platform.customer;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.customer.dto.BirthdayRuleConfigRequest;
import com.complex.platform.customer.dto.CheckInTierConfigRequest;
import com.complex.platform.customer.dto.MemberLevelConfigRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.settlement.SettlementConfigScheduledActivationService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 会员忠诚度配置服务的租户隔离 + 写路径 project_id 绑定 + DB CHECK 前置校验单测。
 * 第十八批第 12 条：会员等级与生日加倍规则全平台一套，写入须全国范围授权；签到阶梯仍按综合体。草案、转正、按日生效（1136-R4）见 BusinessConfigVersionProdHttpTests。
 * 用 Mock AuthorizationService 精确控制 token scope，无需真实 DB/权限授予。
 */
class LoyaltyConfigAdminServiceTests {

    private final CustomerRepository repository = mock(CustomerRepository.class);
    private final AuthorizationService authorization = mock(AuthorizationService.class);
    private final AuditEventService audit = mock(AuditEventService.class);
    private final SettlementConfigScheduledActivationService activation = mock(SettlementConfigScheduledActivationService.class);
    private final LoyaltyConfigAdminService service = new LoyaltyConfigAdminService(repository, authorization, audit, activation,
            mock(MemberLevelMultipliers.class), mock(ApplicationEventPublisher.class), mock(com.complex.platform.evidence.AuditDisplayNames.class));

    @BeforeEach
    void seed() {
        when(authorization.currentActor()).thenReturn(new AccessActor("usr_loyalty", "loyalty", "staff", null, null, "active"));
        when(activation.requireNotBeforeToday(any(), any(), any())).thenReturn(LocalDate.of(2026, 12, 1));
    }

    @Test
    void projectScopedAdminCannotWriteLevelOrBirthdayRule() {
        when(authorization.allowsPlatformScope(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> service.saveMemberLevel(new MemberLevelConfigRequest(
                "gold", "金卡", 2, 5000L, 0L, 9000L, 15000, 10000, 20000, "2026-12-01")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FORBIDDEN"));
        assertThatThrownBy(() -> service.saveBirthdayRule(new BirthdayRuleConfigRequest(
                "生日双倍", "birthday_day", 20000, 15000, 30000, "2026-12-01")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FORBIDDEN"));
        verify(repository, never()).saveMemberLevel(any());
        verify(repository, never()).saveBirthdayRule(any());
    }

    @Test
    void birthdayMultiplierMustExceedParity() {
        when(authorization.allowsPlatformScope(any(), any())).thenReturn(true);

        assertThatThrownBy(() -> service.saveBirthdayRule(new BirthdayRuleConfigRequest(
                "生日双倍", "birthday_day", 10000, 10000, 30000, "2026-12-01")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("multiplier_basis_points");
    }

    @Test
    void checkInTierStreakMustBeAtLeastOne() {
        when(authorization.currentProjectScopeQuietly()).thenReturn(Optional.of("prj_A"));
        when(authorization.projectReach(any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(AuthorizationService.ProjectReach.ownOnly("prj_A"));

        assertThatThrownBy(() -> service.saveCheckInTier(new CheckInTierConfigRequest(
                "prj_A", 0, 100L, 0L, 500L, "2026-12-01")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("streak_days");
    }

    @Test
    void saveCheckInTierBindsScopeAndGeneratesId() {
        when(authorization.currentProjectScopeQuietly()).thenReturn(Optional.of("prj_A"));
        // 18E（第 19 条 19-R2）：请求里的项目在可触及范围内才用它；本例只到本人项目
        when(authorization.projectReach(any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(AuthorizationService.ProjectReach.ownOnly("prj_A"));
        List<CustomerCheckInTierRecord> rows = new ArrayList<>();
        when(repository.saveCheckInTier(any())).thenAnswer(inv -> {
            rows.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        when(repository.listCheckInTiersByProject("prj_A")).thenReturn(rows);

        CustomerCheckInTierRecord saved = service.saveCheckInTier(new CheckInTierConfigRequest("prj_X", 7, 200L, 0L, 500L, "2026-12-01"));

        assertThat(saved.id()).startsWith("check_in_tier_");
        assertThat(saved.projectId()).isEqualTo("prj_A");
        assertThat(saved.streakDays()).isEqualTo(7);
    }
}
