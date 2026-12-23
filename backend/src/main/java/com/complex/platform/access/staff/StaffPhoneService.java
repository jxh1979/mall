package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.access.staff.dto.StaffPhoneChangeRequest;
import com.complex.platform.common.PhoneMask;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.gate.GuardedAction;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 FJ 段第 852 条（规矩 81）：在员工档案里换手机号，登录用的号同一笔跟着换；权限与范围同档案页「设为销售岗」。 */
@Service
public class StaffPhoneService {

    private final StaffService staff;
    private final JdbcStaffRepository repository;
    private final StaffLoginNames loginNames;
    private final AuditEventService audit;

    public StaffPhoneService(StaffService staff, JdbcStaffRepository repository, StaffLoginNames loginNames, AuditEventService audit) {
        this.staff = staff;
        this.repository = repository;
        this.loginNames = loginNames;
        this.audit = audit;
    }

    @GuardedAction(permission = "staff.profile.review")
    @Transactional
    public StaffProfileRecord change(String id, StaffPhoneChangeRequest request) {
        StaffProfileRecord profile = staff.requireProfileInScope(id, staff.reachOf("staff.profile.review"));
        String phone = StaffLoginNames.normalize(request.phone());
        String reason = StaffService.requireReason(request.reason());
        // 离职员工不占号：档案照改，复职时再登记
        if (profile.userId() != null && !"departed".equals(profile.employmentStatus())) {
            loginNames.assign(profile.userId(), phone);
        }
        StaffProfileRecord saved = repository.saveProfile(profile.withPhone(phone, Instant.now()));
        audit.recordSuccess("staff.profile.phone_changed", "staff.profile.review", "staff_profile", id, null, null,
                Map.of("before", profile.phone() == null ? "" : PhoneMask.mask(profile.phone()), "after", PhoneMask.mask(phone), "reason", reason));
        return saved;
    }
}
