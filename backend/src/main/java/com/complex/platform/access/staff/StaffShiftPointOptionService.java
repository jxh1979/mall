package com.complex.platform.access.staff;

// 文件版本：V0.03

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 BL 段第 390 条 390-R1（BSM:1474「主管排班：排到几点几分，可指定当天工作点位（比如某个服务区、某片保洁区域）」；
 * BSM:1077「主责服务提供人按当日该场次排班指派到该卡座」）：排班可选点位——只列启用中的空间，范围按排班员：最高权限与平台管理员全部
 * （第十八批裁决 71），挂商户（含派驻到一家酒吧）的取本商户名下，其余取 staff.shift.manage 可触及项目下的。
 * 第十八批 CW 段第 445 条：带 includeInactive 时同一范围另含已停用的空间，供排班表、考勤表取名。
 */
@Service
public class StaffShiftPointOptionService {

    private static final String CODE = "staff.shift.manage";
    private static final String ACTIVE = "SELECT id, space_name FROM spaces WHERE status = 'active'";
    private static final String ORDER = " ORDER BY space_name, id";
    private static final RowMapper<Option> ROW = (rs, n) -> new Option(rs.getString("id"), rs.getString("space_name"));

    /** 可选点位一项。 */
    public record Option(String id, String spaceName) {
    }

    /** 第 1344 条 1344-R1（PGM:287）：我的班次一行，另带各点位名称（与 point_space_ids 同序，查不到的为空）与夜班值班所在综合体名称。 */
    public record MyShift(@JsonUnwrapped StaffShiftRecord shift, List<String> pointSpaceNames, String nightDutyProjectName) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorizationService;

    public StaffShiftPointOptionService(NamedParameterJdbcTemplate jdbc, AuthorizationService authorizationService) {
        this.jdbc = jdbc;
        this.authorizationService = authorizationService;
    }

    /** 1344-R1：给本人班次取名，只取这些班次自己写着的点位与综合体；停用的也取得到。 */
    public List<MyShift> named(List<StaffShiftRecord> shifts) {
        Map<String, String> spaces = names("SELECT id, space_name AS name FROM spaces WHERE id IN (:ids)",
                shifts.stream().filter(shift -> shift.pointSpaceIds() != null).flatMap(shift -> shift.pointSpaceIds().stream()).toList());
        Map<String, String> projects = names("SELECT id, name FROM projects WHERE id IN (:ids)",
                shifts.stream().map(StaffShiftRecord::nightDutyProjectId).filter(Objects::nonNull).toList());
        return shifts.stream().map(shift -> new MyShift(shift,
                shift.pointSpaceIds() == null ? null : shift.pointSpaceIds().stream().map(spaces::get).toList(),
                projects.get(shift.nightDutyProjectId()))).toList();
    }

    private Map<String, String> names(String sql, List<String> ids) {
        Map<String, String> names = new HashMap<>();
        if (!ids.isEmpty()) {
            jdbc.query(sql, Map.of("ids", ids), (RowCallbackHandler) rs -> names.put(rs.getString("id"), rs.getString("name")));
        }
        return names;
    }

    public List<Option> options(boolean includeInactive) {
        authorizationService.requirePermission(CODE);
        String select = includeInactive ? "SELECT id, space_name FROM spaces WHERE TRUE" : ACTIVE;
        AccessActor actor = authorizationService.currentActor();
        if (authorizationService.isMasterAuthority(actor) || authorizationService.isPlatformAdmin(actor)) {
            return jdbc.query(select + ORDER, ROW);
        }
        Optional<String> merchant = authorizationService.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            return jdbc.query(select + " AND merchant_id = :merchant_id" + ORDER, Map.of("merchant_id", merchant.get()), ROW);
        }
        Set<String> projects = authorizationService.projectReach(actor, CODE).organizationIds();
        if (projects.isEmpty()) {
            return List.of();
        }
        return jdbc.query(select + " AND project_id IN (:project_ids)" + ORDER, Map.of("project_ids", projects), ROW);
    }
}
