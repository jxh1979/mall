package com.complex.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import com.complex.platform.common.LocalZone;
import java.time.ZoneId;
import java.util.TimeZone;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;

// 文件版本：V0.01
class ComplexApiApplicationTests {

    /** 第 870 条：服务器在别的时区时，启动后「今天」也按北京算。 */
    @Test
    void mainSetsDefaultTimeZoneToLocalZone() {
        TimeZone before = TimeZone.getDefault();
        try (var spring = mockStatic(SpringApplication.class)) {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            ComplexApiApplication.main(new String[0]);
            assertThat(ZoneId.systemDefault()).isEqualTo(LocalZone.ID);
        } finally {
            TimeZone.setDefault(before);
        }
    }
}
