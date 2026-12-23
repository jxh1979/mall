// 文件版本：V0.01
package com.complex.platform.support;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

/**
 * 第十八批 ES 段第 750 条 750-R2：有效钥匙登记在库里，而各测试类各配自己的一次性公钥、共用一个库。类前清一次（上次中断留下的），
 * 类后清一次（免得下一个上下文启动时读到本类的钥匙）；清完后首次用到时按本类公钥重新登记。登记在 META-INF/spring.factories，对全部 Spring 测试生效。
 */
public class MasterKeyTableResetListener extends AbstractTestExecutionListener {

    @Override
    public void beforeTestClass(TestContext testContext) {
        resetIfConfigured(testContext.getApplicationContext());
    }

    @Override
    public void afterTestClass(TestContext testContext) {
        if (testContext.hasApplicationContext()) {
            resetIfConfigured(testContext.getApplicationContext());
        }
    }

    private static void resetIfConfigured(ApplicationContext context) {
        String publicKey = context.getEnvironment().getProperty("complex.auth.master.public-key");
        if (publicKey == null || publicKey.isBlank()) {
            return;
        }
        JdbcTemplate jdbc = context.getBeanProvider(JdbcTemplate.class).getIfAvailable();
        if (jdbc != null) { // @WebMvcTest 切片没有数据源
            reset(jdbc);
        }
    }

    /** 清空三张钥匙表；不开测试事务的用例在 @BeforeEach 里调。 */
    public static void reset(JdbcTemplate jdbc) {
        jdbc.update("DELETE FROM master_key_changes");
        jdbc.update("DELETE FROM master_key_profile");
        jdbc.update("DELETE FROM master_authority_keys");
    }
}
