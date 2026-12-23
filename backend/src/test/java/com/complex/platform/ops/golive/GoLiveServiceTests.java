package com.complex.platform.ops.golive;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.governance.PlatformService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** 第 1058 条 1058-R2：一项检查出错只算那一项没完成，整页照样打开；名单与检查对不上时起不来。 */
class GoLiveServiceTests {

    private final Map<String, Function<String, List<String>>> checks = new HashMap<>();

    GoLiveServiceTests() {
        GoLiveCatalog.autoKeys().forEach(key -> checks.put(key, project -> List.of()));
    }

    @Test
    void oneBrokenCheckDoesNotTakeThePageDown() {
        checks.put("parking_rates", project -> {
            throw new IllegalStateException("查询出错");
        });
        GoLiveService.Overview view = service().overview("综合体1");

        assertThat(view.items()).hasSize(45);
        assertThat(view.items().stream().filter(item -> "auto".equals(item.mode()) && !"done".equals(item.status())))
                .singleElement().satisfies(item -> {
                    assertThat(item.key()).isEqualTo("parking_rates");
                    assertThat(item.status()).isEqualTo("missing");
                    assertThat(item.missing()).containsExactly("没查成，请联系信息技术");
                });
        assertThat(view.remainingCount()).as("八个人工项加查不成的那一项").isEqualTo(9);
    }

    @Test
    void everyAutoItemMustHaveItsCheck() {
        checks.remove("parking_rates");
        assertThatThrownBy(this::service).isInstanceOf(IllegalStateException.class);
    }

    /** 节假日与工作日日历：11 月以前国家还没公布次年安排，只要求录到当年底；12 月起要到次年底。 */
    @Test
    void calendarsReachTheNextYearOnlyFromDecember() {
        assertThat(GoLiveChecks.calendarYear(LocalDate.of(2027, 3, 1))).isEqualTo(2027);
        assertThat(GoLiveChecks.calendarYear(LocalDate.of(2027, 11, 30))).isEqualTo(2027);
        assertThat(GoLiveChecks.calendarYear(LocalDate.of(2027, 12, 1))).isEqualTo(2028);
    }

    /** 参数上下限分散在十四个页面，每一页都要给得出链接。 */
    @Test
    void parameterBoundsLinkToEveryPageThatHoldsOne() {
        GoLiveCatalog.CatalogItem item = GoLiveCatalog.ITEMS.stream().filter(one -> "parameter_bounds".equals(one.key())).findFirst().orElseThrow();
        assertThat(item.pageIds()).containsExactlyInAnyOrder("ADM-CONT-001", "ADM-STL-001", "ADM-FIN-007", "ADM-FIN-002", "ADM-TKT-004", "ADM-CUS-001",
                "ADM-TKT-001", "ADM-ANA-011", "ADM-GOV-006", "ADM-AMU-003", "ADM-COMP-001", "ADM-GOV-002", "ADM-BAR-007", "ADM-AMU-008");
    }

    private GoLiveService service() {
        AuthorizationService auth = mock(AuthorizationService.class);
        when(auth.requireReachableProject(any(), any(), any())).thenAnswer(call -> call.getArgument(0));
        PlatformService platform = mock(PlatformService.class);
        when(platform.projectExists(any())).thenReturn(true);
        return new GoLiveService(mock(JdbcTemplate.class), auth, platform, null, null, null,
                new AuditedOperationExecutor(null, mock(AuditEventService.class)), mock(AuditDisplayNames.class), new ObjectMapper(),
                List.of(() -> checks));
    }
}
