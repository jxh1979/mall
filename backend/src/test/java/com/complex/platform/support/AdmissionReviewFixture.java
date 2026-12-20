package com.complex.platform.support;

// 文件版本：V0.03

import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 准入拦截独立提交，必须能读到事前建好的员工和上级。测试外层事务回滚后由用例清理这两类账号。 */
public final class AdmissionReviewFixture {
    private final JdbcTemplate jdbc;
    private final StaffRequestFixture staff;
    private final Set<String> users = new LinkedHashSet<>();

    public AdmissionReviewFixture(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.staff = new StaffRequestFixture(jdbc);
    }

    public RequestPostProcessor applicant(String user, String supervisor, String project, String merchant, String... permissions) {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        RequestPostProcessor operator = tx.execute(status -> {
            var result = staff.staff(user, "staff", project, merchant, permissions);
            reviewer(supervisor, project, merchant);
            jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", user, supervisor);
            return result;
        });
        users.add(user);
        users.add(supervisor);
        return operator;
    }

    /** prod 档用真实网页登录。申请人与主管先独立提交，准入复核才能读到两人的组织关系。 */
    public RequestPostProcessor webApplicant(WebLoginFixture web, String user, String supervisor, String project,
                                             String merchant, String... permissions) {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        RequestPostProcessor operator = tx.execute(status -> {
            try {
                var result = web.staff(user, "staff", project, merchant, permissions);
                web.staff(supervisor, "staff", project, merchant, "governance.supervisor_review.view",
                        "governance.supervisor_review.approve", "governance.supervisor_review.manage");
                jdbc.update("INSERT INTO org_hierarchy(user_id, superior_id) VALUES (?, ?)", user, supervisor);
                return result;
            } catch (Exception error) {
                throw new IllegalStateException("建立退品或反结审批测试账号失败", error);
            }
        });
        users.add(user);
        users.add(supervisor);
        return operator;
    }

    public RequestPostProcessor reviewer(String supervisor, String project, String merchant) {
        return staff.staff(supervisor, "staff", project, merchant, "governance.supervisor_review.view",
                "governance.supervisor_review.approve", "governance.supervisor_review.manage");
    }

    public void clean() {
        for (String id : users) {
            jdbc.update("DELETE FROM org_hierarchy WHERE user_id=?", id);
            jdbc.update("DELETE FROM user_roles WHERE user_id=?", id);
            jdbc.update("DELETE FROM role_permissions WHERE role_id=?", "role_" + id);
            jdbc.update("DELETE FROM roles WHERE id=?", "role_" + id);
            jdbc.update("DELETE FROM access_users WHERE id=?", id);
        }
    }
}
