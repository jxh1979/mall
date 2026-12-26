// 文件版本：V0.07
// ROOT-06 R6：统一发布包构建器与安装向导的沙箱演练（BSM「能自动识别环境的安装包 + 内附教程」条，BSM:1973、1974、1966、1967）。
// ROOT-03 R16：包里登记客人安卓 App（有则带上、教程写包内位置），客人 iPhone App 与微信小程序未登记入口即写「尚未发布」。
// 只在临时目录里跑：COMPLEX_INSTALL_ROOT 指向沙箱根，systemctl/nginx/psql 等系统命令全部换成 PATH 前置的假命令；
// 不碰本机系统、不需数据库与 Maven。环境识别按第十三批操作员裁决第 6 条：插了授权 U 盘即生产，否则测试。
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

const repo = fileURLToPath(new URL("../../", import.meta.url));
const builder = path.join(repo, "tools/release/build-release-package.mjs");
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "release-package-"));
after(() => fs.rmSync(tmp, { recursive: true, force: true }));

const put = (file, text, mode) => {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, text);
  if (mode) fs.chmodSync(file, mode);
};
const read = (file) => fs.readFileSync(file, "utf8");
const sha = (file) => crypto.createHash("sha256").update(fs.readFileSync(file)).digest("hex");
const walk = (dir) => fs.readdirSync(dir, { withFileTypes: true })
  .flatMap((d) => (d.isDirectory() ? walk(path.join(dir, d.name)) : [path.join(dir, d.name)]));

// 假产物：两个环境的员工 App 内容不同，便于核对装上的是哪一个。
const art = path.join(tmp, "art");
put(`${art}/server/complex-api.jar`, "fake-jar");
put(`${art}/server/web/index.html`, "<html>后台</html>");
put(`${art}/clients/staff-android/complex-terminal-test.apk`, "apk-for-test");
put(`${art}/clients/staff-android/complex-terminal-prod.apk`, "apk-for-prod");
// 客人安卓 App 只有测试环境的调试包（生产缺正式包名与中文名时不出）。
put(`${art}/clients/guest-android/complex-customer-test.apk`, "guest-apk-for-test");

const SECRET_NOTE = "do-not-ship-0001";
const entry = (env, host) => ({
  env,
  label: env === "prod" ? "生产环境" : "测试环境",
  public_host: host,
  api_base_url: `https://${host}`,
  allowed_hosts: host,
  tls_cert: `/etc/ssl/complex/${env}.crt`,
  tls_key: `/etc/ssl/complex/${env}.key`,
  guest_entries: { ios: null, wechat: null },
  note_password: SECRET_NOTE,
});

let builds = 0;
function build(mutate = (list) => list) {
  const name = `b${++builds}`;
  const reg = path.join(tmp, `${name}.json`);
  put(reg, JSON.stringify({ environments: mutate([entry("test", "test.example.internal"), entry("prod", "prod.example.internal")]) }));
  const out = path.join(tmp, `out-${name}`);
  const r = spawnSync(process.execPath, [builder, "--environments", reg, "--out", out, "--artifacts-from", art], { encoding: "utf8" });
  const dirs = fs.existsSync(out) ? fs.readdirSync(out).filter((d) => fs.statSync(path.join(out, d)).isDirectory()) : [];
  return { status: r.status, out: r.stdout + r.stderr, pkg: dirs.length === 1 ? path.join(out, dirs[0]) : null };
}

// 假系统命令：记录参数；curl 按 SHIM_HEALTH 返回健康与否；id 永远答 0（当作 sudo 运行）。
const shims = path.join(tmp, "shims");
const shim = (name, body = "") => put(path.join(shims, name), `#!/bin/sh\necho "${name} $*" >> "$SHIM_LOG"\n${body}\nexit 0\n`, 0o755);
shim("id", "echo 0");
for (const name of ["systemctl", "nginx", "useradd", "chown", "journalctl", "umount", "sleep", "apt-get"]) shim(name);
// 插着的盘：沙箱 media/*/* 下的每个目录当作一张已挂载的 U 盘；SHIM_LSBLK 有值时以它为准。没挂载的盘内容放在 SHIM_DISKS/<设备名>，挂载即拷过去。
shim("lsblk", `if [ -n "$SHIM_LSBLK" ]; then printf '%s\\n' "$SHIM_LSBLK"; exit 0; fi
for d in "$COMPLEX_INSTALL_ROOT"/media/*/*; do [ -d "$d" ] && echo "/dev/sdx1 1 part \${d#"$COMPLEX_INSTALL_ROOT"}"; done`);
shim("mount", 'echo "umask $(umask)" >> "$SHIM_LOG"\n[ -z "$SHIM_DISKS" ] || cp -r "$SHIM_DISKS/$(basename "$3")/." "$4"');
// 记下制钥与签名用到的 openssl 参数，核对私钥有没有落过服务器。
shim("openssl", 'exec /usr/bin/openssl "$@"');
// 建库的 SQL 从标准输入来；备份经它跑 pg_dump，SHIM_DUMP=fail 时导不出来；查有效钥匙返回 SHIM_ACTIVE_KEY，fail 时库连不上。
shim("runuser", `case "$*" in *pg_dump*) [ "$SHIM_DUMP" != fail ] || exit 1; echo fake-dump ;;
*master_authority_keys*) [ "$SHIM_ACTIVE_KEY" != fail ] || exit 2; echo "$SHIM_ACTIVE_KEY" ;; *) cat >/dev/null ;; esac`);
// 沙箱目录都在同一块盘上：路径含 /mnt/nas 当作另挂的盘，其余当作本机根盘。
shim("findmnt", 'case "$*" in */mnt/nas*) echo /mnt/nas ;; *) echo / ;; esac');
shim("psql", "cat >/dev/null");
shim("java", "echo 'openjdk version \"21.0.4\" 2024-07-16' >&2");
shim("curl", '[ "$SHIM_HEALTH" = fail ] && exit 7');

let roots = 0;
function newRoot() {
  const root = path.join(tmp, `root${++roots}`);
  for (const env of ["test", "prod"]) {
    put(`${root}/etc/ssl/complex/${env}.crt`, "cert");
    put(`${root}/etc/ssl/complex/${env}.key`, "key");
  }
  put(`${root}/etc/nginx/sites-enabled/default`, "default site");
  fs.mkdirSync(`${root}/run`);
  assert.doesNotMatch(root, /^\/(media|run\/media|mnt)(\/|$)/, "沙箱不能指到真盘的挂载位置");
  return root;
}
function plugUsb(root, at = "media/op/KEY") {
  const usb = `${root}/${at}`;
  fs.mkdirSync(usb, { recursive: true });
  const r = spawnSync("bash", [path.join(repo, "ops/keyvault/generate-keystore.sh"), usb], { encoding: "utf8", input: "" });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  return usb;
}
const pubOf = (usb) => {
  assert.ok(exists(`${usb}/complex-keys/master_authority.key`), "盘里没有不带口令的私钥 master_authority.key");
  return crypto.createPublicKey(read(`${usb}/complex-keys/master_authority.key`)).export({ type: "spki", format: "der" });
};
const fingerprintOf = (usb) => crypto.createHash("sha256").update(pubOf(usb)).digest("hex").slice(0, 16);
const driveHash = (usb) => fs.readdirSync(`${usb}/complex-keys`).map((f) => `${f}:${sha(`${usb}/complex-keys/${f}`)}`).join("\n");
const shimLog = (root) => read(path.join(tmp, `shim-${path.basename(root)}.log`));
const mountLog = (root) => shimLog(root).split("\n").filter((l) => /^(u?mount|umask) /.test(l));
function run(script, root, extra = {}, args = [], input = "") {
  const env = {
    PATH: `${shims}:${process.env.PATH}`, HOME: tmp, COMPLEX_INSTALL_ROOT: root,
    SHIM_LOG: path.join(tmp, `shim-${path.basename(root)}.log`), SUDO_USER: "zhangsan", SHIM_HEALTH: "ok", ...extra,
  };
  const r = spawnSync("bash", [script, ...args], { env, encoding: "utf8", input });
  return { status: r.status, out: r.stdout + r.stderr, stdout: r.stdout };
}
const exists = (p) => fs.existsSync(p);
const currentOf = (root, part) => fs.readlinkSync(`${root}/opt/complex/${part}/current`);
// 先断言前提成立，未实现时以断言失败报红而不是路径错误。
const inPkg = (pkg, name) => { assert.ok(pkg, "构建器未产出安装包"); return path.join(pkg, name); };
const installedAt = (root) => assert.ok(exists(`${root}/etc/complex/install-state.env`), "前一用例未装好");

const full = build();

test("构建器：包内容、哈希、迁移清单、登记表白名单与教程", () => {
  assert.equal(full.status, 0, full.out);
  const pkg = full.pkg;
  for (const f of ["manifest.json", "SHA256SUMS", "安装.sh", "U盘首次制钥.sh", "keyvault/lib.sh", "keyvault/generate-keystore.sh",
    "keyvault/provision-from-usb.sh", "keyvault/verify-provisioned.sh", "keyvault/usb-key.sh", "keyvault/keys.list", "config/install.env",
    "config/nginx-complex.conf.tmpl", "config/complex-api.service.tmpl", "config/complex-backup.sh", "server/complex-api.jar", "server/web/index.html",
    "clients/staff-android/complex-terminal-test.apk", "clients/staff-android/complex-terminal-prod.apk", "教程/使用教程.html"]) {
    assert.ok(exists(path.join(pkg, f)), `包内缺 ${f}`);
  }
  assert.ok(exists(`${pkg}.tar.gz`), "缺同名压缩包");
  const manifest = JSON.parse(read(path.join(pkg, "manifest.json")));
  assert.deepEqual(manifest.environments_supported, ["test", "prod"]);
  for (const f of manifest.files) assert.equal(sha(path.join(pkg, f.path)), f.sha256, f.path);
  const sqlCount = fs.readdirSync(path.join(repo, "backend/src/main/resources/db/migration")).filter((f) => f.endsWith(".sql")).length;
  assert.equal(manifest.migrations.length, sqlCount);
  assert.deepEqual(manifest.clients.staff_android, { test: "complex-terminal-test.apk", prod: "complex-terminal-prod.apk" });
  assert.deepEqual(manifest.clients.guest_ios, { test: null, prod: null });
  assert.deepEqual(manifest.clients.guest_wechat, { test: null, prod: null });
  assert.deepEqual(manifest.clients.guest_android, { test: "complex-customer-test.apk", prod: null }, "客人安卓 App 未登记进包");
  assert.equal(read(path.join(pkg, "clients/guest-android/complex-customer-test.apk")), "guest-apk-for-test");
  assert.ok(!exists(path.join(pkg, "clients/guest-android/complex-customer-prod.apk")));
  assert.equal(spawnSync("sha256sum", ["-c", "SHA256SUMS", "--quiet"], { cwd: pkg }).status, 0);
  for (const file of walk(pkg)) assert.ok(!read(file).includes(SECRET_NOTE), `登记表多余键被带进包：${file}`);

  const guide = read(path.join(pkg, "教程/使用教程.html"));
  assert.doesNotMatch(guide, /(src|href)\s*=\s*["']?https?:|url\(\s*["']?https?:|@import/i, "教程不得引用外链资源");
  assert.doesNotMatch(guide, /@[^@\s<>"']+@/, "教程还有未替换的占位");
  assert.ok(guide.includes("test.example.internal") && guide.includes("prod.example.internal"), "教程未渲染各环境地址");
  // 根路径只给客人提示页、没有登录入口，后台网址须带 /admin。
  assert.ok(guide.includes("<code>https://prod.example.internal/admin</code>"), "教程的后台网址应带 /admin");
  assert.ok(read(path.join(pkg, "安装.sh")).includes('echo "后台网址：https://$PUBLIC_HOST/admin"'), "安装完成时显示的后台网址应带 /admin");
  assert.ok(guide.includes("尚未发布"), "客人端入口缺失时应写尚未发布");
  const rowOf = (label) => guide.match(new RegExp(`<tr><td>${label}</td>.*?</tr>`))?.[0] ?? "";
  assert.match(rowOf("测试环境"), /clients\/guest-android\/complex-customer-test\.apk/, "教程测试环境行应写客人安卓 App 在包内的位置");
  assert.equal((rowOf("测试环境").match(/尚未发布/g) ?? []).length, 2, "测试环境行：客人 iPhone App 与微信小程序写尚未发布");
  assert.equal((rowOf("生产环境").match(/尚未发布/g) ?? []).length, 3, "生产环境行：客人三端都写尚未发布");
  for (const script of ["安装.sh", "U盘首次制钥.sh"]) {
    const messages = [...read(path.join(pkg, script)).matchAll(/\bstop "([^"]+)"/g)].map((m) => m[1]);
    assert.ok(messages.length >= 3, `${script} 停止提示过少`);
    for (const message of messages) {
      assert.ok(!message.includes("$"), `停止提示须为固定文案：${message}`);
      assert.ok(guide.includes(message), `教程第六章缺停止提示：${message}`);
    }
  }
});

test("构建器：登记未齐的环境不进包，两项都未齐即停止", () => {
  const one = build((list) => { list[1].tls_cert = ""; return list; });
  assert.equal(one.status, 0, one.out);
  const manifest = JSON.parse(read(inPkg(one.pkg, "manifest.json")));
  assert.deepEqual(manifest.environments_supported, ["test"]);
  assert.match(manifest.excluded.prod, /登记未齐：缺证书路径/);
  assert.ok(!exists(path.join(one.pkg, "clients/staff-android/complex-terminal-prod.apk")));

  const none = build((list) => { list[0].public_host = ""; list[1].tls_key = ""; return list; });
  assert.notEqual(none.status, 0);
  assert.match(none.out, /没有可安装的环境/);
});

test("出包规则：生产登记齐但没有正式签名的员工 App 即不支持生产", async () => {
  const mod = await import(pathToFileURL(builder).href).catch(() => ({}));
  assert.equal(typeof mod.decideSupportedEnvironments, "function", "构建器须导出 decideSupportedEnvironments");
  const registry = [entry("test", "t.example"), entry("prod", "p.example")];
  const noProdApk = mod.decideSupportedEnvironments(registry, { test: "complex-terminal-test.apk" });
  assert.deepEqual(noProdApk.supported, ["test"]);
  assert.equal(noProdApk.excluded.prod, "缺员工 App 正式签名");
  const both = mod.decideSupportedEnvironments(registry, { test: "a.apk", prod: "b.apk" });
  assert.deepEqual(both.supported, ["test", "prod"]);
});

test("安装：包被改动即停止，什么都不写", () => {
  const copy = path.join(tmp, "tampered");
  inPkg(full.pkg, "安装.sh");
  assert.equal(spawnSync("cp", ["-a", full.pkg, copy]).status, 0);
  fs.appendFileSync(path.join(copy, "server/complex-api.jar"), "x");
  const root = newRoot();
  const r = run(path.join(copy, "安装.sh"), root);
  assert.notEqual(r.status, 0, r.out);
  assert.match(r.out, /安装包已损坏或被改动/);
  assert.ok(!exists(`${root}/opt`) && !exists(`${root}/etc/complex`));
});

test("安装：插了授权 U 盘但本包不支持生产即停止，什么都不写", () => {
  const testOnly = build((list) => { list[1].tls_cert = ""; return list; });
  const root = newRoot();
  plugUsb(root);
  const r = run(inPkg(testOnly.pkg, "安装.sh"), root);
  assert.notEqual(r.status, 0, r.out);
  assert.match(r.out, /本安装包不支持本机环境/);
  assert.match(r.out, /登记未齐/);
  assert.ok(!exists(`${root}/opt`) && !exists(`${root}/etc/complex`));
});

test("安装：本机已有人工部署的系统，安装器不接管", () => {
  const root = newRoot();
  put(`${root}/etc/complex/secrets.env`, "EXISTING_KEY=keep-me\n");
  const before = sha(`${root}/etc/complex/secrets.env`);
  const r = run(inPkg(full.pkg, "安装.sh"), root);
  assert.notEqual(r.status, 0, r.out);
  assert.match(r.out, /安装器不接管/);
  assert.equal(sha(`${root}/etc/complex/secrets.env`), before);
  assert.ok(!exists(`${root}/opt`));
});

const testRoot = newRoot();
test("安装：没插授权 U 盘即装测试环境（首装）", () => {
  const r = run(inPkg(full.pkg, "安装.sh"), testRoot);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /本机识别为：测试环境/);
  assert.match(read(`${testRoot}/etc/complex/complex.env`), /^SPRING_PROFILES_ACTIVE=prod$/m);
  assert.match(read(`${testRoot}/etc/complex/complex.env`), /^COMPLEX_DATABASE_POOL_SIZE=40$/m);
  const verify = spawnSync("bash", [path.join(repo, "ops/keyvault/verify-provisioned.sh"), `${testRoot}/etc/complex/secrets.env`], { encoding: "utf8" });
  assert.equal(verify.status, 0, verify.stdout + verify.stderr);
  assert.deepEqual(fs.readdirSync(`${testRoot}/etc/complex/test-keys`), ["complex-keys"]);
  assert.equal(fs.statSync(`${testRoot}/etc/complex/test-keys/complex-keys/master_authority.key`).mode & 0o777, 0o600);
  // 750-R3：后端账号只能以 root 跑这一个读盘脚本。
  assert.equal(fs.statSync(`${testRoot}/opt/complex/keyvault/usb-key.sh`).mode & 0o777, 0o755);
  assert.ok(exists(`${testRoot}/opt/complex/keyvault/lib.sh`) && exists(`${testRoot}/opt/complex/keyvault/keys.list`));
  assert.equal(read(`${testRoot}/etc/sudoers.d/complex-usb-key`), "complex ALL=(root) NOPASSWD: /opt/complex/keyvault/usb-key.sh\n");
  assert.equal(fs.statSync(`${testRoot}/etc/sudoers.d/complex-usb-key`).mode & 0o777, 0o440);
  assert.ok(!exists(`${testRoot}/etc/complex/initial-admin.env`), "初始管理员口令文件应在装好后删除");
  assert.match(r.out, /初始管理员账号：admin/);
  assert.equal(read(`${testRoot}/opt/complex/clients/current/complex-terminal.apk`), "apk-for-test");
  assert.equal(read(`${testRoot}/opt/complex/api/current/complex-api.jar`), "fake-jar");
  assert.ok(exists(`${testRoot}/opt/complex/web/current/dist/index.html`));
  const site = read(`${testRoot}/etc/nginx/sites-enabled/complex`);
  assert.match(site, /client_max_body_size 60m;/);
  assert.match(site, /location = \/index\.html \{[^}]*add_header Cache-Control "no-cache";/);
  assert.match(site, /server_name test\.example\.internal;/);
  assert.match(site, /ssl_certificate\s+\/etc\/ssl\/complex\/test\.crt;/);
  assert.ok(!exists(`${testRoot}/etc/nginx/sites-enabled/default`));
  const unit = read(`${testRoot}/etc/systemd/system/complex-api.service`);
  assert.match(unit, /EnvironmentFile=\/etc\/complex\/db\.env/);
  assert.match(unit, /User=complex/);
  const state = read(`${testRoot}/etc/complex/install-state.env`);
  assert.match(state, /^INSTALLED_ENV=test$/m);
  assert.match(state, /^INSTALLED_SECRETS_SOURCE=test-local$/m);
  assert.match(read(`${testRoot}/opt/complex/docs/使用教程.html`), /使用教程/);
});

test("安装：测试机插上授权 U 盘（识别为生产）即停止，不能直接改装", () => {
  installedAt(testRoot);
  plugUsb(testRoot);
  const before = sha(`${testRoot}/etc/complex/secrets.env`);
  const r = run(inPkg(full.pkg, "安装.sh"), testRoot);
  assert.notEqual(r.status, 0, r.out);
  assert.match(r.out, /不能直接改装/);
  assert.equal(sha(`${testRoot}/etc/complex/secrets.env`), before);
  fs.rmSync(`${testRoot}/media`, { recursive: true, force: true });
});

test("安装：新版本起不来且有上一版本即自动恢复", () => {
  installedAt(testRoot);
  for (const part of ["api", "web", "clients"]) {
    const base = `${testRoot}/opt/complex/${part}`;
    fs.renameSync(path.join(base, currentOf(testRoot, part)), `${base}/releases/old-1`);
    fs.rmSync(`${base}/current`);
    fs.symlinkSync("releases/old-1", `${base}/current`);
  }
  const r = run(inPkg(full.pkg, "安装.sh"), testRoot, { SHIM_HEALTH: "fail" });
  assert.notEqual(r.status, 0, r.out);
  assert.match(r.out, /新版本启动失败，已自动恢复到上一版本/);
  for (const part of ["api", "web", "clients"]) assert.equal(currentOf(testRoot, part), "releases/old-1");
});

test("安装：首装启动失败即停止并保留初始管理员，重跑装好且口令不变", () => {
  const root = newRoot();
  const failed = run(inPkg(full.pkg, "安装.sh"), root, { SHIM_HEALTH: "fail" });
  assert.notEqual(failed.status, 0, failed.out);
  assert.match(failed.out, /系统启动失败，请把屏幕上的内容拍照发给 IT/);
  const kept = read(`${root}/etc/complex/initial-admin.env`).match(/^COMPLEX_AUTH_PRODUCTION_SEED_ADMIN_PASSWORD=(.+)$/m)?.[1];
  assert.ok(kept && kept.length >= 12, "初始管理员口令应保留且不少于 12 位");
  const rerun = run(inPkg(full.pkg, "安装.sh"), root);
  assert.equal(rerun.status, 0, rerun.out);
  assert.ok(rerun.out.includes(`初始管理员口令：${kept}`), rerun.out);
  assert.match(read(`${root}/var/log/complex/install.log`), /动作=首装/);
});

test("安装：生产首装 U 盘里的钥匙不完整即停止，不生成运行密钥", () => {
  const root = newRoot();
  const keystore = `${plugUsb(root)}/complex-keys/keystore.env`;
  assert.ok(exists(keystore), "盘里没有不带口令的业务密钥 keystore.env");
  put(keystore, read(keystore).replace(/^COMPLEX_KEYVAULT_PII_KEY=.*\n/m, ""));
  const r = run(inPkg(full.pkg, "安装.sh"), root);
  assert.notEqual(r.status, 0, r.out);
  assert.match(r.out, /U 盘里的钥匙已损坏或不是当前有效的授权 U 盘，请联系 IT/);
  assert.ok(!exists(`${root}/etc/complex/secrets.env`));
  assert.ok(!exists(`${root}/opt/complex/api/releases`));
});

test("安装：授权 U 盘已被手工挂在 /mnt 等别处，也识别为生产环境", () => {
  const root = newRoot();
  plugUsb(root, "mnt/usb");
  const r = run(inPkg(full.pkg, "安装.sh"), root, { SHIM_LSBLK: "/dev/sdb1 1 part /mnt/usb" });
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /本机识别为：生产环境/);
});

const prodRoot = newRoot();
test("安装：插了授权 U 盘即装生产环境（首装），换上 U 盘里的强密钥并留痕", () => {
  const usb = plugUsb(prodRoot);
  const r = run(inPkg(full.pkg, "安装.sh"), prodRoot);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /本机识别为：生产环境/);
  assert.equal(read(`${prodRoot}/etc/complex/secrets.env`),
    `${read(`${usb}/complex-keys/keystore.env`)}COMPLEX_MASTER_AUTHORITY_PUBKEY=${pubOf(usb).toString("base64")}\n`);
  assert.ok(!exists(`${prodRoot}/etc/complex/test-keys`));
  assert.equal(read(`${prodRoot}/opt/complex/clients/current/complex-terminal.apk`), "apk-for-prod");
  assert.match(read(`${prodRoot}/etc/nginx/sites-enabled/complex`), /server_name prod\.example\.internal;/);
  const fingerprint = fingerprintOf(usb);
  const lastLog = read(`${prodRoot}/var/log/complex/install.log`).trim().split("\n").at(-1);
  assert.ok(lastLog.includes("zhangsan") && lastLog.includes(fingerprint) && lastLog.includes("生产环境"), lastLog);
  assert.match(read(`${prodRoot}/etc/complex/install-state.env`), /^INSTALLED_SECRETS_SOURCE=usb$/m);
  assert.match(r.out, /请拔出 U 盘交保管人/);
});

test("安装：生产升级插着 U 盘即沿用现有密钥；不插 U 盘被识别为测试即停止", () => {
  installedAt(prodRoot);
  const before = sha(`${prodRoot}/etc/complex/secrets.env`);
  // 换过钥匙后配置里仍是第一把公钥，安装留痕写库里有效那把的指纹。
  const upgraded = run(inPkg(full.pkg, "安装.sh"), prodRoot, { SHIM_ACTIVE_KEY: "feedfacefeedface" });
  assert.equal(upgraded.status, 0, upgraded.out);
  assert.match(read(`${prodRoot}/var/log/complex/install.log`).trim().split("\n").at(-1), /破窗公钥指纹=feedfacefeedface$/);
  assert.equal(sha(`${prodRoot}/etc/complex/secrets.env`), before);
  fs.rmSync(`${prodRoot}/media`, { recursive: true, force: true });
  const unplugged = run(inPkg(full.pkg, "安装.sh"), prodRoot);
  assert.notEqual(unplugged.status, 0, unplugged.out);
  assert.match(unplugged.out, /不能直接改装/);
  assert.equal(sha(`${prodRoot}/etc/complex/secrets.env`), before);
});

const dumps = (root) => (exists(`${root}/var/backups/complex`) ? fs.readdirSync(`${root}/var/backups/complex`).filter((f) => f.endsWith(".dump")) : []);

test("备份：没给第二份位置，装完提示还没有第二份、不写安装完成；每天定时备份已打开", () => {
  const root = newRoot();
  const r = run(inPkg(full.pkg, "安装.sh"), root);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /还没有第二份/);
  assert.doesNotMatch(r.out, /安装完成/);
  assert.match(read(path.join(tmp, `shim-${path.basename(root)}.log`)), /^systemctl enable --now complex-backup\.timer$/m);
  assert.match(read(`${root}/etc/systemd/system/complex-backup.timer`), /^OnCalendar=.* 03:30:00 Asia\/Shanghai$/m);
  const unit = read(`${root}/etc/systemd/system/complex-backup.service`);
  assert.match(unit, /^ExecStart=\/opt\/complex\/backup\/complex-backup\.sh$/m);
  assert.match(unit, /^After=.*postgresql\.service/m, "开机补跑的备份要等数据库起来");
  assert.ok(exists(`${root}/opt/complex/backup/complex-backup.sh`));
});

test("备份：给了 NAS 目录，数据库与附件都拷到第二份；目录没挂载就提示没有第二份", () => {
  const root = newRoot();
  const nas = `${root}/mnt/nas/complex`;
  fs.mkdirSync(nas, { recursive: true });
  put(`${root}/var/lib/complex/evidence-files/a.jpg`, "报损照片");
  const r = run(inPkg(full.pkg, "安装.sh"), root, { NAS_BACKUP_TARGET_DIR: nas });
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /安装完成/);
  assert.ok(exists(`${nas}/db`), "数据库没有拷到第二份");
  assert.equal(fs.readdirSync(`${nas}/db`).length, 1);
  assert.equal(read(`${nas}/files/evidence-files/a.jpg`), "报损照片");
  assert.match(read(`${root}/etc/complex/backup.env`), /^NAS_BACKUP_TARGET_DIR=/m);

  const unmounted = newRoot();
  fs.mkdirSync(`${unmounted}/mnt/empty`, { recursive: true });
  const bad = run(inPkg(full.pkg, "安装.sh"), unmounted, { NAS_BACKUP_TARGET_DIR: `${unmounted}/mnt/empty` });
  assert.match(bad.out, /还没有第二份/);
  assert.match(bad.out, /不存在或没有挂载/);
  assert.doesNotMatch(bad.out, /安装完成/);
  assert.deepEqual(fs.readdirSync(`${unmounted}/mnt/empty`), [], "没挂载的目录在本机硬盘上，不该往里拷");
});

test("备份：本机已删的附件不留在第二份，移到按日期的目录，30 天后清掉", () => {
  const root = newRoot();
  const nas = `${root}/mnt/nas/complex`;
  const cert = `${root}/var/lib/complex/evidence-files/cert.jpg`;
  fs.mkdirSync(nas, { recursive: true });
  put(cert, "学生证");
  const r = run(inPkg(full.pkg, "安装.sh"), root, { NAS_BACKUP_TARGET_DIR: nas });
  assert.equal(r.status, 0, r.out);
  fs.rmSync(cert);
  put(`${nas}/deleted/20200101/evidence-files/old.jpg`, "早已删掉的");
  fs.utimesSync(`${nas}/deleted/20200101`, 1577836800, 1577836800);
  const daily = run(`${root}/opt/complex/backup/complex-backup.sh`, root);
  assert.equal(daily.status, 0, daily.out);
  assert.ok(!exists(`${nas}/files/evidence-files/cert.jpg`), "本机已删的附件还留在第二份");
  assert.deepEqual(fs.readdirSync(`${nas}/deleted`).map((day) => read(`${nas}/deleted/${day}/evidence-files/cert.jpg`)), ["学生证"]);
});

test("备份：升级先备份数据库，备份不成就停、不放新版本；新版本起不来时写明升级前副本在哪", () => {
  const root = newRoot();
  assert.equal(run(inPkg(full.pkg, "安装.sh"), root).status, 0);
  for (const part of ["api", "web", "clients"]) {
    const base = `${root}/opt/complex/${part}`;
    fs.renameSync(path.join(base, currentOf(root, part)), `${base}/releases/old-1`);
    fs.rmSync(`${base}/current`);
    fs.symlinkSync("releases/old-1", `${base}/current`);
  }
  const before = dumps(root).length;
  const stopped = run(inPkg(full.pkg, "安装.sh"), root, { SHIM_DUMP: "fail" });
  assert.notEqual(stopped.status, 0, stopped.out);
  assert.match(stopped.out, /升级前备份失败，没有升级/);
  assert.equal(currentOf(root, "api"), "releases/old-1");
  assert.equal(dumps(root).length, before, "没导出来的半截文件不能留作备份");

  const failed = run(inPkg(full.pkg, "安装.sh"), root, { SHIM_HEALTH: "fail" });
  assert.match(failed.out, /已自动恢复到上一版本/);
  assert.equal(dumps(root).length, before + 1);
  assert.ok(failed.out.includes(dumps(root).at(-1)), failed.out);
});

test("U盘首次制钥：不问口令，空 U 盘做成钥匙、盘里只有两个文件；已有钥匙的 U 盘不能重做", () => {
  const script = inPkg(full.pkg, "U盘首次制钥.sh");
  const root = newRoot();
  const usb = `${root}/media/op/BLANK`;
  fs.mkdirSync(usb, { recursive: true });
  const made = run(script, root);
  assert.equal(made.status, 0, made.out);
  assert.deepEqual(fs.readdirSync(`${usb}/complex-keys`).sort(), ["keystore.env", "master_authority.key"]);
  assert.match(made.out, /安全基线台账/);
  assert.doesNotMatch(made.out, /备份|备用|复制一份/, "不预制备用钥匙（PGM:868）");

  const before = driveHash(usb);
  const again = run(script, root);
  assert.notEqual(again.status, 0, again.out);
  assert.match(again.out, /此 U 盘已有钥匙，不能重做；更换请登录后台，在「访问治理工作台」的「最高权限钥匙」里办/);
  assert.equal(driveHash(usb), before);
});

test("U盘首次制钥：以前带口令的旧盘可以直接重做，旧文件清掉", () => {
  const root = newRoot();
  const keys = `${root}/media/op/OLD/complex-keys`;
  for (const f of ["keystore.env.enc", "manifest.json", "master_authority.key.enc", "master_authority.pub.b64"]) put(`${keys}/${f}`, "旧");
  const r = run(inPkg(full.pkg, "U盘首次制钥.sh"), root);
  assert.equal(r.status, 0, r.out);
  assert.deepEqual(fs.readdirSync(keys).sort(), ["keystore.env", "master_authority.key"]);
});

test("托管：盘里的钥匙缺一项或私钥坏了，原有运行密钥一个字节都不动、不留临时文件", () => {
  const root = newRoot();
  const usb = plugUsb(root);
  const target = `${root}/etc/complex/secrets.env`;
  put(target, "EXISTING_KEY=keep-me\n");
  const provision = () => run(path.join(repo, "ops/keyvault/provision-from-usb.sh"), root, {}, [usb, target]);
  const keystore = `${usb}/complex-keys/keystore.env`;
  const key = `${usb}/complex-keys/master_authority.key`;
  assert.ok(exists(keystore) && exists(key), "盘里应是不带口令的两个文件");
  const good = { [keystore]: read(keystore), [key]: read(key) };
  for (const [file, bad] of [[keystore, good[keystore].replace(/^COMPLEX_TICKET_SIGNING_SECRET=.*\n/m, "")], [key, "坏的私钥"]]) {
    put(file, bad);
    const r = provision();
    assert.notEqual(r.status, 0, r.out);
    assert.equal(read(target), "EXISTING_KEY=keep-me\n");
    assert.deepEqual(fs.readdirSync(path.dirname(target)), ["secrets.env"]);
    put(file, good[file]);
  }
  const ok = provision();
  assert.equal(ok.status, 0, ok.out);
  assert.equal(read(target), `${good[keystore]}COMPLEX_MASTER_AUTHORITY_PUBKEY=${pubOf(usb).toString("base64")}\n`);
});

// 750-R5（PGM:868「旧U盘立即不能再用于密钥托管」）：装过的机器先对库里登记的有效钥匙。
test("托管：装过的机器只认当前有效那张盘，旧盘和查不到有效钥匙时都停，运行密钥不动", () => {
  const root = newRoot();
  const usb = plugUsb(root);
  const target = `${root}/etc/complex/secrets.env`;
  const provision = (SHIM_ACTIVE_KEY) => run(path.join(repo, "ops/keyvault/provision-from-usb.sh"), root, { SHIM_ACTIVE_KEY }, [usb, target]);
  const refused = (active, message) => {
    const r = provision(active);
    assert.notEqual(r.status, 0, r.out);
    assert.match(r.out, message);
  };
  const fresh = provision("fail");
  assert.equal(fresh.status, 0, `没装过的机器不查库：${fresh.out}`);
  const good = read(target);

  const inUse = "COMPLEX_MASTER_AUTHORITY_PUBKEY=in-use\n";
  put(target, inUse);
  refused("0000000000000000", /这不是当前有效的授权 U 盘/);
  refused("fail", /查不到当前有效的钥匙，请先启动数据库/);
  assert.equal(read(target), inUse);
  assert.deepEqual(fs.readdirSync(path.dirname(target)), ["secrets.env"]);
  for (const active of [fingerprintOf(usb), ""]) {
    put(target, inUse);
    const r = provision(active);
    assert.equal(r.status, 0, r.out);
    assert.equal(read(target), good);
  }

  // 运行配置丢了、只剩安装记录，旧盘同样不行。
  fs.rmSync(target);
  put(`${root}/etc/complex/install-state.env`, "INSTALLED_ENV=prod\n");
  refused("0000000000000000", /这不是当前有效的授权 U 盘/);
  assert.ok(!exists(target));
});

// 750-R3（规矩 78、79）：盘插在服务器上时由后端经 sudo 调 usb-key.sh，现挂、现签、现卸。
const KEY_NAMES = read(path.join(repo, "ops/keyvault/keys.list")).split("\n").filter((l) => l && !l.startsWith("#"));
const LIVE_KEYS = KEY_NAMES.map((name, i) => `${name}=live-secret-${i}-0123456789abcdef0123456789\n`).join("");
const usbKey = (root, args, input = "", extra = {}) => run(path.join(repo, "ops/keyvault/usb-key.sh"), root, extra, args, input);
function proofOf(r) {
  assert.equal(r.status, 0, r.out);
  const lines = r.stdout.split("\n");
  assert.equal(lines.length, 4, r.stdout);
  return { pub: Buffer.from(lines[0], "base64"), digest: lines[1], signature: Buffer.from(lines[2], "base64") };
}
const verified = (pub, text, signature) =>
  crypto.verify(null, Buffer.from(text), crypto.createPublicKey({ key: pub, format: "der", type: "spki" }), signature);

test("读盘签名：两张盘都插着按指纹找，签名只有那把钥匙验得过；没有这把钥匙退出 3 且不出声", () => {
  const root = newRoot();
  const [a, b] = [plugUsb(root, "media/op/A"), plugUsb(root, "media/op/B")];
  const proof = proofOf(usbKey(root, ["sign", fingerprintOf(b), "challenge-1"]));
  assert.deepEqual(proof.pub, pubOf(b));
  assert.equal(proof.digest, sha(`${b}/complex-keys/keystore.env`));
  assert.ok(verified(pubOf(b), "challenge-1", proof.signature));
  assert.ok(!verified(pubOf(a), "challenge-1", proof.signature));

  const stranger = usbKey(root, ["sign", "0000000000000000", "challenge-1"]);
  assert.equal(stranger.status, 3, stranger.out);
  assert.equal(stranger.stdout, "");
  assert.equal(usbKey(root, ["sign", fingerprintOf(b)]).status, 64);
});

// FAT、exFAT 盘不存文件权限，挂上后全部文件按挂载时的 umask 显示；不是 077 的话，挂着时本机别的账号也读得到私钥。
test("读盘签名：盘插着没挂载的只读挂上、别的账号读不到，签完就卸", () => {
  const root = newRoot();
  const usb = plugUsb(root, "disks/sdb1");
  const unmounted = { SHIM_LSBLK: "/dev/sda1 0 part /\n/dev/sdb1 1 part ", SHIM_DISKS: `${root}/disks` };
  const proof = proofOf(usbKey(root, ["sign", fingerprintOf(usb), "challenge-1"], "", unmounted));
  assert.ok(verified(pubOf(usb), "challenge-1", proof.signature));
  const at = `${root}/run/complex-usb/sdb1`;
  assert.deepEqual(mountLog(root), [`mount -o ro,nosuid,nodev,noexec /dev/sdb1 ${at}`, "umask 0077", `umount ${at}`]);
});

test("读盘签名：media 下残留的普通目录不当成盘；盘拔了即退出 3", () => {
  const root = newRoot();
  const usb = plugUsb(root);
  const r = usbKey(root, ["sign", fingerprintOf(usb), "challenge-1"], "", { SHIM_LSBLK: "/dev/sda1 0 part /" });
  assert.equal(r.status, 3, r.out);
  assert.equal(r.stdout, "");
});

test("读盘签名：桌面系统自动挂上的盘，卷标里有空格、中文也认得（lsblk 把这些字符写成转义）", () => {
  const root = newRoot();
  const usb = plugUsb(root, "media/op/新 加卷");
  const escaped = [...Buffer.from("/media/op/新 加卷")].map((b) => (b > 0x20 && b < 0x7f ? String.fromCharCode(b) : `\\x${b.toString(16)}`)).join("");
  const proof = proofOf(usbKey(root, ["sign", fingerprintOf(usb), "challenge-1"], "", { SHIM_LSBLK: `/dev/sdb1 1 part ${escaped}` }));
  assert.deepEqual(proof.pub, pubOf(usb));
});

test("做新盘：只写另一张盘，有效那张始终只读；业务密钥照标准输入原样写进新盘", () => {
  const root = newRoot();
  const active = plugUsb(root, "media/op/ACTIVE");
  const blank = `${root}/media/op/BLANK`;
  fs.mkdirSync(blank);
  const before = driveHash(active);
  const proof = proofOf(usbKey(root, ["make", fingerprintOf(active), "challenge-1"], LIVE_KEYS));
  assert.equal(driveHash(active), before);
  assert.deepEqual(proof.pub, pubOf(blank));
  assert.ok(verified(pubOf(blank), "challenge-1", proof.signature));
  assert.equal(read(`${blank}/complex-keys/keystore.env`), LIVE_KEYS);
  assert.equal(proof.digest, crypto.createHash("sha256").update(LIVE_KEYS).digest("hex"));
  assert.deepEqual(shimLog(root).split("\n").filter((l) => l.includes("remount,rw")), [`mount -o remount,rw ${blank}`]);
});

// 160 和没有桌面的服务器不会自动挂盘，更换走的都是这条路。
test("做新盘：两张盘都没挂载的，有效那张自始至终只读挂，只有新盘转成可写，做完都卸下", () => {
  const root = newRoot();
  const active = plugUsb(root, "disks/sdb1");
  fs.mkdirSync(`${root}/disks/sdc1`);
  const [sdb1, sdc1] = ["sdb1", "sdc1"].map((name) => `${root}/run/complex-usb/${name}`);
  const proof = proofOf(usbKey(root, ["make", fingerprintOf(active), "challenge-1"], LIVE_KEYS,
    { SHIM_LSBLK: "/dev/sdb1 1 part \n/dev/sdc1 1 part ", SHIM_DISKS: `${root}/disks` }));
  assert.deepEqual(proof.pub, pubOf(sdc1));
  assert.ok(verified(proof.pub, "challenge-1", proof.signature));
  assert.equal(driveHash(sdb1), driveHash(active));
  const readOnly = ["sdb1", "sdc1"].flatMap((name) => [`mount -o ro,nosuid,nodev,noexec /dev/${name} ${root}/run/complex-usb/${name}`, "umask 0077"]);
  const off = [`umount ${sdb1}`, `umount ${sdc1}`];
  assert.deepEqual(mountLog(root), [...readOnly, `mount -o remount,rw ${sdc1}`, "umask 0077", ...off, ...readOnly, ...off]);
});

test("做新盘：要写的盘不是恰好一张即退出 4，业务密钥缺一项即停，都不写盘", () => {
  const root = newRoot();
  const active = plugUsb(root, "media/op/ACTIVE");
  const before = driveHash(active);
  const make = (input) => usbKey(root, ["make", fingerprintOf(active), "challenge-1"], input);
  assert.equal(make(LIVE_KEYS).status, 4);
  fs.mkdirSync(`${root}/media/op/B1`);
  const missing = make(LIVE_KEYS.replace(/^COMPLEX_EXPORT_PASSWORD_SECRET=.*\n/m, ""));
  assert.notEqual(missing.status, 0, missing.out);
  assert.match(missing.out, /COMPLEX_EXPORT_PASSWORD_SECRET/);
  assert.equal(missing.stdout, "");
  fs.mkdirSync(`${root}/media/op/B2`);
  assert.equal(make(LIVE_KEYS).status, 4);
  assert.deepEqual([...fs.readdirSync(`${root}/media/op/B1`), ...fs.readdirSync(`${root}/media/op/B2`)], []);
  assert.equal(driveHash(active), before);
});

test("私钥和业务密钥不落服务器：私钥直接生成在盘上，制钥不用临时文件，命令参数、运行目录和屏幕输出里都没有", () => {
  const root = newRoot();
  // 制钥脚本若还用临时文件，会因为这个临时目录不存在而失败。
  const TMPDIR = `${root}/no-such-tmp`;
  const active = `${root}/media/op/FIRST`;
  fs.mkdirSync(active, { recursive: true });
  const first = run(inPkg(full.pkg, "U盘首次制钥.sh"), root, { TMPDIR });
  assert.equal(first.status, 0, first.out);
  const signed = usbKey(root, ["sign", fingerprintOf(active), "challenge-1"], "", { TMPDIR });
  fs.mkdirSync(`${root}/media/op/SECOND`);
  const made = usbKey(root, ["make", fingerprintOf(active), "challenge-2"], LIVE_KEYS, { TMPDIR });
  assert.equal(signed.status + made.status, 0, signed.out + made.out);

  const outs = [...shimLog(root).matchAll(/^openssl genpkey .*-out (\S+)$/gm)].map((m) => m[1]);
  assert.deepEqual(outs, ["FIRST", "SECOND"].map((n) => `${root}/media/op/${n}/complex-keys/master_authority.key`));
  const secrets = (LIVE_KEYS + read(`${active}/complex-keys/keystore.env`)).trimEnd().split("\n").map((l) => l.slice(l.indexOf("=") + 1));
  const places = { 屏幕输出: first.out + signed.out + made.out, 命令参数: shimLog(root), 运行目录: walk(`${root}/run`).map(read).join("") };
  for (const [place, text] of Object.entries(places)) {
    for (const secret of ["PRIVATE KEY", ...secrets]) assert.ok(!text.includes(secret), `${place}里出现了密钥内容`);
  }
});

test("守护：脚本和教程里不再有钥匙口令，也不再让人去服务器上跑命令拿签名", () => {
  for (const dir of ["ops", "tools/release"]) {
    for (const file of walk(path.join(repo, dir)).filter((f) => !f.endsWith(".test.mjs"))) {
      assert.doesNotMatch(read(file), /KEYVAULT_PASS|口令至少|钥匙口令|sign-challenge/, path.relative(repo, file));
    }
  }
});
