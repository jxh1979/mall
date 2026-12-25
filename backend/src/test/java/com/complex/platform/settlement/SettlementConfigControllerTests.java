// 文件版本：V0.11
package com.complex.platform.settlement;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.auth.AuthService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.GlobalExceptionHandler;
import com.complex.platform.config.SecurityConfig;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 结算配置中心 controller 鉴权闭合(批0)。
 *
 * <p>集成测试直调仓储绕过了 controller 鉴权层,本 @WebMvcTest 补齐:概览须 settlement.config.view + 平台域;
 * 转正须 settlement.config.manage + 平台域;缺权限 / 非平台主体一律 403(与复用的 AuthorizationService 契约对齐)。
 */
@WebMvcTest(controllers = SettlementConfigController.class)
@Import({com.complex.platform.support.AuthAccessTestConfiguration.class, GlobalExceptionHandler.class, SecurityConfig.class, SettlementConfigControllerTests.TestBeans.class})
@ImportAutoConfiguration({
        SecurityAutoConfiguration.class,
        SecurityFilterAutoConfiguration.class,
        ServletWebSecurityAutoConfiguration.class
})
class SettlementConfigControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthorizationService authorizationService;

    @Autowired
    private SettlementConfigService settlementConfigService;

    @Autowired
    private SettlementConfigWriteService writeService;

    @BeforeEach
    void reset() {
        Mockito.reset(authorizationService, settlementConfigService, writeService);
    }

    /** 概览:校 settlement.config.view + 平台域,返回总览。 */
    @Test
    void overviewRequiresViewPermissionAndPlatformScope() throws Exception {
        when(settlementConfigService.overview()).thenReturn(
                new SettlementConfigService.SettlementConfigOverview(List.of(), 0, List.of(), List.of(), List.of(), List.of(), List.of()));

        mockMvc.perform(get("/api/v1/settlement/config/overview").with(user("admin").roles("P0_SMOKE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pending_draft_count").value(0))
                .andExpect(jsonPath("$.data.commission_notice_periods").isArray());

        verify(authorizationService).requirePermission("settlement.config.view");
        verify(authorizationService).requirePlatformScope();
    }

    /** 非平台主体(商户/外包)访问概览 → 403 PLATFORM_SCOPE_REQUIRED。 */
    @Test
    void overviewForbiddenForNonPlatformScope() throws Exception {
        doThrow(ApiException.forbidden("PLATFORM_SCOPE_REQUIRED", "platform-level data is not accessible"))
                .when(authorizationService).requirePlatformScope();

        mockMvc.perform(get("/api/v1/settlement/config/overview").with(user("admin").roles("P0_SMOKE")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
    }

    /** 转正:缺 settlement.config.manage → 403(高敏动作 fail-closed)。 */
    @Test
    void activateForbiddenWithoutManagePermission() throws Exception {
        when(writeService.requireManageRow("attribution_rule", "mrar_1"))
                .thenThrow(ApiException.forbidden("PERMISSION_DENIED", "missing settlement.config.manage"));

        mockMvc.perform(post("/api/v1/settlement/config/attribution-rules/mrar_1/activate")
                        .with(user("admin").roles("P0_SMOKE")))
                .andExpect(status().isForbidden());

        verify(writeService, Mockito.never()).activateDraft(Mockito.any(), Mockito.any(), Mockito.any());
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        AuthorizationService authorizationService() {
            return Mockito.mock(AuthorizationService.class);
        }

        @Bean
        SettlementConfigService settlementConfigService() {
            return Mockito.mock(SettlementConfigService.class);
        }

        @Bean
        SettlementConfigWriteService settlementConfigWriteService() {
            return Mockito.mock(SettlementConfigWriteService.class);
        }

        @Bean
        DistributionSchemeService distributionSchemeService() {
            return Mockito.mock(DistributionSchemeService.class);
        }

        @Bean
        com.complex.platform.evidence.AuditEventService auditEventService() {
            return Mockito.mock(com.complex.platform.evidence.AuditEventService.class);
        }

        // 第十八批 AW 段 291-R2：内部结算价提交人范围闸（控制器新注入）。
        @Bean
        InternalPriceScope internalPriceScope() {
            return Mockito.mock(InternalPriceScope.class);
        }

        // 第十八批 CR 段第 395 条 395-R1：追溯适用申请（控制器新注入）。
        @Bean
        SettlementConfigRetroService settlementConfigRetroService() {
            return Mockito.mock(SettlementConfigRetroService.class);
        }

        // 第十八批 DH 段第 395 条 E1-RF6：追溯激励审批（控制器新注入）。
        @Bean
        RetroIncentiveService retroIncentiveService() {
            return Mockito.mock(RetroIncentiveService.class);
        }

        // 第十八批 DP 段第 512 条 512-R2：超池审批申请（控制器新注入）。
        @Bean
        PassPoolOverflowService passPoolOverflowService() {
            return Mockito.mock(PassPoolOverflowService.class);
        }

        // 第十八批 DR 段第 622 条 622-R7：营业日读口（控制器新注入）。
        @Bean
        ScopeBusinessDateService scopeBusinessDateService() {
            return Mockito.mock(ScopeBusinessDateService.class);
        }

        // 第十八批 DS 段第 729 条：草案撤回（控制器新注入）。
        @Bean
        ConfigDraftWithdrawService configDraftWithdrawService() {
            return Mockito.mock(ConfigDraftWithdrawService.class);
        }

        @Bean
        AuthService authService() {
            return new AuthService("", "");
        }
    }
}
