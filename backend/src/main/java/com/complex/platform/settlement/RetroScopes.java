package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.RetroHead;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroVersion;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroApplicationRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R3（追-34「截止日期最晚填到生效起始日期当天，当天只收启用那一刻之前的单」；追-35「全平台默认的版本申请时勾选综合体」；
 * 追-32、追-31「只能对曾经生效过、填了生效起始日期的版本申请」；已-14① 不设最早期限）：从申请请求或已存的申请得出追溯范围。追溯申请与追溯激励共用
 * （激励试算时 applicationId 为空）。
 */
@Component
public class RetroScopes {

    static final String NO_VERSION = "只能对曾经生效过、填了生效起始日期的配置版本申请追溯";

    private final JdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final List<SettlementConfigRetroRecalculator> recalculators;

    public RetroScopes(JdbcTemplate jdbc, BusinessDayResolver businessDays, List<SettlementConfigRetroRecalculator> recalculators) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.recalculators = recalculators;
    }

    /** 按配置类型与配置行取重算器（同类型多个时按 owns 认领，E1-R2 四）。 */
    public SettlementConfigRetroRecalculator recalculator(String configType, String configId) {
        List<SettlementConfigRetroRecalculator> sameType = recalculators.stream().filter(r -> r.configType().equals(configType)).toList();
        if (sameType.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "该配置类型不能申请追溯适用");
        }
        return sameType.stream().filter(r -> r.owns(configId)).findFirst()
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", NO_VERSION));
    }

    public List<SettlementConfigRetroRecalculator> all() {
        return recalculators;
    }

    /** 申请请求 → 追溯范围（校验起止日与综合体）。 */
    public RetroScope of(RetroApplicationRequest request, SettlementConfigRetroRecalculator r) {
        RetroVersion version = r.version(requireText(request.configId(), "config_id"));
        if (version == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", NO_VERSION);
        }
        LocalDate from = date(requireText(request.retroFrom(), "retro_from"), "追溯起始日期");
        LocalDate to = request.retroTo() == null || request.retroTo().isBlank() ? version.effectiveFrom().minusDays(1)
                : date(request.retroTo(), "追溯截止日期");
        if (to.isBefore(from)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "追溯截止日期不能早于起始日期");
        }
        if (to.isAfter(version.effectiveFrom())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "追溯截止日期最晚只能填到该版本生效起始日期当天（"
                    + RetroText.date(version.effectiveFrom()) + "）");
        }
        if (to.equals(version.effectiveFrom()) && version.activatedAt() == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "该版本没有记下启用时刻，截止日期只能填到生效起始日期前一天");
        }
        Set<String> projects = projects(version, request.projectIds());
        Instant before = version.activatedAt() != null ? version.activatedAt()
                : businessDays.start(projects.iterator().next(), null, version.effectiveFrom());
        return new RetroScope(null, version, from, to, before, projects);
    }

    /** 已存申请 → 追溯范围（版本按申请那一版，待审期间被替换照算，追-1、已-3）。 */
    public RetroScope of(RetroHead head, SettlementConfigRetroRecalculator r) {
        RetroVersion version = r.version(head.configId());
        if (version == null) {
            throw ApiException.conflict("RETRO_APPLICATION_NOT_EXECUTABLE", NO_VERSION);
        }
        return new RetroScope(head.id(), version, head.retroFrom(), head.retroTo(), head.retroBefore(), new TreeSet<>(head.projectIds()));
    }

    /** 版本是全平台默认（项目、商户都空）。 */
    public static boolean platformWide(RetroVersion version) {
        return version.projectId() == null && version.merchantId() == null;
    }

    /** 全平台默认版本：不传＝全部启用综合体，传了逐个须存在且启用；其余版本：该版本自带的综合体（忽略请求值）。 */
    private Set<String> projects(RetroVersion version, List<String> requested) {
        if (!platformWide(version)) {
            if (version.projectId() == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "该版本所属的综合体取不到，不能申请追溯");
            }
            return Set.of(version.projectId());
        }
        List<String> active = jdbc.queryForList("SELECT id FROM projects WHERE status = 'active' ORDER BY id", String.class);
        if (requested == null || requested.isEmpty()) {
            if (active.isEmpty()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "没有启用的综合体");
            }
            return new TreeSet<>(active);
        }
        Set<String> chosen = new LinkedHashSet<>();
        for (String id : requested) {
            String trimmed = id == null ? "" : id.trim();
            if (!active.contains(trimmed)) {
                throw ApiException.badRequest("VALIDATION_FAILED", "勾选的综合体不存在或未启用");
            }
            chosen.add(trimmed);
        }
        return new TreeSet<>(chosen);
    }

    private static LocalDate date(String text, String name) {
        try {
            return LocalDate.parse(text.trim());
        } catch (DateTimeParseException error) {
            throw ApiException.badRequest("VALIDATION_FAILED", name + "须为有效日期");
        }
    }
}
