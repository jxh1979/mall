package com.complex.platform.aiprefill;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.analytics.LocalLlmClient;
import com.complex.platform.analytics.LocalLlmJson;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

/** 第 888 条 888-R2（BSM:1634「AI 不可用时，照常由人工填写」）：一次取建议的结果怎么写回批次——减半、停止、归零、不盖掉已确认的行。 */
class AiPrefillServiceTests {

    @Test
    void timeoutHalvesTheCallUntilOneRowIsLeft() {
        PrefillBatch batch = AiPrefillService.applied(batch(6), Set.of("1", "2", "3", "4", "5"), null, "timeout", null);
        assertThat(batch.callSize()).isEqualTo(2);
        assertThat(batch.singleFailures()).isZero();
        assertThat(statuses(batch)).containsOnly("pending");
        batch = AiPrefillService.applied(batch, Set.of("1", "2"), null, "invalid_response", "本机模型");
        assertThat(batch.callSize()).isEqualTo(1);
        batch = AiPrefillService.applied(batch, Set.of("1"), null, "http_500", "本机模型");
        assertThat(statuses(batch)).containsExactly("none", "pending", "pending", "pending", "pending", "pending");
        assertThat(batch.singleFailures()).isEqualTo(1);
        assertThat(batch.model()).isEqualTo("本机模型");
    }

    @Test
    void threeSingleFailuresInARowStopTheRest() {
        PrefillBatch batch = batch(6);
        for (String key : List.of("1", "2")) {
            batch = AiPrefillService.applied(batch, Set.of(key), null, "timeout", null);
        }
        batch = AiPrefillService.applied(batch, Set.of("3"), Map.of("3", suggestion()), null, null);
        assertThat(batch.singleFailures()).as("成功一次就从头数").isZero();
        for (String key : List.of("4", "5")) {
            batch = AiPrefillService.applied(batch, Set.of(key), null, "timeout", null);
            assertThat(statuses(batch).getLast()).isEqualTo("pending");
        }
        batch = AiPrefillService.applied(batch(6), Set.of("1"), null, "timeout", null);
        batch = AiPrefillService.applied(batch, Set.of("2"), null, "timeout", null);
        batch = AiPrefillService.applied(batch, Set.of("3"), null, "timeout", null);
        assertThat(statuses(batch)).containsOnly("none");
    }

    @Test
    void unreachableModelStopsAtOnce() {
        PrefillBatch batch = AiPrefillService.applied(batch(6), Set.of("1", "2", "3", "4", "5"), null, "connect_failed", null);
        assertThat(statuses(batch)).containsOnly("none");
    }

    @Test
    void missingAnswerIsNoSuggestionAndConfirmedRowIsKept() {
        PrefillBatch batch = batch(3).rows(row -> row.rowKey().equals("1") ? row.decided("accept", Instant.parse("2026-12-01T00:00:00Z")) : row);
        batch = AiPrefillService.applied(batch, Set.of("1", "2", "3"), Map.of("1", suggestion(), "2", suggestion()), null, null);
        assertThat(statuses(batch)).containsExactly("none", "suggested", "none");
        assertThat(batch.rows().get(0).value("price_cent")).as("取建议途中人已确认的，不被建议盖掉").isEqualTo(1000L);
        assertThat(batch.rows().get(0).revision()).isEqualTo(1);
        assertThat(batch.rows().get(1).value("price_cent")).isEqualTo(1234L);
        assertThat(batch.rows().get(1).current("price_cent")).isEqualTo(1000L);
    }

    /** 888-R9：取到建议后，模型没提到的候选行从批次去掉，提到的留下；普通行漏答照旧标没有建议。 */
    @Test
    void candidateTheModelDidNotMentionDisappears() {
        PrefillBatch batch = AiPrefillService.applied(checks(candidate("1"), candidate("2"), ticked("3")), Set.of("1", "2", "3"),
                Map.of("1", check("yes", "同岗都勾了")), null, null);
        assertThat(batch.rows()).extracting(PrefillRow::rowKey).containsExactly("1", "3");
        assertThat(statuses(batch)).containsExactly("suggested", "none");
    }

    /** 888-R9：模型连不上时候选行不给页面看、只报个数，也不挡提交。 */
    @Test
    void failedCandidatesAreOnlyCounted() {
        AiPrefillService service = service(AiPrefillService.applied(checks(candidate("1"), candidate("2"), ticked("3")), Set.of("1", "2", "3"),
                null, "connect_failed", null));
        AiPrefillService.BatchView view = service.get("批次一");
        assertThat(view.rows()).extracting(PrefillRow::rowKey).containsExactly("3");
        assertThat(view.missingCount()).isEqualTo(2);
        service.decide("批次一", "3", "accept", Map.of("checked", "no"));
        assertThat(service.submit("批次一").status()).isEqualTo("submitting");
        assertThat(service.submitted("批次一", List.of("3"), "模板一").status()).as("没取到的候选行算已处理").isEqualTo("done");
    }

    /** 888-J40（BSM:1634「全部确认后才能提交」）：还有候选行没问过 AI，不能提交。 */
    @Test
    void pendingCandidatesBlockSubmission() {
        AiPrefillService service = service(checks(candidate("1"), candidate("2"), ticked("3")));
        assertThat(service.get("批次一").rows()).extracting(PrefillRow::rowKey).containsExactly("3");
        assertThat(service.get("批次一").pendingCount()).isEqualTo(3);
        service.decide("批次一", "3", "accept", Map.of());
        assertThatThrownBy(() -> service.submit("批次一")).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.code()).isEqualTo("AI_PREFILL_UNCONFIRMED");
            assertThat(error.getMessage()).isEqualTo("还有 2 条没确认或没问过 AI，全部确认后才能提交");
        });
    }

    /** 再试一次只重取没有建议、还没决定的行；没取到的候选行也重取。 */
    @Test
    void retryAsksOnlyForMissingUndecidedRows() {
        AiPrefillService service = service(checks(candidate("1"), candidate("2"), ticked("3"), ticked("4")));
        scene.answers = Map.of("1", check("yes", "该勾"));
        service.suggest("批次一", false);
        assertThat(stored.rows()).extracting(PrefillRow::rowKey).containsExactly("1", "3", "4");
        service.decide("批次一", "3", "accept", Map.of());
        service.suggest("批次一", true);
        assertThat(scene.asked).containsExactly("4");
    }

    /** 888-R9：模型回了但值全空（像是标题、长期有效）：没有建议，理由照样留给人看，人填的算人手填。 */
    @Test
    void emptySuggestionKeepsItsReasonAndCountsAsHandFilled() {
        AiPrefillService service = service(AiPrefillService.applied(checks(ticked("1")), Set.of("1"),
                Map.of("1", new PrefillRow.Suggestion(Map.of(), "像是标题，请点不要这条")), null, null));
        PrefillRow row = service.get("批次一").rows().getFirst();
        assertThat(row.suggestStatus()).isEqualTo("none");
        assertThat(row.reason()).isEqualTo("像是标题，请点不要这条");
        service.decide("批次一", "1", "accept", Map.of("checked", "no"));
        service.submit("批次一");
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.captor();
        then(audit).should().recordSuccess(eq("ai_prefill.batch.confirmed"), any(), any(), any(), any(), any(), detail.capture());
        assertThat(detail.getValue()).containsEntry("filled_by_hand_count", 1L).containsEntry("as_suggested_count", 0L).containsEntry("total_count", 1);
    }

    /** 888-R9：单选只收可选项里的值——人交别的 400、模型给别的当没有建议；存的是原值和当时的中文名。 */
    @Test
    void singleChoiceTakesOnlyListedValues() {
        AiPrefillService service = service(checks(ticked("1"), ticked("2")));
        scene.answers = Map.of("1", check("no", "用不上"), "2", check("maybe", "拿不准"));
        AiPrefillService.BatchView view = service.suggest("批次一", false);
        assertThat(view.options()).containsExactly(new AiPrefillService.Options("checked", List.of(YES, NO)));
        assertThat(view.rows()).extracting(PrefillRow::suggestStatus).containsExactly("suggested", "none");
        assertThat(view.rows().get(0).value("checked")).isEqualTo(NO);
        assertThat(view.rows().get(1).value("checked")).isEqualTo(YES);
        assertThatThrownBy(() -> service.decide("批次一", "1", "accept", Map.of("checked", "maybe"))).isInstanceOfSatisfying(ApiException.class,
                error -> {
                    assertThat(error.status().value()).isEqualTo(400);
                    assertThat(error.getMessage()).isEqualTo("「勾选」选的不在可选项里，请重新选");
                });
        assertThat(service.decide("批次一", "1", "accept", Map.of("checked", "yes")).unchanged()).as("与现有值相同").isTrue();
        assertThat(service.decide("批次一", "1", "accept", Map.of()).value("checked")).as("没交的字段沿用原值").isEqualTo(YES);
    }

    /** 888-R9：选项后来没了（酒卖空、商户停用），已选的仍显示当时的中文名；批次结束后不再给选项。 */
    @Test
    void chosenLabelSurvivesTheOption() {
        AiPrefillService service = service(checks(ticked("1")));
        service.decide("批次一", "1", "accept", Map.of("checked", "no"));
        scene.options = List.of(YES);
        assertThat(service.get("批次一").rows().getFirst().value("checked")).isEqualTo(NO);
        assertThat(service.get("批次一").options()).hasSize(1);
        assertThat(service.abandon("批次一").options()).isEmpty();
    }

    /** 888-R9：默认的人工最终值核对——必填为空、负数、2 月 30 日、过长文字各 400，中文写明是哪一项；去首尾空格。 */
    @Test
    void defaultAcceptChecksEveryType() {
        PrefillRow row = PrefillRow.fresh("1", null, "一条", List.of(new PrefillRow.Field("name", "名称", "text", true, false, null, null, null),
                new PrefillRow.Field("price", "价格", "amount", false, false, null, null, null),
                new PrefillRow.Field("size", "数量", "number", false, false, null, null, null),
                new PrefillRow.Field("until", "到期日期", "date", false, false, null, null, null)), null);
        PrefillBatch batch = checks(row);
        for (Map.Entry<Map<String, Object>, String> bad : Map.<Map<String, Object>, String>of(Map.of("name", "  "), "请填名称",
                Map.of("name", "酒", "price", -1), "价格须不小于 0、最多两位小数", Map.of("name", "酒", "size", 1.5), "数量须填不小于 0 的整数",
                Map.of("name", "酒", "until", "2026-02-30"), "到期日期须是完整的年月日", Map.of("name", "酒".repeat(201)), "名称最长 200 字").entrySet()) {
            assertThatThrownBy(() -> scene.accept(batch, row, bad.getKey())).as(bad.getValue()).isInstanceOfSatisfying(ApiException.class, error -> {
                assertThat(error.status().value()).isEqualTo(400);
                assertThat(error.getMessage()).isEqualTo(bad.getValue());
            });
        }
        PrefillRow accepted = scene.accept(batch, row, Map.of("name", " 金酒 ", "price", 0, "until", "2026-02-28"));
        assertThat(accepted.value("name")).isEqualTo("金酒");
        assertThat(accepted.value("until")).isEqualTo("2026-02-28");
    }

    /** 888-R9：起始区的文字空的、超长的当场 400；名称比对前统一全半角、空白与大小写。 */
    @Test
    void startTextAndNameComparison() {
        PrefillScene.Start start = new PrefillScene.Start(null, null, Map.of("duties", " 排班 ", "blank", " "));
        assertThat(start.text("duties", "职责说明", 2)).isEqualTo("排班");
        assertThatThrownBy(() -> start.text("blank", "职责说明", 9)).hasMessage("请填写职责说明");
        assertThatThrownBy(() -> start.text("duties", "职责说明", 1)).hasMessage("职责说明最多 1 字");
        assertThat(PrefillScene.plain("Ａbsolut　伏特加 700ML")).isEqualTo("absolut伏特加700ml");
    }

    // ── 夹具 ──

    private static final Map<String, String> YES = PrefillRow.choice("yes", "勾上");
    private static final Map<String, String> NO = PrefillRow.choice("no", "不勾");

    private final CheckScene scene = new CheckScene();
    private final AuditEventService audit = mock(AuditEventService.class);
    private PrefillBatch stored;

    /** 假场景：每行一个必填单选「勾选」。 */
    private static final class CheckScene implements PrefillScene {
        private List<Map<String, String>> options = List.of(YES, NO);
        private Map<String, PrefillRow.Suggestion> answers = Map.of();
        private List<String> asked = List.of();

        @Override
        public String code() {
            return "internal_price";
        }

        @Override
        public String permissionCode(String target) {
            return "demo.submit";
        }

        @Override
        public int callSize() {
            return 5;
        }

        @Override
        public Owner requireAccess(String target) {
            return new Owner(null, null);
        }

        @Override
        public void requireViewable(PrefillBatch batch) {
        }

        @Override
        public List<PrefillRow> rows(Owner owner, String target, Start start) {
            return List.of();
        }

        @Override
        public Map<String, List<Map<String, String>>> choices(PrefillBatch batch) {
            return Map.of("checked", options);
        }

        @Override
        public String systemPrompt() {
            return "";
        }

        @Override
        public String prompt(PrefillBatch batch, List<PrefillRow> rows) {
            asked = rows.stream().map(PrefillRow::rowKey).toList();
            return "";
        }

        @Override
        public Map<String, PrefillRow.Suggestion> parse(PrefillBatch batch, List<PrefillRow> rows, JsonNode content) {
            return answers;
        }

        @Override
        public void requireResult(PrefillBatch batch, PrefillRow row, String resultId) {
        }
    }

    /** 本人在用的服务，批次只放在内存里。 */
    private AiPrefillService service(PrefillBatch batch) {
        stored = batch;
        JdbcAiPrefillBatchRepository repository = mock(JdbcAiPrefillBatchRepository.class);
        given(repository.find(any())).willAnswer(call -> Optional.of(stored));
        given(repository.lock(any(), any())).willAnswer(call -> stored);
        willAnswer(call -> stored = call.getArgument(0)).given(repository).update(any());
        AuthorizationService auth = mock(AuthorizationService.class);
        given(auth.currentActor()).willReturn(new AccessActor("发起人", "发起人", "staff", null, null, "active"));
        LocalLlmClient model = mock(LocalLlmClient.class);
        given(model.suggestJson(any(), any())).willReturn(new LocalLlmJson(true, JsonNodeFactory.instance.objectNode(), null, "假模型"));
        return new AiPrefillService(List.of(scene), repository, model, auth, audit, mock(AuditDisplayNames.class), mock(PlatformTransactionManager.class));
    }

    private static PrefillRow candidate(String key) {
        return PrefillRow.candidate(key, "权限" + key, "权限" + key, List.of(new PrefillRow.Field("checked", "勾选", "choice", true, false, NO, null, NO)), null);
    }

    private static PrefillRow ticked(String key) {
        return PrefillRow.fresh(key, "权限" + key, "权限" + key, List.of(new PrefillRow.Field("checked", "勾选", "choice", true, false, YES, null, YES)), null);
    }

    private static PrefillRow.Suggestion check(String value, String reason) {
        return new PrefillRow.Suggestion(Map.of("checked", value), reason);
    }

    private static PrefillBatch checks(PrefillRow... rows) {
        return batch(1).called(List.of(rows), null, 5, 0);
    }

    private static PrefillRow.Suggestion suggestion() {
        return new PrefillRow.Suggestion(Map.of("price_cent", 1234L), "比上一版略高");
    }

    private static List<String> statuses(PrefillBatch batch) {
        return batch.rows().stream().map(PrefillRow::suggestStatus).toList();
    }

    private static PrefillBatch batch(int size) {
        List<PrefillRow> rows = IntStream.rangeClosed(1, size).mapToObj(i -> PrefillRow.fresh(String.valueOf(i), "条目" + i, "条目" + i,
                List.of(new PrefillRow.Field("price_cent", "内部结算价", "amount", true, false, 1000L, null, 1000L)), null)).toList();
        return new PrefillBatch("批次一", "internal_price", "merchant:甲", "发起人", "甲", null, "reviewing", rows, null, 5, 0, null,
                Instant.parse("2026-12-01T00:00:00Z"), null);
    }
}
