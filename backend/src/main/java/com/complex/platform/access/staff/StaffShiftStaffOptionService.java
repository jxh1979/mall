package com.complex.platform.access.staff;

// 文件版本：V0.04

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 第十八批 CJ 段第 416 条 416-R1（BSM:1474「主管排班：排到几点几分……主管在手机上也能排。」「由领班直接安排其他工作人员顶班并在系统中记录顶班人员」；
 * BSM:1143「其他公司的人员派驻到某家酒吧工作期间，由该酒吧负责排班、现场考勤和履约调度。」；第十八批裁决 46、71）：排班可选员工——与提交排班、
 * 按周批量排班、安排顶班同一范围判定（{@link StaffService#requireUserInScope}）；商户账号另含派驻到本商户、结束日为空或不早于本店今日营业日的员工
 * （对应提交时的派驻放行，未开始的派驻也列）。不列停岗、离职、已存档与没有账号（未通过登记）的。
 * 第十八批 CW 段第 445 条（PGM:581；第十八批裁决 100）：带 includeInactive 时另列同一范围内停岗、离职、已存档的员工，商户账号另列派驻已结束的
 * （员工状态为空、带派驻已结束标记），供排班与考勤页取名，也让核时查询选得到停岗、离职与派驻已结束的员工（第十八批 ER 段第 561 条）。
 */
@Service
public class StaffShiftStaffOptionService {

    private static final String CODE = "staff.shift.manage";
    private static final String PAYROLL = "staff.payroll.manage";

    /** 可排员工一项：员工账号编号、档案姓名（姓名为空时为编号）与员工状态码（ENUM:240；派驻已结束的为空，只供取名与核时查询）。 */
    public record Option(String userId, String name, String employmentStatus, boolean dispatchEnded) {
    }

    /** 薪酬页员工清单一项；adjustable 为 false 的只供取名与看申诉，录奖惩会被拒。 */
    public record PayrollOption(String userId, String name, String employmentStatus, boolean adjustable) {
    }

    private final JdbcStaffRepository repository;
    private final AuthorizationService authorizationService;
    private final StaffService staffService;
    private final BusinessDayResolver businessDays;

    public StaffShiftStaffOptionService(JdbcStaffRepository repository, AuthorizationService authorizationService,
            StaffService staffService, BusinessDayResolver businessDays) {
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.staffService = staffService;
        this.businessDays = businessDays;
    }

    public List<Option> options(boolean includeInactive) {
        authorizationService.requirePermission(CODE);
        AuthorizationService.ProjectReach reach = staffService.reachOf(CODE);
        String merchant = staffService.staffMerchantScope();
        Map<String, Option> options = new LinkedHashMap<>();
        // ponytail: 逐人调提交时的同一判定（每人二到四次查询），员工上千时改为按可触及项目一次查询。
        for (StaffProfileRecord profile : repository.listProfiles(merchant, includeInactive)) {
            if (includeInactive ? profile.userId() == null : !schedulable(profile)) continue;
            // 范围外的不列，与提交时被拒同口径。
            if (inScope(profile.userId(), reach)) options.putIfAbsent(profile.userId(), option(profile));
        }
        if (merchant != null) {
            LocalDate today = businessDays.merchantBusinessDate(null, merchant, Instant.now());
            for (StaffDispatchRecord dispatch : repository.listDispatches(null, merchant, null)) {
                boolean ended = dispatch.endDate() != null && dispatch.endDate().isBefore(today);
                if (!includeInactive) {
                    if (ended) continue;
                    repository.findProfileByUserId(dispatch.userId()).filter(this::schedulable)
                            .ifPresent(profile -> options.putIfAbsent(profile.userId(), option(profile)));
                    continue;
                }
                // 同一人新旧派驻并存时以在期的为准；已结束的只供取名与核时查询。
                repository.findProfileByUserId(dispatch.userId()).ifPresent(profile -> {
                    if (ended) options.putIfAbsent(profile.userId(), new Option(profile.userId(), option(profile).name(), null, true));
                    else options.put(profile.userId(), option(profile));
                });
            }
        }
        return options.values().stream().sorted(Comparator.comparing(Option::name).thenComparing(Option::userId)).toList();
    }

    /**
     * 第十八批第 563 条（PGM:272；规矩 40「姓名（账号）」）：薪酬页录奖惩选员工、看申诉选员工与各表取名——与提交奖惩同一范围判定
     * （{@link StaffService#requireUserInScope}，staff.payroll.manage），含停岗、离职、已存档的，不含派驻来的（奖惩不认派驻）；
     * 商户账号另列本商户其他经营项目的员工（申诉照看得到、奖惩不能提）。
     */
    public List<PayrollOption> payrollOptions() {
        authorizationService.requirePermission(PAYROLL);
        AuthorizationService.ProjectReach reach = staffService.reachOf(PAYROLL);
        String merchant = staffService.staffMerchantScope();
        Map<String, PayrollOption> options = new LinkedHashMap<>();
        for (StaffProfileRecord profile : repository.listProfiles(merchant, true)) {
            if (profile.userId() == null) continue;
            boolean adjustable = inScope(profile.userId(), reach);
            if (!adjustable && merchant == null) continue;
            Option option = option(profile);
            options.putIfAbsent(option.userId(), new PayrollOption(option.userId(), option.name(), option.employmentStatus(), adjustable));
        }
        return options.values().stream().sorted(Comparator.comparing(PayrollOption::name).thenComparing(PayrollOption::userId)).toList();
    }

    private boolean inScope(String userId, AuthorizationService.ProjectReach reach) {
        try {
            staffService.requireUserInScope(userId, reach);
            return true;
        } catch (ApiException outOfScope) {
            return false;
        }
    }

    private boolean schedulable(StaffProfileRecord profile) {
        return profile.userId() != null && profile.archivedAt() == null
                && !"suspended".equals(profile.employmentStatus()) && !"departed".equals(profile.employmentStatus());
    }

    private static Option option(StaffProfileRecord profile) {
        String name = profile.name() == null || profile.name().isBlank() ? profile.userId() : profile.name();
        return new Option(profile.userId(), name, profile.employmentStatus(), false);
    }
}
