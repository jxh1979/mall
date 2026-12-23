package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.api.FieldLabels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R18（PGM:287「全局原则 · 界面全中文（所有终端零英文）……字段名……必须全部为中文」）：追溯申请、逐笔明细、各家汇总三个
 * 响应 schema 的每个对外字段名，在后端 FieldLabels 与前端 fieldLabels.ts 都有中文名，缺一即红。
 */
class SettlementConfigRetroApplicationContractTests {

    @Test
    void everyRetroResponseFieldHasChineseLabelOnBothSides() throws Exception {
        JsonNode schemas = new ObjectMapper().readTree(Files.readString(repoFile("docs", "openapi", "openapi-p0.json")))
                .path("components").path("schemas");
        String frontend = Files.readString(repoFile("apps", "web", "src", "admin", "i18n", "fieldLabels.ts"));
        String fieldLabels = frontend.substring(frontend.indexOf("export const FIELD_LABELS"), frontend.indexOf("export const VALUE_LABELS"));

        List<String> keys = new ArrayList<>();
        for (String schema : List.of("RetroApplication", "RetroItem", "RetroParty")) {
            JsonNode properties = schemas.path(schema).path("properties");
            assertThat(properties.size()).as(schema).isPositive();
            properties.fieldNames().forEachRemaining(keys::add);
        }

        assertThat(keys.stream().filter(k -> FieldLabels.label(k) == null).distinct().toList()).as("FieldLabels 缺中文").isEmpty();
        assertThat(keys.stream().filter(k -> !Pattern.compile("(?m)^\\s*\"?" + Pattern.quote(k) + "\"?\\s*:").matcher(fieldLabels).find())
                .distinct().toList()).as("fieldLabels.ts 缺中文").isEmpty();
    }

    /**
     * 第十八批 DH 段第 395 条 E1-R17（PGM:287「界面全中文（所有终端零英文）」；追-66）、E1-RF6、E1C-R5、E1-GC-R6、E1P-R9：前端 retroLabels.ts 各闭集
     * 与后端逐值对照——费种、状态、原因分类、单据类型、各家分块、追溯激励状态取 OpenAPI 枚举并上库里的 CHECK（费种与单据类型库里没有 CHECK），
     * 款项类别取 RetroText.MONEY_KIND_LABELS，结算单追溯行款项取 chk_sbrl_kind；每个值都要有中文，缺一即红。
     */
    @Test
    void retroLabelsCoverEveryClosedSet() throws Exception {
        Path file = repoFile("apps", "web", "src", "admin", "i18n", "retroLabels.ts");
        assertThat(Files.exists(file)).as("前端追溯中文表 retroLabels.ts").isTrue();
        String labels = Files.readString(file);
        JsonNode schemas = new ObjectMapper().readTree(Files.readString(repoFile("docs", "openapi", "openapi-p0.json")))
                .path("components").path("schemas");
        Path migrations = repoFile("backend", "src", "main", "resources", "db", "migration");
        String common = Files.readString(migrations.resolve("V772__retro_application_common.sql"));
        String incentive = Files.readString(migrations.resolve("V972__retro_incentive_withdrawn_status.sql"));

        Map<String, Set<String>> closed = new LinkedHashMap<>();
        closed.put("RETRO_CONFIG_TYPE_LABELS", enumOf(schemas, "RetroApplication", "config_type"));
        closed.put("RETRO_STATUS_LABELS", union(enumOf(schemas, "RetroApplication", "status"), checkValues(common, "CHECK (status IN")));
        closed.put("RETRO_REASON_LABELS", union(enumOf(schemas, "RetroApplication", "reason_category"), checkValues(common, "CHECK (reason_category IN")));
        closed.put("RETRO_DOCUMENT_TYPE_LABELS", enumOf(schemas, "RetroItem", "document_type"));
        closed.put("RETRO_BUCKET_LABELS", union(enumOf(schemas, "RetroParty", "bucket"), checkValues(common, "CHECK (bucket IN")));
        closed.put("RETRO_MONEY_KIND_LABELS", new LinkedHashSet<>(RetroText.MONEY_KIND_LABELS.keySet()));
        closed.put("RETRO_BILL_LINE_KIND_LABELS", checkValues(common, "chk_sbrl_kind CHECK (kind IN"));
        closed.put("RETRO_INCENTIVE_STATUS_LABELS", union(enumOf(schemas, "RetroIncentiveApplication", "status"),
                checkValues(incentive, "chk_pria_status CHECK (status IN")));

        List<String> missing = new ArrayList<>();
        closed.forEach((name, values) -> {
            assertThat(values).as(name + " 后端闭集").isNotEmpty();
            int start = labels.indexOf("export const " + name);
            String block = start < 0 ? "" : labels.substring(start, labels.indexOf("};", start));
            values.stream().filter(v -> !Pattern.compile("(?m)^\\s*\"?" + Pattern.quote(v) + "\"?\\s*:\\s*\"[^\"]*\\p{IsHan}")
                    .matcher(block).find()).forEach(v -> missing.add(name + "." + v));
        });
        assertThat(missing).as("retroLabels.ts 缺中文").isEmpty();
    }

    private static Set<String> enumOf(JsonNode schemas, String schema, String field) {
        Set<String> values = new LinkedHashSet<>();
        schemas.path(schema).path("properties").path(field).path("enum").forEach(v -> values.add(v.asText()));
        return values;
    }

    /** 迁移里第一处以 prefix 开头的 CHECK 取值表。 */
    private static Set<String> checkValues(String sql, String prefix) {
        Matcher m = Pattern.compile(Pattern.quote(prefix) + "\\s*\\(([^)]*)\\)").matcher(sql);
        assertThat(m.find()).as(prefix).isTrue();
        Set<String> values = new LinkedHashSet<>();
        Arrays.stream(m.group(1).split(",")).map(v -> v.trim().replace("'", "")).forEach(values::add);
        return values;
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> all = new LinkedHashSet<>(a);
        all.addAll(b);
        return all;
    }

    private static Path repoFile(String... parts) {
        Path fromBackend = Path.of("..", parts);
        return Files.exists(fromBackend) ? fromBackend : Path.of("", parts);
    }
}
