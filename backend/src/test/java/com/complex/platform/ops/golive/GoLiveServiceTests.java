package com.complex.platform.ops.golive;

// 文件版本：V0.04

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

        assertThat(view.items()).hasSize(46);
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

    /** 参数上下限分散在二十一个页面，每一页都要给得出链接。 */
    @Test
    void parameterBoundsLinkToEveryPageThatHoldsOne() {
        GoLiveCatalog.CatalogItem item = GoLiveCatalog.ITEMS.stream().filter(one -> "parameter_bounds".equals(one.key())).findFirst().orElseThrow();
        assertThat(item.pageIds()).containsExactlyInAnyOrder("ADM-CONT-001", "ADM-STL-001", "ADM-FIN-007", "ADM-FIN-002", "ADM-TKT-004", "ADM-CUS-001",
                "ADM-TKT-001", "ADM-ANA-011", "ADM-GOV-006", "ADM-AMU-003", "ADM-COMP-001", "ADM-GOV-002", "ADM-BAR-007", "ADM-AMU-008",
                "ADM-CUS-005", "ADM-OPS-003", "ADM-STF-002", "ADM-ENE-001", "ADM-FIN-004", "ADM-AMU-001", "ADM-ANA-003");
    }

    /** 1091-R1、R2、R5～R7：核对内容加了，去填写的页面也要跟着加。 */
    @Test
    void widenedItemsLinkToWhereTheNewPartsAreFilled() {
        Map<String, List<String>> pages = Map.of("entitlement_prices", List.of("ADM-STL-003", "ADM-STL-001"), "work_phones", List.of("ADM-TER-002", "ADM-TER-003"),
                "alarm_deadlines", List.of("ADM-FAC-001", "ADM-MER-001"), "holidays", List.of("ADM-ANA-003", "ADM-GOV-008"),
                "tax_and_invoice", List.of("ADM-FIN-010", "ADM-STL-002", "ADM-STL-001"));
        assertThat(GoLiveCatalog.ITEMS.stream().filter(one -> pages.containsKey(one.key())))
                .hasSize(5).allSatisfy(one -> assertThat(one.pageIds()).as(one.key()).containsExactlyElementsOf(pages.get(one.key())));
        assertThat(GoLiveCatalog.ITEMS.stream().filter(one -> "route_fees".equals(one.key())).findFirst().orElseThrow().name()).isEqualTo("通路费和销售渠道费");
    }

    /** 1135-R7、1136-R7、1139-R5：哪些设置要有全部项目范围的人办、哪些存完还要另一人转正，去填的人看名单就得知道。 */
    @Test
    void whereTextNamesTheNationwideSettingsAndTheSecondPerson() {
        assertThat(where("approval_permissions")).contains("结算配置的全国默认与付账日", "退款额度", "节假日等经营参数", "终端开关和工作手机白名单", "「可以查看全部项目」");
        assertThat(where("holidays")).contains("要有全部项目范围的人填");
        assertThat(where("parameter_bounds")).contains("账单异议期、生效日期范围");
        assertThat(List.of("member_levels", "refund_limits", "parameter_bounds")).allSatisfy(key -> assertThat(where(key))
                .contains("提交后由另一位同事在「结算配置中心」复核转正，最高权限本人提交即生效"));
    }

    private static String where(String key) {
        return GoLiveCatalog.ITEMS.stream().filter(one -> key.equals(one.key())).findFirst().orElseThrow().where();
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
