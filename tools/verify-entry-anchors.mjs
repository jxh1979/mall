#!/usr/bin/env node
// 文件版本：V0.04
// 门禁：三份业务最终解释权 HTML 的引用一律用「条目名/条号」，不得再用行号。
// 依据：DEC-R8-17（用户 2026-08-06 裁 A：彻底废行号、只留条目名）。
// V0.04（2026-12-29 三册整合正式版 V0.97 / V0.79 / V0.87 升级）：
//   - 对传统旧版 HTML 与 m001-regression.mjs 回归夹具：100% 保持 V0.03 原逻辑。
//   - 对三册整合架构 HTML（具备 data-book="B|G|E"、#settings、#lookup）：
//     ① 严格校验新版 docs/prd-audit/entry-registry.csv（全库 1,567 条注册正文逐字与现文一致，条目名同册唯一）；
//     ② 严格校验三册结构完整性：DOM id 唯一、settings.files 精确指向三份英文文件名、零“整合候选”/中文文件名残留、
//        全部静态本册与跨册链接 0 死链、settings.related 关联边 100% 双向对称、三册压缩 #lookup 字节一致且条目数与注册表一致；
//     ③ 严格禁绝全库 docs/**/*.md 中的「实测 LNNN」行号锚点；现行文档引用须命中新版注册表/正文，
//        或命中归档旧版 docs/prd-audit/legacy-v069-entry-registry.csv / authority-rule-ledger.csv 的存量过渡条目；
//        任何既不在新版也不在存量过渡表中的失效引用一律阻断 FAIL；
//     ④ 继续校验 authority-rule-ledger.csv 与 html-prd-coverage.csv 的 CSV 格式与双向 rule_id/entry_name 一致性。
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";

const HTML = {
  BSM: "docs/business-system-map-for-operations-v0.1.html",
  PGM: "docs/platform-governance-map-for-operations-v0.1.html",
  ENUM: "docs/business-enum-quick-reference-v0.1.html",
};
const REGISTRY = "docs/prd-audit/entry-registry.csv";
const LEGACY_REGISTRY = "docs/prd-audit/legacy-v069-entry-registry.csv";
const LEDGER = "docs/prd-audit/authority-rule-ledger.csv";
const COVERAGE = "docs/prd-audit/html-prd-coverage.csv";
// 历史留痕文件：记录的是「当时」的事实，一律不改、不检
const EXCLUDE = /^docs\/audit-2026-09\/modules\/M\d{3}-b(?:1|4-r\d+|5-r\d+)-(?:self|grok)-raw\.md$|(changelog|change-log|-report|\.report\.|diff-matrix|anchor-rebuild|html-map|reanchor|html-mirror-scan|history-index|[\\/]rounds[\\/])/i;

const errors = [];
const warns = [];

function readCsv(file) {
  let t = fs.readFileSync(file, "utf8");
  if (t.charCodeAt(0) === 0xfeff) t = t.slice(1);
  const rows = [];
  let row = [], cell = "", q = false, closed = false;
  for (let i = 0; i < t.length; i++) {
    const c = t[i];
    if (q) {
      if (c === '"') { if (t[i + 1] === '"') { cell += '"'; i++; } else { q = false; closed = true; } }
      else cell += c;
    } else if (closed && ![",", "\r", "\n"].includes(c)) {
      throw new Error(`${file}: CSV 记录 ${rows.length + 1} 引号闭合后出现非分隔字符`);
    } else if (c === '"') {
      if (cell) throw new Error(`${file}: CSV 记录 ${rows.length + 1} 字段中出现未转义引号`);
      q = true;
    } else if (c === ",") { row.push(cell); cell = ""; closed = false; }
    else if (c === "\n") { row.push(cell); rows.push(row); row = []; cell = ""; closed = false; }
    else if (c !== "\r") cell += c;
  }
  if (q) throw new Error(`${file}: CSV 记录 ${rows.length + 1} 引号未闭合`);
  if (cell !== "" || row.length || closed) { row.push(cell); rows.push(row); }
  const head = rows.shift();
  if (!head || head.some(h => !h.trim()) || new Set(head).size !== head.length) {
    throw new Error(`${file}: CSV 表头为空或含重复列名`);
  }
  return rows.flatMap((r, i) => {
    if (r.length === 1 && !r[0].trim()) return [];
    if (r.length !== head.length) throw new Error(`${file}: CSV 记录 ${i + 2} 应有 ${head.length} 列，实际 ${r.length} 列`);
    return [Object.fromEntries(head.map((h, j) => [h, r[j]]))];
  });
}

function plainTextFromRaw(raw) {
  return raw
    .replace(/<!--[\s\S]*?-->/g, " ")
    .replace(/<style[\s\S]*?<\/style>/gi, " ")
    .replace(/<script[\s\S]*?<\/script>/gi, " ")
    .replace(/<[^>]*>/g, " ")
    .replace(/&nbsp;/g, " ").replace(/&amp;/g, "&").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"')
    .replace(/\s+/g, "");
}

function norm(s) {
  return s.replace(/[「」『』“”"'‘’]/g, "").replace(/\s+/g, "");
}

function walk(dir, out = []) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) { if (e.name === "node_modules" || e.name === "_archive") continue; walk(p, out); }
    else if (e.name.endsWith(".md")) out.push(p);
  }
  return out;
}

const rawHtml = Object.fromEntries(Object.entries(HTML).map(([k, v]) => [k, fs.readFileSync(v, "utf8")]));
const flat = Object.fromEntries(Object.entries(rawHtml).map(([k, v]) => [k, plainTextFromRaw(v)]));
const fileOf = Object.fromEntries(Object.entries(HTML).map(([k, v]) => [path.basename(v), k]));
const isIntegratedTriad = Object.values(rawHtml).every(
  (s) => /<html\b[^>]*\bdata-book="[BGE]"/i.test(s) && s.includes('id="settings"') && s.includes('id="lookup"')
);

const FAKE_COVERAGE_IDS = new Set([
  "BSM-MPS-0001", "BSM-MPS-0002", "BSM-MPS-0003",
  "PGM-MPS-0001", "PGM-MPS-0002", "PGM-MPS-0003",
  "BEQ-MPS-0001", "BEQ-MPS-0002", "BEQ-MPS-0003",
]);

if (isIntegratedTriad) {
  // ===== 新版三册整合架构（V0.04 实检模式）=====
  const rows = readCsv(REGISTRY);
  const byCode = { BSM: [], PGM: [], ENUM: [] };
  const nameSeen = {};
  const idSeen = {};
  for (const r of rows) {
    const code = fileOf[r.html_file];
    if (!code) { errors.push(`注册表出现未知 HTML 文件：${r.html_file}（${r.entry_id}）`); continue; }
    const key = code + "|" + r.entry_name;
    if (nameSeen[key]) errors.push(`条目名在同一份 HTML 内重复：${code}「${r.entry_name}」（${nameSeen[key]} 与 ${r.entry_id}）`);
    nameSeen[key] = r.entry_id;
    const ikey = code + "|" + r.entry_id;
    if (idSeen[ikey]) errors.push(`条目编号在同一份 HTML 内重复：${code} ${r.entry_id}`);
    idSeen[ikey] = r.entry_name;
    const entryBody = (r.entry_body || "").replace(/\s+/g, "");
    if (!entryBody || !flat[code].includes(entryBody)) {
      errors.push(`注册表条目正文在 HTML 现文中找不到：${r.entry_id} ${code}「${r.entry_name}」——HTML 已改而注册表未重建`);
    }
    byCode[code].push(r);
  }

  // 三册结构、英文文件名映射、跨册链接、关联对称性与共享索引一致性
  const expectedFilesMap = {
    B: "business-system-map-for-operations-v0.1.html",
    G: "platform-governance-map-for-operations-v0.1.html",
    E: "business-enum-quick-reference-v0.1.html",
  };
  const codeToBook = { BSM: "B", PGM: "G", ENUM: "E" };
  const bookToCode = { B: "BSM", G: "PGM", E: "ENUM" };
  const domIdsByFile = {};
  const settingsByCode = {};
  const lookupRawSet = new Set();
  let lookupItems = [];

  for (const [code, filePath] of Object.entries(HTML)) {
    const baseName = path.basename(filePath);
    const s = rawHtml[code];
    if (s.includes("整合候选")) {
      errors.push(`${filePath} 仍残留“整合候选”字样`);
    }
    const zhHtml = s.match(/[\u4e00-\u9fff][^\s"'<>]*\.html/);
    if (zhHtml) {
      errors.push(`${filePath} 仍残留中文 HTML 文件名引用：${zhHtml[0]}`);
    }
    // DOM ID uniqueness (strip <script>/<style> and match true id= attribute, not data-id=)
    const domOnly = s.replace(/<script[\s\S]*?<\/script>/gi, "").replace(/<style[\s\S]*?<\/style>/gi, "");
    const idSet = new Set();
    for (const m of domOnly.matchAll(/(?<![A-Za-z0-9_-])id="([^"]+)"/g)) {
      const id = m[1];
      if (idSet.has(id)) errors.push(`${filePath} 存在重复 DOM id="${id}"`);
      idSet.add(id);
    }
    domIdsByFile[baseName] = idSet;

    const mSet = s.match(/<script[^>]*id="settings"[^>]*>([\s\S]*?)<\/script>/i);
    if (!mSet) {
      errors.push(`${filePath} 缺少 #settings 配置块`);
    } else {
      const sobj = JSON.parse(mSet[1]);
      settingsByCode[code] = sobj;
      for (const [bk, expFn] of Object.entries(expectedFilesMap)) {
        if (sobj.files?.[bk] !== expFn) {
          errors.push(`${filePath} #settings.files.${bk} 应为 ${expFn}，实际为 ${sobj.files?.[bk]}`);
        }
      }
    }

    const mLk = s.match(/<script[^>]*id="lookup"[^>]*>([\s\S]*?)<\/script>/i);
    if (!mLk) {
      errors.push(`${filePath} 缺少 #lookup 压缩索引块`);
    } else {
      const rawB64 = mLk[1].trim();
      lookupRawSet.add(rawB64);
      if (lookupItems.length === 0) {
        try {
          const decoded = zlib.gunzipSync(Buffer.from(rawB64, "base64")).toString("utf8");
          lookupItems = JSON.parse(decoded);
        } catch (err) {
          errors.push(`${filePath} #lookup 解压或解析失败：${err.message}`);
        }
      }
    }
  }

  if (lookupRawSet.size !== 1) {
    errors.push(`三册共享压缩 #lookup 不一致（发现 ${lookupRawSet.size} 份不同索引载荷）`);
  }
  if (!Array.isArray(lookupItems) || lookupItems.length === 0) {
    errors.push(`三册共享 #lookup 解压结果为空或非数组`);
  } else {
    if (lookupItems.length !== rows.length) {
      errors.push(`#lookup 索引条数（${lookupItems.length}）与 entry-registry.csv 行数（${rows.length}）不一致`);
    }
    for (const rec of lookupItems) {
      const [bk, eid] = rec;
      const code = bookToCode[bk];
      if (!code || !idSeen[code + "|" + eid]) {
        errors.push(`#lookup 条目 ${bk}:${eid} 未登记进 entry-registry.csv`);
      }
      if (code && !domIdsByFile[path.basename(HTML[code])]?.has(eid)) {
        errors.push(`#lookup 条目 ${bk}:${eid} 在对应 HTML DOM 中缺失`);
      }
    }
  }

  // 静态 href 零死链检查
  let staticLinksChecked = 0;
  for (const [code, filePath] of Object.entries(HTML)) {
    const baseName = path.basename(filePath);
    const bodyOnly = rawHtml[code].replace(/<script[\s\S]*?<\/script>/gi, "");
    for (const m of bodyOnly.matchAll(/\bhref="([^"]+)"/g)) {
      const href = m[1];
      if (/^(?:https?:|mailto:|javascript:)/i.test(href)) continue;
      staticLinksChecked++;
      const [tfRaw, frag] = href.split("#");
      const tf = tfRaw || baseName;
      if (!domIdsByFile[tf]) {
        errors.push(`${filePath} 静态链接指向未知文件：${href}`);
      } else if (frag && !domIdsByFile[tf].has(frag)) {
        errors.push(`${filePath} 静态链接锚点不存在：${href}`);
      }
    }
  }

  // settings.related 关联边 100% 双向对称检查
  const edgeSet = new Set();
  for (const [code, sobj] of Object.entries(settingsByCode)) {
    const curBook = codeToBook[code];
    const curFile = expectedFilesMap[curBook];
    for (const [srcId, targets] of Object.entries(sobj.related || {})) {
      if (!domIdsByFile[curFile]?.has(srcId)) {
        errors.push(`${HTML[code]} #settings.related 源锚点缺失：${srcId}`);
      }
      for (const tgtId of targets) {
        const dest = sobj.dest?.[tgtId];
        if (!dest || !expectedFilesMap[dest[0]] || !domIdsByFile[expectedFilesMap[dest[0]]]?.has(tgtId)) {
          errors.push(`${HTML[code]} #settings.related 目标锚点缺失：${srcId} -> ${tgtId}`);
        }
        edgeSet.add(`${srcId}=>${tgtId}`);
      }
    }
  }
  for (const e of edgeSet) {
    const [a, b] = e.split("=>");
    if (!edgeSet.has(`${b}=>${a}`)) {
      errors.push(`#settings.related 关联边不对称：${a} -> ${b} 缺少反向边`);
    }
  }

  // 历史规则账本与承接矩阵的 CSV 格式与双向一致性检查
  const ledRows = readCsv(LEDGER);
  const covRows = readCsv(COVERAGE);
  const ledName = {};
  const legacyNamesByCode = { BSM: new Set(), PGM: new Set(), ENUM: new Set() };
  const legacyRowsByCode = { BSM: [], PGM: [], ENUM: [] };
  if (fs.existsSync(LEGACY_REGISTRY)) {
    const legRows = readCsv(LEGACY_REGISTRY);
    for (const r of legRows) {
      const code = fileOf[r.html_file];
      if (code) {
        legacyNamesByCode[code].add(r.entry_name);
        legacyRowsByCode[code].push(r);
      }
    }
  }
  for (const r of ledRows) {
    ledName[r.rule_id] = r.entry_name;
    const code = fileOf[r.html_file];
    if (!code) {
      errors.push(`账本出现未知 HTML 文件：${r.rule_id} ${r.html_file}`);
      continue;
    }
    if (r.entry_name !== "ORPHANED") {
      legacyNamesByCode[code].add(r.entry_name);
      if (fs.existsSync(LEGACY_REGISTRY) && !legacyRowsByCode[code].some(x => x.entry_name === r.entry_name)) {
        errors.push(`历史账本条目名不在归档旧版注册表里：${r.rule_id} ${r.html_file}「${r.entry_name}」`);
      }
    }
  }
  let covMapped = 0, covNotInLedger = 0;
  for (const r of covRows) {
    if (r.entry_name === "NOT_IN_LEDGER") {
      if (ledName[r.rule_id] !== undefined) errors.push(`承接矩阵 ${r.rule_id} 标 NOT_IN_LEDGER，但账本里有这条`);
      covNotInLedger++; continue;
    }
    if (ledName[r.rule_id] === undefined) { errors.push(`承接矩阵 ${r.rule_id} 在账本中不存在，却写了条目名「${r.entry_name}」`); continue; }
    if (ledName[r.rule_id] !== r.entry_name) {
      errors.push(`承接矩阵与账本条目名不一致：${r.rule_id} 矩阵「${r.entry_name}」≠ 账本「${ledName[r.rule_id]}」`);
      continue;
    }
    covMapped++;
  }
  const covIdSet = new Set(covRows.map(r => r.rule_id));
  for (const r of ledRows) {
    if (!covIdSet.has(r.rule_id)) {
      errors.push(`账本行未登记进承接矩阵：${r.rule_id}「${r.entry_name}」——账本与承接矩阵须一一对应（检查⑥）`);
    }
  }
  for (const r of covRows) {
    if (ledName[r.rule_id] === undefined && !FAKE_COVERAGE_IDS.has(r.rule_id)) {
      errors.push(`承接矩阵出现账本没有、又不在伪 ID 白名单里的 rule_id：${r.rule_id}（检查⑥）`);
    }
  }

  // 全库 Markdown：严禁行号锚点 + 校验全部条目引用（新版命中或旧版 V0.69 存量过渡命中；失效/杜撰引用一律阻断）
  const mdFiles = walk("docs").filter(f => !EXCLUDE.test(f.replace(/\\/g, "/")));
  const REF = /(BSM|PGM|ENUM|BEQ)\s*「([^」]{2,})」/g;
  const LINE_ANCHOR = /实测\s*\*{0,2}L\d+/g;
  let refTotal = 0, refNew = 0, refLegacy = 0;
  for (const f of mdFiles) {
    const txt = fs.readFileSync(f, "utf8");
    const rel = f.replace(/\\/g, "/");
    const la = txt.match(LINE_ANCHOR);
    if (la) errors.push(`${rel}：仍有行号锚点 ${[...new Set(la)].slice(0, 5).join("、")}（共 ${la.length} 处）`);
    let m;
    REF.lastIndex = 0;
    while ((m = REF.exec(txt))) {
      const code = m[1] === "BEQ" ? "ENUM" : m[1];
      const name = m[2];
      refTotal++;
      // 1) Match current integrated triad by exact name, id, or unique body hit
      if (nameSeen[code + "|" + name] || idSeen[code + "|" + name]) { refNew++; continue; }
      const parts = name.split(/……|…|\.\.\./).map(norm).filter(p => p.length >= 2);
      const hitAll = (t) => parts.length > 0 && parts.every(p => t.includes(p));
      const newNameHits = byCode[code].filter(r => hitAll(norm(r.entry_name)));
      const newBodyHits = newNameHits.length ? newNameHits : byCode[code].filter(r => hitAll(norm(r.entry_body)));
      if (newBodyHits.length === 1) { refNew++; continue; }
      // 2) Match archived legacy V0.69 transition registry / ledger
      if (legacyNamesByCode[code].has(name)) { refLegacy++; continue; }
      const legNameHits = legacyRowsByCode[code].filter(r => hitAll(norm(r.entry_name)));
      const legBodyHits = legNameHits.length ? legNameHits : legacyRowsByCode[code].filter(r => hitAll(norm(r.entry_body || "")));
      if (legBodyHits.length === 1) { refLegacy++; continue; }
      const at = txt.slice(0, m.index).split("\n").length;
      if (newBodyHits.length > 1) {
        errors.push(`${rel}:${at}：${code}「${name}」在新版 HTML 中命中 ${newBodyHits.length} 条，无法唯一定位`);
      } else {
        errors.push(`${rel}:${at}：${code}「${name}」在该 HTML 中定位不到任何条目`);
      }
    }
  }

  console.log(
    `[entry-anchors] 整合三册实检（V0.04）：新版注册表 ${rows.length} 行（#lookup ${lookupItems.length} 条）；` +
    `静态链接 ${staticLinksChecked} 处；对称关联边 ${edgeSet.size} 条；历史账本 ${ledRows.length} 行 / 承接矩阵 ${covRows.length} 行（同名 ${covMapped}、伪ID ${covNotInLedger}）；` +
    `被检 Markdown ${mdFiles.length} 份；条目引用 ${refTotal} 处（新版直接定位 ${refNew} 处，V0.69 存量过渡定位 ${refLegacy} 处）。`
  );
  if (warns.length) warns.forEach(w => console.log("  提示：" + w));
  if (errors.length) {
    console.error(`[entry-anchors] FAIL：${errors.length} 处不合格。`);
    errors.slice(0, 60).forEach(e => console.error("  - " + e));
    if (errors.length > 60) console.error(`  ……另有 ${errors.length - 60} 处未列出。`);
    process.exit(1);
  }
  console.log("[entry-anchors] PASS：整合三册注册表逐字一致、共享索引一致、跨册零死链、关联边 100% 对称、正文无行号锚点、失效引用零放行、历史账本与承接矩阵一一对应。");
  process.exit(0);
}

// ===== 传统旧版 HTML 与 m001-regression.mjs 回归夹具路径（V0.03 原逻辑完整保留）=====
const rows = readCsv(REGISTRY);
const byCode = { BSM: [], PGM: [], ENUM: [] };
const nameSeen = {};
for (const r of rows) {
  const code = fileOf[r.html_file];
  if (!code) { errors.push(`注册表出现未知 HTML 文件：${r.html_file}（${r.entry_id}）`); continue; }
  const key = code + "|" + r.entry_name;
  if (nameSeen[key]) errors.push(`条目名在同一份 HTML 内重复：${code}「${r.entry_name}」（${nameSeen[key]} 与 ${r.entry_id}）`);
  nameSeen[key] = r.entry_id;
  const entryBody = (r.entry_body || "").replace(/\s+/g, "");
  if (!entryBody || !flat[code].includes(entryBody)) {
    errors.push(`注册表条目正文在 HTML 现文中找不到：${r.entry_id} ${code}「${r.entry_name}」——HTML 已改而注册表未重建`);
  }
  byCode[code].push(r);
}

const entryTextCache = new Map();
function flatEntry(code, r) {
  const k = r.entry_id;
  if (!entryTextCache.has(k)) {
    const lines = rawHtml[code].split("\n");
    const start = Number(r.line_now) - 1;
    let end = start;
    const raw = lines[start] || "";
    if (/<tr[\s>]/.test(raw) && !/<\/tr>/.test(raw)) { while (end < lines.length && !/<\/tr>/.test(lines[end])) end++; }
    const seg = lines.slice(start, end + 1).join(" ")
      .replace(/<!--[\s\S]*?-->/g, " ").replace(/<[^>]*>/g, " ")
      .replace(/&nbsp;/g, " ").replace(/&amp;/g, "&").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"')
      .replace(/\s+/g, "");
    entryTextCache.set(k, seg);
  }
  return entryTextCache.get(k);
}

const ledRows = readCsv(LEDGER);
const ledName = {};
for (const r of ledRows) {
  ledName[r.rule_id] = r.entry_name;
  if (r.entry_name === "ORPHANED") continue;
  if (!nameSeen[fileOf[r.html_file] + "|" + r.entry_name]) {
    errors.push(`账本条目名不在注册表里：${r.rule_id} ${r.html_file}「${r.entry_name}」`);
    continue;
  }
  const st = norm(r.source_text);
  if (st && !norm(flat[fileOf[r.html_file]]).includes(st)) {
    errors.push(`账本正文与 HTML 现文对不上：${r.rule_id}「${r.entry_name}」——HTML 已改而账本 source_text 未重取`);
  }
}
const covRows = readCsv(COVERAGE);
let covMapped = 0, covNotInLedger = 0;
for (const r of covRows) {
  if (r.entry_name === "NOT_IN_LEDGER") {
    if (ledName[r.rule_id] !== undefined) errors.push(`承接矩阵 ${r.rule_id} 标 NOT_IN_LEDGER，但账本里有这条`);
    covNotInLedger++; continue;
  }
  if (ledName[r.rule_id] === undefined) { errors.push(`承接矩阵 ${r.rule_id} 在账本中不存在，却写了条目名「${r.entry_name}」`); continue; }
  if (ledName[r.rule_id] !== r.entry_name) {
    errors.push(`承接矩阵与账本条目名不一致：${r.rule_id} 矩阵「${r.entry_name}」≠ 账本「${ledName[r.rule_id]}」`);
    continue;
  }
  covMapped++;
}

const covIdSet = new Set(covRows.map(r => r.rule_id));
for (const r of ledRows) {
  if (!covIdSet.has(r.rule_id)) {
    errors.push(`账本行未登记进承接矩阵：${r.rule_id}「${r.entry_name}」——账本与承接矩阵须一一对应（检查⑥）`);
  }
}
for (const r of covRows) {
  if (ledName[r.rule_id] === undefined && !FAKE_COVERAGE_IDS.has(r.rule_id)) {
    errors.push(`承接矩阵出现账本没有、又不在伪 ID 白名单里的 rule_id：${r.rule_id}（检查⑥）`);
  }
}

const MIRROR_COLS = ["trigger", "preconditions", "state_transition", "value_flow",
  "permission", "approval", "separation_of_duties", "failure_recovery", "evidence_required"];
const SENTINEL = /^NOT_[A-Z0-9_-]*$/;
const MIRROR_MIN = 12;
const flatNorm = Object.fromEntries(Object.entries(flat).map(([k, v]) => [k, norm(v)]));
let mirrorChecked = 0;
for (const r of ledRows) {
  if (r.entry_name === "ORPHANED") continue;
  const code = fileOf[r.html_file];
  if (!code) continue;
  for (const col of MIRROR_COLS) {
    if (col === "trigger") continue;
    const v = (r[col] || "").trim();
    if (!v || SENTINEL.test(v)) continue;
    for (const frag of v.split(/[｜；;\s]+/)) {
      const n = norm(frag).replace(/[。；;，、．.]+$/, "");
      if (n.length < MIRROR_MIN) continue;
      mirrorChecked++;
      if (!flatNorm[code].includes(n)) {
        errors.push(`账本镜像列与 HTML 现文对不上：${r.rule_id}「${r.entry_name}」${col} 片段「${frag.trim()}」——HTML 已改而账本未重取（检查⑦）`);
      }
    }
  }
}

const mdFiles = walk("docs").filter(f => !EXCLUDE.test(f.replace(/\\/g, "/")));
const REF = /(BSM|PGM|ENUM|BEQ)\s*「([^」]{2,})」/g;
const LINE_ANCHOR = /实测\s*\*{0,2}L\d+/g;
let refTotal = 0, refByName = 0, refByText = 0;
for (const f of mdFiles) {
  const txt = fs.readFileSync(f, "utf8");
  const rel = f.replace(/\\/g, "/");
  const la = txt.match(LINE_ANCHOR);
  if (la) errors.push(`${rel}：仍有行号锚点 ${[...new Set(la)].slice(0, 5).join("、")}（共 ${la.length} 处）`);
  let m;
  REF.lastIndex = 0;
  while ((m = REF.exec(txt))) {
    const code = m[1] === "BEQ" ? "ENUM" : m[1];
    const name = m[2];
    refTotal++;
    if (nameSeen[code + "|" + name]) { refByName++; continue; }
    const parts = name.split(/……|…|\.\.\./).map(norm).filter(p => p.length >= 2);
    const hitAll = (t) => parts.every(p => t.includes(p));
    const hits = byCode[code].filter(r => hitAll(norm(r.entry_name)));
    const textHits = hits.length ? hits : byCode[code].filter(r => hitAll(norm(flatEntry(code, r))));
    if (textHits.length === 1) { refByText++; continue; }
    const at = txt.slice(0, m.index).split("\n").length;
    if (textHits.length === 0) errors.push(`${rel}:${at}：${code}「${name}」在该 HTML 中定位不到任何条目`);
    else errors.push(`${rel}:${at}：${code}「${name}」在该 HTML 中命中 ${textHits.length} 条，无法唯一定位`);
  }
}
console.log(`[entry-anchors] 注册表 ${rows.length} 行；账本 ${ledRows.length} 行；承接矩阵 ${covRows.length} 行（同名 ${covMapped}、账本中无此 rule_id ${covNotInLedger}）；账本镜像列片段 ${mirrorChecked} 条；被检 Markdown ${mdFiles.length} 份；条目名引用 ${refTotal} 处（注册表原名 ${refByName} 处，正文唯一定位 ${refByText} 处）。`);
if (warns.length) warns.forEach(w => console.log("  提示：" + w));
if (errors.length) {
  console.error(`[entry-anchors] FAIL：${errors.length} 处不合格。`);
  errors.slice(0, 60).forEach(e => console.error("  - " + e));
  if (errors.length > 60) console.error(`  ……另有 ${errors.length - 60} 处未列出。`);
  console.error("  处置：条目改名或 HTML 改动后，重建 docs/prd-audit/entry-registry.csv 并把引用改为现行条目名；一律不得写回行号。");
  process.exit(1);
}
console.log("[entry-anchors] PASS：条目名唯一、注册表条目正文逐字与 HTML 现文一致、引用可唯一定位、正文无行号锚点、账本正文与九个镜像列均与 HTML 现文一致、账本与承接矩阵一一对应。");
