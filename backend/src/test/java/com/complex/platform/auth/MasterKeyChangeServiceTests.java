// 文件版本：V0.01
package com.complex.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.auth.JdbcMasterKeyRepository.Status;
import com.complex.platform.auth.MasterKeyChangeService.ChangeRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.ratelimit.RateLimitProperties;
import com.complex.platform.common.ratelimit.RateLimiter;
import com.complex.platform.customer.CustomerOtpVerifier;
import com.complex.platform.entry.FaceVerificationPort;
import com.complex.platform.evidence.AuditEventService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

/** 第十八批 ES 段第 750、752 条：业务密钥名单与缺项（750-R4），更新提醒的到期判断（752-R1，固定时钟）。办理流程见 MasterKeyChangeJdbcIntegrationTests。 */
class MasterKeyChangeServiceTests {

    private static final Instant ACTIVATED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-06-30T00:00:00Z"); // 启用满 180 天

    private final AuthorizationService authorization = mock(AuthorizationService.class);
    private final MasterAuthorityService master = mock(MasterAuthorityService.class);
    private final JdbcMasterKeyRepository keys = mock(JdbcMasterKeyRepository.class);
    private final ServerUsbKey serverUsb = mock(ServerUsbKey.class);
    private final MockEnvironment environment = new MockEnvironment();
    private final MasterKeyChangeService service = new MasterKeyChangeService(authorization, master, keys, serverUsb, mock(SessionIssuer.class),
            mock(CustomerOtpVerifier.class), mock(FaceVerificationPort.class), new RateLimiter(), new RateLimitProperties(),
            mock(AuditEventService.class), environment, mock(PlatformTransactionManager.class));

    @BeforeEach
    void asMaster() {
        when(authorization.isMasterAuthority(any())).thenReturn(true);
    }

    @Test
    void keystoreNamesMatchTheKeysList() throws Exception {
        assertThat(MasterKeyChangeService.KEYSTORE_KEYS).containsExactlyElementsOf(Files.readAllLines(Path.of("../ops/keyvault/keys.list"))
                .stream().filter(line -> !line.isBlank() && !line.startsWith("#")).toList());
    }

    /** 运行配置缺一项业务密钥：直说联系 IT，这次挑战不用掉，也不去碰 U 盘。 */
    @Test
    void stopsBeforeTouchingAnyDriveWhenABusinessKeyIsMissing() {
        MasterKeyChangeService.KEYSTORE_KEYS.stream().skip(1).forEach(name -> environment.setProperty(name, "测试值"));
        assertThatThrownBy(() -> service.change(new ChangeRequest("replace", "c", null, null, null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("MASTER_KEY_VERIFY_FAILED");
                    assertThat(e.getMessage()).contains("联系 IT").doesNotContain("COMPLEX_");
                });
        verify(master, never()).verifyAction(anyString(), anyString(), anyString(), any(), any());
        verifyNoInteractions(serverUsb);
    }

    /** 没配最高权限公钥的环境（开发档）打开办理页：说明没配置，不报系统错误。 */
    @Test
    void saysNotConfiguredWhenThereIsNoKeyAtAll() {
        when(master.requireEnabled()).thenThrow(ApiException.forbidden("MASTER_AUTHORITY_DISABLED", "主授权尚未配置"));
        for (ThrowingCallable call : List.<ThrowingCallable>of(
                service::view, () -> service.setReminder(180, 90, 365), service::acknowledgeReminder)) {
            assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_AUTHORITY_DISABLED"));
        }
    }

    @Test
    void neverRemindsBeforeTheMasterSetsAPeriod() {
        assertThat(reminderAt("2036-01-01T00:00:00Z", status(ACTIVATED, null, null)).due()).isFalse();
    }

    @Test
    void remindsOnceThePeriodIsUp() {
        assertThat(reminderAt(DUE.minusSeconds(1).toString(), status(ACTIVATED, 180, null)).due()).isFalse();
        MasterKeyChangeService.Reminder due = reminderAt(DUE.toString(), status(ACTIVATED, 180, null));
        assertThat(due.due()).isTrue();
        assertThat(due.activeDays()).isEqualTo(180);
    }

    /** 点「知道了」之后再满一个周期才提醒；换了新钥匙从新钥匙启用时重新算。 */
    @Test
    void startsOverAfterAcknowledgingOrChangingTheKey() {
        Instant acknowledged = Instant.parse("2026-07-10T00:00:00Z");
        assertThat(reminderAt("2027-01-05T23:59:59Z", status(ACTIVATED, 180, acknowledged)).due()).isFalse();
        assertThat(reminderAt("2027-01-06T00:00:00Z", status(ACTIVATED, 180, acknowledged)).due()).isTrue();
        Instant replaced = Instant.parse("2026-08-01T00:00:00Z");
        assertThat(reminderAt("2027-01-06T00:00:00Z", status(replaced, 180, acknowledged)).due()).isFalse();
        assertThat(reminderAt("2027-01-28T00:00:00Z", status(replaced, 180, acknowledged)).due()).isTrue();
    }

    private MasterKeyChangeService.Reminder reminderAt(String now, Status status) {
        when(keys.status()).thenReturn(status);
        service.clock = Clock.fixed(Instant.parse(now), ZoneOffset.UTC);
        return service.view().reminder();
    }

    private static Status status(Instant activatedAt, Integer days, Instant remindedAt) {
        return new Status("0000000000000001", activatedAt, null, days, days == null ? null : 90, days == null ? null : 365, remindedAt);
    }
}
