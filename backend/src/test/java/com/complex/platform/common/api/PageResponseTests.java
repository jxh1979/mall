package com.complex.platform.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PageResponseTests {

    @ParameterizedTest
    @ValueSource(ints = {0, 500, 501})
    void allTakesEveryPage(int total) {
        List<Integer> rows = IntStream.range(0, total).boxed().toList();
        assertThat(PageResponse.all(no -> PageResponse.of(rows, no, 500))).isEqualTo(rows);
    }

    /** 取的途中有人删了行：后一页是空的就停，不会一直取。 */
    @Test
    void allStopsAtAnEmptyPage() {
        assertThat(PageResponse.all(no -> new PageResponse<>(no == 1 ? List.of("甲") : List.of(), no, 1, 2))).containsExactly("甲");
    }
}
