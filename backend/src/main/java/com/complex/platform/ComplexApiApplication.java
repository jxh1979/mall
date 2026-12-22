package com.complex.platform;

import com.complex.platform.common.LocalZone;
import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class ComplexApiApplication {

    public static void main(String[] args) {
        // 第 870 条：服务器不一定在北京时区。不写时区的取「今天」、定时作业钟点与库里的 CURRENT_DATE 都跟 JVM 默认时区走。
        TimeZone.setDefault(TimeZone.getTimeZone(LocalZone.ID));
        SpringApplication.run(ComplexApiApplication.class, args);
    }
}
