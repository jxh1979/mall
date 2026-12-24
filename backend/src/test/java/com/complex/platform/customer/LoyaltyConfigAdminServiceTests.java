package com.complex.platform.customer;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.customer.dto.BirthdayRuleConfigRequest;
import com.complex.platform.customer.dto.CheckInTierConfigRequest;
import com.complex.platform.customer.dto.MemberLevelConfigRequest;
import com.complex.platform.evidence.AuditEventService;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 会员忠诚度配置服务的租户隔离 + 写路径 project_id 绑定 + DB CHECK 前置校验单测。
 * 第十八批第 12 条：会员等级与生日加倍规则全平台一套，写入须全国范围授权；签到阶梯仍按综合体。
 * 用 Mock AuthorizationService 精确控制 token scope，无需真实 DB/权限授予。
 */
class LoyaltyConfigAdminServiceTests {

    private final CustomerRepository repository = mock(CustomerRepository.class);
    private final AuthorizationService authorization = mock(AuthorizationService.class);
    private final AuditEventService audit = mock(AuditEventService.class);
    private final LoyaltyConfigAdminService service =
            new LoyaltyConfigAdminService(repository, authorization, audit);

    @Test
    void createLevelByNationwideAdminIsGlobal() {
        when(authorization.allowsPlatformScope(any(), any())).thenReturn(true);
        when(repository.saveMemberLevel(any())).thenAnswer(inv -> inv.getArgument(0));

        service.saveMemberLevel(new MemberLevelConfigRequest(null, "gold", "金卡", 2, 5000L, 0L, 9000L, 15000, 10000, 20000, "active"));

        ArgumentCaptor<CustomerMemberLevelRecord> saved = ArgumentCaptor.forClass(CustomerMemberLevelRecord.class);
        org.mockito.Mockito.verify(repository).saveMemberLevel(saved.capture());
        assertThat(saved.getValue().id()).startsWith("member_level_");
        assertThat(saved.getValue().levelCode()).isEqualTo("gold");
    }

    @Test
    void projectScopedAdminCannotWriteNationwideLevel() {
        when(authorization.allowsPlatformScope(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> service.saveMemberLevel(new MemberLevelConfigRequest(
                null, "gold", "金卡", 2, 5000L, 0L, 9000L, 15000, 10000, 20000, "active")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FORBIDDEN"));
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.never()).saveMemberLevel(any());
    }

    @Test
    void updatingLevelWithUnknownIdIsNotFound() {
        when(authorization.allowsPlatformScope(any(), any())).thenReturn(true);
        when(repository.listAllMemberLevels()).thenReturn(java.util.List.of());

        assertThatThrownBy(() -> service.saveMemberLevel(new MemberLevelConfigRequest(
                "member_level_ghost", "gold", "金卡", 2, 5000L, 0L, 9000L, 15000, 10000, 20000, "active")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("未找到");
    }

    @Test
    void birthdayMultiplierMustExceedParity() {
        when(authorization.allowsPlatformScope(any(), any())).thenReturn(true);

        assertThatThrownBy(() -> service.saveBirthdayRule(new BirthdayRuleConfigRequest(
                null, "生日双倍", "birthday_day", 10000, 10000, 30000, "active")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("multiplier_basis_points");
    }

    @Test
    void checkInTierStreakMustBeAtLeastOne() {
        when(authorization.currentProjectScopeQuietly()).thenReturn(Optional.of("prj_A"));
        when(authorization.projectReach(any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(AuthorizationService.ProjectReach.ownOnly("prj_A"));

        assertThatThrownBy(() -> service.saveCheckInTier(new CheckInTierConfigRequest(
                null, "prj_A", 0, 100L, 0L, 500L, "active")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("streak_days");
    }

    @Test
    void saveCheckInTierBindsScopeAndGeneratesId() {
        when(authorization.currentProjectScopeQuietly()).thenReturn(Optional.of("prj_A"));
        // 18E（第 19 条 19-R2）：请求里的项目在可触及范围内才用它；本例只到本人项目
        when(authorization.projectReach(any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(AuthorizationService.ProjectReach.ownOnly("prj_A"));
        when(repository.saveCheckInTier(any())).thenAnswer(inv -> inv.getArgument(0));

        service.saveCheckInTier(new CheckInTierConfigRequest(null, "prj_X", 7, 200L, 0L, 500L, "active"));

        ArgumentCaptor<CustomerCheckInTierRecord> saved = ArgumentCaptor.forClass(CustomerCheckInTierRecord.class);
        org.mockito.Mockito.verify(repository).saveCheckInTier(saved.capture());
        assertThat(saved.getValue().projectId()).isEqualTo("prj_A");
        assertThat(saved.getValue().streakDays()).isEqualTo(7);
    }
}
