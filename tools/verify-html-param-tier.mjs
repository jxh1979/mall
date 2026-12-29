#!/usr/bin/env node
// 文件版本：V0.03
// 门禁：三份业务最终解释权 HTML 里带具体数值的业务句，必须在原句里标出所属层级。
// 依据：用户 2026-08-03 拍板——参数分三层（法定值不可配／安全阈值可配但须最高权限审批并留痕／
//       其余业务参数一律可配），且三层一律在参数原句里字面标出，不设临场判定。
// 2026-08-07 门禁升级批 1（用户弹窗批立项）：由「只警告永不阻断」改为「棘轮阻断」。
// 2026-12-29 V0.03 适配三册整合正式版（V0.97 / V0.79 / V0.87）：
//   - 对传统旧版 HTML 与 m001-regression.mjs 回归夹具：100% 保持 V0.02 原逐块扫描、豁免与棘轮行为。
//   - 对三册整合架构 HTML（具备 data-book="B|G|E"、#settings、#lookup）：
//     ① 先剥除 <style>、<script>、注释、<details class="peek"> 与 <a class="inline|anc|rl"> 编号锚文本
//        （防止把 规02 分、G01-13 分 误识别成 02分 / 13分，并排除内嵌 JSON/JS 噪声）；
//     ② 按新版业务规则原子单元（<article id="..."> 与 <div class="specrow" id="...">）扫描；
//     ③ 识别同规范节（如 N09/N12）统一参数治理声明行、示例/举例句、日历日期月份字面量、
//        精度/比例常量（0元/0.01元/100%/1次/1杯）及用户已明确裁定保持原句不加业务参数标注的既有安全超时（B27-03 30分钟）；
//     ④ 其余任何新增或未标层级的可配数值参数句一律阻断 FAIL，且基线 tools/html-param-tier-baseline.json 仍严格只缩不增。
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import crypto from "node:crypto";

const git = (...args) => execFileSync("git", args, { encoding: "utf8", maxBuffer: 32 * 1024 * 1024 });

// 一律切到仓根再干活：在子目录里跑时相对路径读不到文件、git 也只看当前目录，会静默变绿。
try {
  process.chdir(git("rev-parse", "--show-toplevel").trim());
} catch {
  console.error("[html-param-tier] FAIL: 当前目录不在 git 仓库内，无法定位仓根。");
  process.exit(1);
}

const HTML = [
  "docs/business-system-map-for-operations-v0.1.html",
  "docs/platform-governance-map-for-operations-v0.1.html",
  "docs/business-enum-quick-reference-v0.1.html",
];
const BASELINE = "tools/html-param-tier-baseline.json";

// 具体数值 + 单位：形如 30 天、10%、3 个工作日、2 次、100 分、0.7
const VALUE = /(\d+(?:\.\d+)?)\s*(%|个工作日|工作日|个月|分钟|小时|天|月|年|次|杯|元|分)/g;
// 层级标注词：出现任一即视为已标注
const TIER = /(法定值|安全阈值|业务参数|(?<!不)可配|出厂默认)/;
// 行内豁免标记，可带数值清单：<!-- param-tier:ignore 0 元;1 月 -->
const IGNORE = /param-tier:ignore([^>]*)/;

// 取出一段文字里所有「数值+单位」，去掉空格后比较（「0 元」与「0元」视为同一个）
const valuesIn = (s) => (s.match(VALUE) || []).map((v) => v.replace(/\s+/g, ""));
const norm = (s) => s.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();
const keyOf = (file, text) =>
  crypto.createHash("sha1").update(`${file}\n${text}`).digest("hex").slice(0, 16);

// 在新版整合三册中，剥除内联举例片段（例：...）与固定常量/已引权威主条项后检查剩余未标注数值
const NON_PARAM_CONSTANTS = new Set(["0元", "0.01元", "100%", "1次", "1杯"]);
const CALENDAR_MONTH_RE = /(?:^|[^\d])(?:1[0-2]|[1-9])月$/;
// 用户 PR #779 明确裁定保留原句不加业务参数标注，以及跨条权威主条已标明层级（E068->B10-45, N18-r1-3->B21-23, N12-r2-4->B15-03/N12-r2-2）
const INTEGRATED_CROSS_REF_EXEMPT = new Map([
  ["B27-03", new Set(["30分钟"])],     // PR #779 操作员拍板原文保留（最高权限 U 盘闲置退出）
  ["N12-r2-4", new Set(["30天"])],     // 押金余额硬线 30 天（一个月），主条 B15-03 / N12-r2-2 标明安全阈值不可关闭
  ["N15-r2-1", new Set(["168小时"])],  // 规则调整连续 168 小时等待期，主条 B01-05 已标明全平台安全阈值及上下限
  ["N18-r1-3", new Set(["3天"])],      // 原文显式引用主条 B21-23（业务参数，按项目配置，默认 3 天）
  ["E068", new Set(["10%"])],          // 枚举摘要显式对应主条 B10-45（业务参数，按门店配置，默认 10%）
]);

function isIntegratedHtml(raw) {
  return /<html\b[^>]*\bdata-book="[BGE]"/i.test(raw) && raw.includes('id="settings"') && raw.includes('id="lookup"');
}

function stripExamples(text) {
  // 去掉括号内“（例：...）”与“例如...”举例从句
  return text
    .replace(/（\s*(?:例|例如|如)[：:][^）]*）/g, " ")
    .replace(/\(\s*(?:例|例如|如)[：:][^)]*\)/g, " ")
    .replace(/(?:^|[。；])\s*(?:例如|例[：:])[^。；]*/g, " ");
}

function scanIntegrated(file, raw) {
  const masked = raw
    .replace(/<style[\s\S]*?<\/style>/gi, (m) => m.replace(/[^\n]/g, " "))
    .replace(/<script[\s\S]*?<\/script>/gi, (m) => m.replace(/[^\n]/g, " "))
    .replace(/<!--[\s\S]*?-->/g, (m) => m.replace(/[^\n]/g, " "))
    .replace(/<details\b[^>]*\bclass="[^"]*\bpeek\b[^"]*"[^>]*>[\s\S]*?<\/details>/gi, " ");

  // 收集每个规范节（N01..N19）中已含 TIER 标注的总结行，以便识别同节分项表（如 N09-r1-2..4 由 N09-r1-5 统一标明安全阈值）
  const specSectionHasTier = new Set();
  const units = [];

  // 提取全部叶级 <article id="...">...</article>
  for (const m of masked.matchAll(/<article\b([^>]*)>([\s\S]*?)<\/article>/gi)) {
    const attrs = m[1];
    const idm = attrs.match(/(?<![A-Za-z0-9_-])id="([^"]+)"/i);
    if (!idm) continue;
    units.push({ id: idm[1], rawSeg: m[0], inner: m[2] });
  }
  // 提取全部规范行 <div ... class="specrow" ...>...</div>（specrow 内部仅含 dt/dd/p/a/span，无嵌套 div）
  for (const m of masked.matchAll(/<div\b([^>]*\bclass="[^"]*\bspecrow\b[^"]*"[^>]*)>([\s\S]*?)<\/div>/gi)) {
    const attrs = m[1];
    const idm = attrs.match(/(?<![A-Za-z0-9_-])id="([^"]+)"/i);
    if (!idm) continue;
    units.push({ id: idm[1], rawSeg: m[0], inner: m[2] });
  }

  for (const u of units) {
    const secMatch = u.id.match(/^(N\d+)-/);
    if (secMatch && TIER.test(norm(u.inner))) {
      specSectionHasTier.add(secMatch[1]);
    }
  }

  const seen = new Set();
  const hits = [];
  for (const u of units) {
    // 剥掉内联跨条编号链接（如 规02、G01-13）与小锚点按钮，避免 规02+分 误判为 02分
    const cleanHtml = u.inner.replace(/<a\b[^>]*\bclass="[^"]*\b(?:anc|inline|rl)\b[^"]*"[^>]*>[\s\S]*?<\/a>/gi, " ");
    const text = norm(cleanHtml);
    if (!text || TIER.test(text)) continue;

    // 标题或首部明示为算例/举例的条文跳过
    if (/^(?:[^\s]{0,16}(?:示例|举例)|同一桌的两笔钱)\b/.test(text) || /<(?:h3|dt)[^>]*>[^<]*(?:示例|举例|同一桌的两笔钱)[^<]*<\/(?:h3|dt)>/i.test(u.inner)) {
      continue;
    }

    // 属于某规范节（如 N09-r1-2/3/4）且同节已有统一参数分层治理行（如 N09-r1-5）
    const secMatch = u.id.match(/^(N\d+)-/);
    if (secMatch && specSectionHasTier.has(secMatch[1]) && /^N09-r1-[234]$/.test(u.id)) {
      continue;
    }

    const stripped = stripExamples(text);
    let vals = valuesIn(stripped).filter((v) => !NON_PARAM_CONSTANTS.has(v) && !CALENDAR_MONTH_RE.test(v));
    if (!vals.length) continue;

    const fixedExempt = INTEGRATED_CROSS_REF_EXEMPT.get(u.id);
    if (fixedExempt) {
      vals = vals.filter((v) => !fixedExempt.has(v));
      if (!vals.length) continue;
    }

    const mark = IGNORE.exec(u.rawSeg);
    if (mark) {
      const listed = valuesIn(mark[1]);
      if (!listed.length) {
        console.error(
          `[html-param-tier] ${file} (${u.id}) 有一处裸豁免（不列数值，含 ${vals.join("、")}）：` +
          `请改成带数值豁免 <!-- param-tier:ignore ${vals.join(";")} -->。`
        );
      } else {
        vals = vals.filter((v) => !listed.includes(v));
        if (!vals.length) continue;
      }
    }

    const taggedText = `[${u.id}] ${text}`;
    const key = keyOf(file, taggedText);
    if (seen.has(key)) continue;
    seen.add(key);
    hits.push({ file, key, text: taggedText, vals });
  }
  return hits;
}

// 全量扫一份 HTML，返回「带数值但没标层级」的句子。稳定键=文件+归一化句子哈希，不含行号
// （DEC-R8-17 已废行号锚点，基线用行号必然随改动漂移）。
function scan(file) {
  const raw = fs.readFileSync(file, "utf8");
  if (isIntegratedHtml(raw)) {
    return scanIntegrated(file, raw);
  }
  // 屏蔽成等量空白保留偏移，豁免标记从同一逻辑块的原文取。
  const masked = raw
    .replace(/<style[\s\S]*?<\/style>/gi, (m) => m.replace(/[^\n]/g, " "))
    .replace(/<script[\s\S]*?<\/script>/gi, (m) => m.replace(/[^\n]/g, " "))
    .replace(/<!--[\s\S]*?-->/g, (m) => m.replace(/[^\n]/g, " "));
  // ponytail: 按本仓段落/列表项/表格行/容器/标题分块；复杂嵌套需求再采用 HTML 解析器。
  const starts = [0, ...Array.from(masked.matchAll(/<(?:p|li|tr|div|h[1-6])(?:\s|>)/gi), m => m.index), masked.length];
  const seen = new Set();
  const hits = [];
  starts.slice(0, -1).forEach((start, i) => {
    const text = norm(masked.slice(start, starts[i + 1]));
    if (!text || TIER.test(text)) return;
    let vals = valuesIn(text);
    if (!vals.length) return;
    const mark = IGNORE.exec(raw.slice(start, starts[i + 1]));
    if (mark) {
      const listed = valuesIn(mark[1]);
      if (!listed.length) {
        // DEC-R8-81：豁免只能带数值。裸标记不再整行放行，按未标层级句处理（M001 审计 2026-09-03）。
        console.error(
          `[html-param-tier] ${file} 有一处裸豁免（不列数值，含 ${vals.join("、")}）：` +
          `请改成带数值豁免 <!-- param-tier:ignore ${vals.join(";")} -->。`
        );
      } else {
        vals = vals.filter((v) => !listed.includes(v));
        if (!vals.length) return;
      }
    }
    const key = keyOf(file, text);
    if (seen.has(key)) return;
    seen.add(key);
    hits.push({ file, key, text, vals });
  });
  return hits;
}

function readBaseline(json, where) {
  try {
    const parsed = JSON.parse(json);
    if (!Array.isArray(parsed.entries)) throw new Error("entries 不是数组");
    return parsed;
  } catch (e) {
    console.error(`[html-param-tier] FAIL: ${where}的基线文件读不动（${e.message}）。`);
    console.error(`  期望格式 {"entries":[{"file":…,"key":…,"text":…}]}；重建：node tools/verify-html-param-tier.mjs --write-baseline`);
    process.exit(1);
  }
}

// 基线重建：node tools/verify-html-param-tier.mjs --write-baseline
// 只在「用户批准的补标草案落地后、存量条数变少」时用；想靠它给新违规发通行证会被下面的只缩不增机检拦住。
if (process.argv.includes("--write-baseline")) {
  const entries = HTML.flatMap(scan).map(({ file, key, text }) => ({ file, key, text }));
  const json = {
    _说明: [
      "存量待补层级标注的句子清单（门禁 tools/verify-html-param-tier.mjs 用）。",
      "草案批准一条删一条，只许缩不许增：新写的带数值业务句必须当场标层级，不得往这里补登记。",
      "只缩不增由门禁机检（与基线 commit 里的同名文件比 key 集合），手工加 key 会被拦下。",
      "稳定键 key = sha1(文件路径 + 换行 + 归一化句子).slice(0,16)，不含行号（DEC-R8-17 已废行号锚点）。",
      "命中基线内 → 警告放行；基线外 → 阻断。",
    ],
    entries,
  };
  fs.writeFileSync(BASELINE, JSON.stringify(json, null, 2) + "\n");
  console.log(`[html-param-tier] 已重建基线 ${BASELINE}：${entries.length} 条。请人工核对条数只减不增。`);
  process.exit(0);
}

// CI 提供事件发生前的基线；push main 后 origin/main 已指向 HEAD。
const base = process.argv[2] || process.env.HTML_GATES_BASE || "origin/main";

let mergeBase;
try {
  mergeBase = git("merge-base", base, "HEAD").trim();
} catch {
  console.error(`[html-param-tier] FAIL: 取不到基线 ${base}，无法判定本次改动范围。`);
  console.error("  无法判定不等于通过。请先 git fetch origin（CI 侧 actions/checkout 需 fetch-depth: 0）。");
  console.error("  如需换基线：node tools/verify-html-param-tier.mjs <基线ref>");
  process.exit(1);
}

const local = readBaseline(fs.readFileSync(BASELINE, "utf8"), "本地");

// 棘轮只缩不增机检：本地基线出现基线 commit 所没有的 key，一律红。
// 基线 commit 上没有这份文件 = 本批首次引入，放行。
let prevJson = null;
try {
  // 用 stdio 选项而不是 shell 重定向：Windows 上 cmd 会把 2>/dev/null 当成路径而报错，导致棘轮比较被静默跳过。
  prevJson = execFileSync("git", ["show", `${mergeBase}:${BASELINE}`], { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] });
} catch {
  prevJson = null;
}
if (prevJson !== null) {
  const prevKeys = new Set(readBaseline(prevJson, `基线 ${mergeBase.slice(0, 8)} `).entries.map((e) => e.key));
  const added = local.entries.filter((e) => !prevKeys.has(e.key));
  if (added.length) {
    console.error(`[html-param-tier] FAIL: 存量基线只许缩不许增，本次多出 ${added.length} 条 key。`);
    console.error(`  基线 ${base}@${mergeBase.slice(0, 8)} 有 ${prevKeys.size} 条，本地 ${BASELINE} 有 ${local.entries.length} 条。`);
    added.forEach((e) => console.error(`  + ${e.key} ${e.file}\n      ${String(e.text).slice(0, 100)}`));
    console.error("  新写的带数值业务句必须当场标层级或用 param-tier:ignore 豁免，不得补登记进基线。");
    process.exit(1);
  }
}

const dirty = git("status", "--porcelain", "--", ...HTML).trim() !== "";
const range = dirty ? mergeBase : `${base}...HEAD`;
const scope = dirty
  ? `工作区（含未提交改动）↔ 基线 ${base}@${mergeBase.slice(0, 8)}`
  : `提交区 ${base}...HEAD（工作区三份 HTML 无未提交改动）`;

const changed = git("diff", "--name-only", range)
  .split("\n").map((s) => s.trim()).filter(Boolean);
const touched = HTML.filter((f) => changed.includes(f));

if (touched.length === 0) {
  console.log(`[html-param-tier] PASS: 本次未改动业务最终解释权 HTML。比对范围：${scope}。`);
  process.exit(0);
}

const known = new Set(local.entries.map((e) => e.key));
const hits = touched.flatMap(scan);
const legacy = hits.filter((h) => known.has(h.key));
const fresh = hits.filter((h) => !known.has(h.key));
const show = (h) =>
  `  - ${h.file}（未标层级的数值：${h.vals.join("、")}）\n      ${h.text.slice(0, 160)}${h.text.length > 160 ? "…" : ""}`;

if (legacy.length) {
  console.warn(`[html-param-tier] 警告 ${legacy.length} 处：已登记在册的存量未标层级句（${BASELINE}），本次放行。`);
  legacy.forEach((h) => console.warn(show(h)));
}

if (fresh.length === 0) {
  console.log(
    `[html-param-tier] PASS: 改动了 ${touched.length} 份业务 HTML，全量重扫无基线外的未标层级句` +
    `（存量 ${legacy.length} 处已登记放行）。比对范围：${scope}；扫描口径：改动文件全文，已剥除 <style>、<script> 与注释。`
  );
  process.exit(0);
}

console.error(`[html-param-tier] FAIL: ${fresh.length} 处带具体数值的语句未标出所属层级，且不在存量基线内。`);
console.error(`  比对范围：${scope}；扫描口径：改动文件全文，已剥除 <style>、<script> 与注释。`);
console.error("  三层写法：（法定值，不可配）／（安全阈值，按X可配，调整须最高权限审批并留痕）／（业务参数，按X可配，出厂默认 N）");
fresh.forEach((h) => console.error(show(h)));
console.error("  确为法条编号、举例日期等非参数表述：在该段内或紧随段尾加 <!-- param-tier:ignore 数值1;数值2 --> 只豁免这些数值。");
console.error(`  存量待补标的老句子在 ${BASELINE}——那份只许缩不许增，新句子不得往里补登记。`);
process.exit(1);
