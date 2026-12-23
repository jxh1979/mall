package com.complex.platform.aiprefill;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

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
                Instant.parse("2026-12-01T00:00:00Z"));
    }
}
