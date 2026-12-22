package com.complex.platform.evidence;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.security.ExportFileService;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 条目4 操作留痕跨对象查询/导出（audit_events）。供审计只读角色按业务对象/操作人/事件名/时间范围跨对象搜索、导出。
 * 与 evidence/events（证据事件、按对象时间线已 UNION audit_events）互补：本控制器解决"跨对象批量"查询入口。
 */
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController implements ExportFileService.Source {

    private final AuditEventService service;
    private final AuthorizationService authorizationService;
    private final ExportFileService exportFiles;
    private final AuditLabels labels;
    private final AuditDisplayNames displayNames;
    private final AuditBusinessNames businessNames;

    public AuditController(AuditEventService service, AuthorizationService authorizationService, ExportFileService exportFiles,
            AuditLabels labels, AuditDisplayNames displayNames, AuditBusinessNames businessNames) {
        this.service = service;
        this.authorizationService = authorizationService;
        this.exportFiles = exportFiles;
        this.labels = labels;
        this.displayNames = displayNames;
        this.businessNames = businessNames;
    }

    /** 第十八批 AN 段第 227 条 227-R2：操作日志视图显示用的业务类型、操作人类型、事件名与权限中文名，每节「码、中文名」列表。 */
    public record AuditLabelsResponse(List<AuditLabels.AuditLabel> businessTypes, List<AuditLabels.AuditLabel> actorTypes,
            List<AuditLabels.AuditLabel> eventNames, List<AuditLabels.AuditLabel> permissions) {
    }

    /**
     * 第十八批 AN 段第 227 条 227-R2（PGM:287「……字段名、状态、枚举取值……必须全部为中文……」）：读标签字典，权限取权限表里各权限（含已停用，第十八批裁决 98 推出项 3）的中文名，
     * 再并入字典里权限表没有的权限状态与伪码（登录、无需员工权限等）。只读字典，不落留痕（不走 AccessService.listPermissions，那会落查看权限留痕）。
     */
    @GetMapping("/labels")
    public ApiResponse<AuditLabelsResponse> labels() {
        authorizationService.requirePermission("audit.operation_log.view");
        return ApiResponse.ok(new AuditLabelsResponse(labels.list("business_types"), labels.list("actor_types"),
                labels.list("event_names"),
                permissionNames().entrySet().stream().map(entry -> new AuditLabels.AuditLabel(entry.getKey(), entry.getValue())).toList()));
    }

    /**
     * 权限中文名：先放字典里权限表没有的权限状态与伪码，再以权限表里各权限的中文名覆盖（标签接口与操作留痕导出共用，第十八批 CU 段 428-R1）。
     * 已停用（retired）的权限照写原名、只作显示（第十八批裁决 98 推出项 3，规矩 19「写清楚」）。
     */
    private Map<String, String> permissionNames() {
        Map<String, String> permissions = new TreeMap<>();
        labels.list("extra_permissions").forEach(label -> permissions.put(label.code(), label.name()));
        permissions.putAll(displayNames.permissions());
        return permissions;
    }

    /**
     * 第十八批 EQ 段第 542、544 条：操作留痕查询的行＝留痕各字段平铺，另带操作人的员工档案姓名（规矩 40「姓名（账号）」由页面拼，没有档案的为空）与
     * 业务对象整段显示文字（见 AuditBusinessNames，取不到的为空）。
     */
    public record OperationEventRow(@JsonUnwrapped AuditEvent event, String actorName, String businessName) {
    }

    /** 第十八批 EQ 段第 541 条 541-R1（PGM:682「内部稽核可查看本综合体全部数据」）：按页取、带总数，page 从 1 起，size 夹在 1～200。 */
    @GetMapping("/operation-events")
    public ApiResponse<PageResponse<OperationEventRow>> queryOperationEvents(
            @RequestParam(name = "business_type", required = false) String businessType,
            @RequestParam(name = "business_id", required = false) String businessId,
            @RequestParam(name = "actor_id", required = false) String actorId,
            @RequestParam(name = "event_name", required = false) String eventName,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        authorizationService.requirePermission("audit.operation_log.view");
        // 第十八批 BA 段第 324 条 324-R1：读范围见 AuditEventService.ReadScope。
        AuditEventService.ReadScope scope = AuditEventService.ReadScope.of(authorizationService, "audit.operation_log.view");
        PageResponse<AuditEvent> events = service.searchOperationEventsPage(businessType, businessId, actorId, eventName,
                parseInstant(from), parseInstant(to), page, size, scope.merchantId(), scope.projectIds());
        Map<String, String> staffNames = displayNames.staffNames(ids(events.items(), AuditEvent::actorId));
        Map<UUID, String> objects = businessNames.names(events.items());
        return ApiResponse.ok(new PageResponse<>(events.items().stream()
                .map(event -> new OperationEventRow(event, staffNames.get(event.actorId()), objects.get(event.id()))).toList(),
                events.page(), events.pageSize(), events.total()));
    }

    @GetMapping("/operation-events/export")
    @com.complex.platform.access.ConsumesSingleUseGrant("audit.operation_log.export") // M723：导出导一次扣一次（操作员 2026-10-03）
    public ResponseEntity<byte[]> exportOperationEvents(
            @RequestParam(name = "business_type", required = false) String businessType,
            @RequestParam(name = "business_id", required = false) String businessId,
            @RequestParam(name = "actor_id", required = false) String actorId,
            @RequestParam(name = "event_name", required = false) String eventName,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to) {
        // 第十八批 N 段第 124 条 124-R6（PGM:683「审计人员查看或导出敏感信息（……完整操作记录导出）需先经审批并全程留痕。」、PGM:685
        // 「导出须单独授权、逐次留痕」）：导出成功落 audit.operation_log.exported（business_id 导出文件编号），权限或取数失败落
        // audit.operation_log.export_failed；写法同 FinanceService.exportArApItems。
        try {
            authorizationService.requirePermission("audit.operation_log.export");
            // 第 23 条 23-R3（PGM:687）：只交出服务端生成的带密码、带暗纹的 PDF。
            ExportFileService.Table table = operationEventsTable("audit.operation_log.export", businessType, businessId, actorId, eventName,
                    from, to);
            ExportFileService.ExportFile file = exportFiles.create("audit_operation_events", table.title(), table.filters(), table.columns(),
                    table.rows());
            service.recordSuccess("audit.operation_log.exported", "audit.operation_log.export", "export_file", file.id(), null, null,
                    Map.of("row_count", table.rows().size()));
            return file.response();
        } catch (RuntimeException error) {
            service.recordFailure("audit.operation_log.export_failed", "audit.operation_log.export", "export_file", null, null, null,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
            throw error;
        }
    }

    @Override
    public String exportType() {
        return "audit_operation_events";
    }

    /** 第 23 条 23-R4 可编辑版重取：同查看操作留痕（audit.operation_log.view，商户范围按当前账号），不再要导出权限。 */
    @Override
    public ExportFileService.Table viewTable(Map<String, Object> filters) {
        authorizationService.requirePermission("audit.operation_log.view");
        return operationEventsTable("audit.operation_log.view", text(filters, "business_type"), text(filters, "business_id"), text(filters, "actor_id"),
                text(filters, "event_name"), text(filters, "from"), text(filters, "to"));
    }

    private static String text(Map<String, Object> filters, String key) {
        Object value = filters.get(key);
        return value == null ? null : value.toString();
    }

    /**
     * 按筛选取操作留痕（范围按当前账号与入口权限码，第十八批 BA 段第 324 条 324-R1）；导出记录 filters 记筛选参数与取数所按的商户、项目范围。
     * 第十八批裁决 98②（操作员选「全部导出」）：不设条数上限，按筛选全部导出，照应收应付台账、开票清单导出每批 200 条分批取全——按发生时间倒序、
     * 同刻按主键接着上一批最后一条往下取，不重不漏；导出记录 filters 不记条数。
     */
    private ExportFileService.Table operationEventsTable(String permissionCode, String businessType, String businessId, String actorId,
            String eventName, String from, String to) {
        AuditEventService.ReadScope scope = AuditEventService.ReadScope.of(authorizationService, permissionCode);
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("business_type", businessType);
        filters.put("business_id", businessId);
        filters.put("actor_id", actorId);
        filters.put("event_name", eventName);
        filters.put("from", from);
        filters.put("to", to);
        filters.put("merchant_id", scope.merchantId());
        filters.put("project_ids", scope.projectIds() == null ? null : new java.util.TreeSet<>(scope.projectIds()));
        // 第十八批 CM 段第 372 条第 2 段 372-S2-R1（PGM:686 导出记录记下导出内容范围与筛选条件）：记下取数所按的外审数据时段。
        filters.put("data_window", com.complex.platform.access.AuditDataWindow.current().map(com.complex.platform.access.AuditDataWindow::label).orElse(null));
        Map<String, String> eventNames = labelNames("event_names");
        Map<String, String> actorTypes = labelNames("actor_types");
        Map<String, String> businessTypes = labelNames("business_types");
        Map<String, String> permissions = permissionNames();
        List<List<String>> rows = new ArrayList<>();
        AuditEvent last = null;
        do {
            List<AuditEvent> batch = service.searchOperationEventsAfter(businessType, businessId, actorId, eventName, parseInstant(from),
                    parseInstant(to), last, EXPORT_BATCH, scope.merchantId(), scope.projectIds());
            Map<String, String> staffNames = displayNames.staffNames(ids(batch, AuditEvent::actorId));
            Map<String, String> merchantNames = displayNames.merchantNames(ids(batch, AuditEvent::merchantId));
            Map<UUID, String> objects = businessNames.names(batch);
            batch.forEach(event -> rows.add(exportRow(event, eventNames, actorTypes, permissions, businessTypes, staffNames, merchantNames, objects)));
            last = batch.size() < EXPORT_BATCH ? null : batch.get(batch.size() - 1);
        } while (last != null);
        return new ExportFileService.Table("操作留痕", filters, EXPORT_COLUMNS, rows);
    }

    private static final int EXPORT_BATCH = 200;

    private static Set<String> ids(List<AuditEvent> events, Function<AuditEvent, String> field) {
        return events.stream().map(field).filter(Objects::nonNull).collect(Collectors.toSet());
    }

    private Map<String, String> labelNames(String section) {
        Map<String, String> names = new HashMap<>();
        labels.list(section).forEach(label -> names.put(label.code(), label.name()));
        return names;
    }

    private static final List<String> EXPORT_COLUMNS = List.of("发生时间", "事件名称", "结果", "操作人类型", "操作人", "终端", "权限",
            "业务类型", "业务编号", "请求编号", "商户");
    private static final DateTimeFormatter EXPORT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(LocalZone.ID);

    /**
     * 第十八批 CU 段第 428 条 428-R1（PGM:287「……导出文件表头与内容……必须全部为中文……可以不用中文的只有四样，没有第五样：单据号、设备编号、二维码内容、
     * 系统内部标识符。」）：事件名称、结果、操作人类型、终端、权限、业务类型写中文名，未登记的事件名写「其他操作」、其余写「其他」；
     * 请求编号照原样，原值为空的照旧留空。第十八批 EQ 段第 544 条 544-R1：业务编号写业务对象的名字、原编号括在后面，取不到名字的照写编号
     * （见 AuditBusinessNames）。第十八批裁决 98 推出项 4、5（已-15「改成店名、人名」）：操作人有员工档案的写「姓名（账号）」，
     * 没有的（含客人等外部人员）照写编号；商户写商户名称，查不到照写编号。
     */
    private static List<String> exportRow(AuditEvent event, Map<String, String> eventNames, Map<String, String> actorTypes,
            Map<String, String> permissions, Map<String, String> businessTypes, Map<String, String> staffNames,
            Map<String, String> merchantNames, Map<UUID, String> objects) {
        String staff = event.actorId() == null ? null : staffNames.get(event.actorId());
        String store = event.merchantId() == null ? null : merchantNames.get(event.merchantId());
        return Arrays.asList(event.occurredAt() == null ? null : EXPORT_TIME.format(event.occurredAt()),
                name(eventNames, event.eventName(), "其他操作"), resultName(event.eventResult()),
                name(actorTypes, event.actorType(), "其他"), staff == null ? event.actorId() : staff + "（" + event.actorId() + "）",
                terminalName(event.terminal()), name(permissions, event.permissionCode(), "其他"),
                name(businessTypes, event.businessType(), "其他"), objects.getOrDefault(event.id(), event.businessId()), event.requestId(),
                store == null ? event.merchantId() : store);
    }

    private static String name(Map<String, String> names, String code, String other) {
        return code == null || code.isBlank() ? code : names.getOrDefault(code, other);
    }

    // 结果与终端用 switch 不用 Map 字面量：verify-admin-result-labels 把 Controller 文件里的 Map 字面量键当响应键核中文名。
    private static String resultName(String code) {
        return code == null || code.isBlank() ? code : switch (code) {
            case "success" -> "成功";
            case "failure" -> "失败";
            default -> "其他";
        };
    }

    /** PGM:745「受控的十一类终端：……」原词。 */
    private static String terminalName(String code) {
        return code == null || code.isBlank() ? code : switch (code) {
            case "app" -> "客人手机应用";
            case "miniapp" -> "客人小程序";
            case "web" -> "Web 前端";
            case "tablet" -> "工作人员平板";
            case "staff_work_phone" -> "员工工作手机";
            case "staff_private_phone" -> "员工私人手机";
            case "merchant_portal" -> "商户网页门户";
            case "merchant_app" -> "商户手机应用";
            case "kiosk" -> "触摸屏一体机";
            case "mobile_admin" -> "移动管理端";
            case "dealer_portal" -> "独立经销商 Web 门户";
            default -> "其他";
        };
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
