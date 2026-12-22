package com.complex.platform.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;

// 文件版本：V0.01
/** 第 854、873 条：正式配置里定时作业与启动检查要的开关都已打开，一个慢作业不挡别的作业。 */
class ProductionConfigTests {

    private static final Pattern JOB_SWITCH = Pattern.compile("[\\w.-]+\\.scheduled\\.enabled");

    @Test
    void everyScheduledJobSwitchInSourceIsOnInProduction() throws IOException {
        Properties prod = productionConfig();
        TreeSet<String> switches = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                JOB_SWITCH.matcher(Files.readString(file)).results().forEach(match -> switches.add(match.group()));
            }
        }
        assertThat(switches).contains("settlement.monthly.scheduled.enabled");
        assertThat(switches).filteredOn(name -> !"true".equals(prod.getProperty(name))).isEmpty();
    }

    /** 安装脚本写的 complex.env 里没有这个开关，新装的机器只靠正式配置起得来。 */
    @Test
    void refundAuthorizationGuardPassesWithProductionConfigAlone() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new PropertiesPropertySource("prod", productionConfig()));
        assertThatCode(() -> new RefundTieredAuthorizationProductionGuard(environment)).doesNotThrowAnyException();
    }

    /** 操作员 2026-12-22：通票月结在正式环境自动入账。只写在机器上的 complex.env 里，升级重写后会悄悄关掉。 */
    @Test
    void monthlySettlementPostsAutomaticallyInProduction() {
        assertThat(productionConfig().getProperty("settlement.monthly.posting.enabled")).isEqualTo("true");
    }

    @Test
    void slowJobDoesNotHoldUpOtherJobs() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(Scheduling.class)
                .run(context -> {
                    TaskScheduler scheduler = context.getBean(TaskScheduler.class);
                    CountDownLatch slow = new CountDownLatch(1);
                    CountDownLatch other = new CountDownLatch(1);
                    scheduler.schedule(() -> {
                        try {
                            slow.await();
                        } catch (InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                        }
                    }, Instant.now());
                    scheduler.schedule(other::countDown, Instant.now());
                    try {
                        assertThat(other.await(5, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        slow.countDown();
                    }
                });
    }

    private static Properties productionConfig() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-prod.yml"));
        return yaml.getObject();
    }

    @Configuration
    @EnableScheduling
    static class Scheduling {
    }
}
