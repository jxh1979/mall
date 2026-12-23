// 文件版本：V0.02
// ops/160 发布、回滚、备份、检查脚本的沙箱演练（整仓审计第 855、869、877 条）。
// 只在临时目录里跑：脚本拷出来把 /etc、/opt、/var/log 下的 complex 路径换成沙箱路径，系统命令全部换成 PATH 前置的假命令；
// 不读本机配置，不碰真实服务、容器、数据库与 NAS。rsync 用真的，目标是临时目录。
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const repo = fileURLToPath(new URL("../", import.meta.url));
const tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "ops160-")));
const children = [];
after(() => {
  children.forEach((c) => c.kill());
  fs.rmSync(tmp, { recursive: true, force: true });
});

const put = (file, text, mode) => {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, text);
  if (mode) fs.chmodSync(file, mode);
};
const read = (file) => fs.readFileSync(file, "utf8");

const shims = path.join(tmp, "shims");
const shim = (name, body = "") => put(path.join(shims, name), `#!/bin/sh\necho "${name} $*" >> "$SHIM_LOG"\n${body}\nexit 0\n`, 0o755);
for (const name of ["npm", "pkill", "setsid", "java", "psql", "pg_isready", "sleep"]) shim(name);
shim("sudo", 'exec "$@"');
// 160 的服务是用户级：带 --user 的都成功，系统级 status 查不到。
shim("systemctl", '[ "$1" = --user ] || exit 4');
shim("curl", '[ -z "$SHIM_WEB" ] || printf 200');
shim("ss", '[ -z "$SHIM_PID" ] || echo "LISTEN 0 100 *:8080 *:* users:((\\"java\\",pid=$SHIM_PID,fd=9))"');
// SHIM_CONTAINERS：在跑的容器名；不在跑时 docker exec 报错退出。
shim("docker", `case "$1" in
  ps) for c in $SHIM_CONTAINERS; do echo "$c"; done ;;
  exec) case " $SHIM_CONTAINERS " in *" $2 "*) echo fake-dump ;; *) echo "No such container: $2" >&2; exit 1 ;; esac ;;
esac`);
// 部署脚本只用 node 打包后端。
shim("node", "mkdir -p backend/target && echo new-jar > backend/target/complex-api.jar");

let boxes = 0;
function box() {
  const root = path.join(tmp, `box${++boxes}`);
  const project = `${root}/project`;
  for (const name of fs.readdirSync(path.join(repo, "ops/160")).filter((f) => f.endsWith(".sh"))) {
    put(`${project}/ops/160/${name}`,
      read(path.join(repo, "ops/160", name)).replace(/\/(etc|opt|var\/log)\/complex\b/g, `${root}$&`), 0o755);
  }
  fs.cpSync(path.join(repo, "ops/keyvault"), `${project}/ops/keyvault`, { recursive: true });
  put(`${root}/etc/complex/complex.env`, [
    "COMPLEX_DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/complex", "COMPLEX_DATABASE_USERNAME=u", "COMPLEX_DATABASE_PASSWORD=p",
    `COMPLEX_EVIDENCE_ATTACHMENT_DIR=${root}/files/evidence`, "",
  ].join("\n"));
  const api = `${root}/opt/complex/api`;
  for (const id of ["20260101-000000", "20260102-000000"]) put(`${api}/releases/${id}/complex-api.jar`, `jar-${id}`);
  fs.symlinkSync(`${api}/releases/20260102-000000`, `${api}/current`);
  return { root, project, api, nas: `${root}/nas`, log: `${root}/shim.log` };
}
function run(b, name, args = [], extra = {}) {
  const r = spawnSync("bash", [`${b.project}/ops/160/${name}`, ...args], {
    encoding: "utf8",
    env: {
      PATH: `${shims}:${process.env.PATH}`, HOME: `${b.root}/home`, SHIM_LOG: b.log, SHIM_CONTAINERS: "complex-postgres",
      COMPLEX_PROJECT_DIR: b.project, NAS_BACKUP_TARGET_DIR: b.nas, ALLOW_UNENCRYPTED_BACKUPS: "true", ...extra,
    },
  });
  return { status: r.status, out: r.stdout + r.stderr };
}
const releaseOf = (b) => path.basename(fs.readlinkSync(`${b.api}/current`));
const archives = (dir) => (fs.existsSync(dir) ? fs.readdirSync(dir).filter((f) => f.endsWith(".tar.gz")) : []);
/** 起一个打开着某版本 jar 的真进程，充当监听 8080 的后端。 */
function running(b, id) {
  const fd = fs.openSync(`${b.api}/releases/${id}/complex-api.jar`, "r");
  const child = spawn("sleep", ["600"], { stdio: ["ignore", "ignore", "ignore", fd] });
  fs.closeSync(fd);
  children.push(child);
  return { SHIM_PID: String(child.pid) };
}

test("877：没有 Redis、NATS、MinIO 容器也能过发布前检查和健康检查，缺数据库容器仍拦下", () => {
  const b = box();
  const check = run(b, "complex-runtime-config-check.sh");
  assert.equal(check.status, 0, check.out);
  const health = run(b, "complex-health-check.sh", [], { SHIM_WEB: "1" });
  assert.equal(health.status, 0, health.out);
  for (const name of ["complex-runtime-config-check.sh", "complex-health-check.sh"]) {
    const down = run(b, name, [], { SHIM_WEB: "1", SHIM_CONTAINERS: "" });
    assert.notEqual(down.status, 0, down.out);
    assert.match(down.out, /complex-postgres/);
  }
});

test("877：密钥清单里的每个键后端都在读", () => {
  const yml = read(path.join(repo, "backend/src/main/resources/application.yml"));
  const keys = read(path.join(repo, "ops/keyvault/keys.list")).split("\n").filter((l) => l && !l.startsWith("#"));
  assert.deepEqual(keys.filter((k) => !yml.includes(`\${${k}`)), []);
});

test("869：服务是用户级时回滚重启的是用户级服务，核对跑着的是目标版本才报成功", () => {
  const b = box();
  const r = run(b, "complex-rollback-api.sh", ["20260101-000000"], running(b, "20260101-000000"));
  assert.equal(r.status, 0, r.out);
  assert.match(read(b.log), /^systemctl --user restart complex-api\.service$/m);
  assert.match(r.out, /API rolled back to: 20260101-000000/);
  assert.equal(releaseOf(b), "20260101-000000");
});

test("869：回滚后跑着的仍是坏版本即报失败", () => {
  const b = box();
  const r = run(b, "complex-rollback-api.sh", ["20260101-000000"], running(b, "20260102-000000"));
  assert.notEqual(r.status, 0, r.out);
  assert.doesNotMatch(r.out, /API rolled back to/);
  assert.match(r.out, /RUNNING RELEASE MISMATCH/);
});

test("855：数据库没导出来就不算备份完成", () => {
  const b = box();
  const r = run(b, "complex-backup.sh", ["daily"], { SHIM_CONTAINERS: "" });
  assert.notEqual(r.status, 0, r.out);
  assert.doesNotMatch(r.out, /Backup completed/);
  assert.deepEqual(archives(`${b.nas}/daily`), []);
});

test("855：附件与点单图片增量同步到 NAS，目录取后端配置、没设用默认", () => {
  const b = box();
  put(`${b.root}/files/evidence/a.jpg`, "报损照片");
  put(`${b.api}/data/bar-images/b.png`, "商品图");
  const r = run(b, "complex-backup.sh", ["daily"]);
  assert.equal(r.status, 0, r.out);
  assert.equal(archives(`${b.nas}/daily`).length, 1);
  const copied = ["evidence-files/a.jpg", "bar-images/b.png"].map((f) => `${b.nas}/attachments/${f}`);
  assert.deepEqual(copied.filter((f) => !fs.existsSync(f)), [], "附件没有同步到 NAS");
});

test("855：本机已删的附件不留在 NAS 的 attachments，移到按日期的目录，30 天后清掉", () => {
  const b = box();
  const cert = `${b.root}/files/evidence/cert.jpg`;
  put(cert, "学生证");
  assert.equal(run(b, "complex-backup.sh", ["daily"]).status, 0);
  fs.rmSync(cert);
  put(`${b.nas}/attachments-deleted/20200101/evidence-files/old.jpg`, "早已删掉的");
  fs.utimesSync(`${b.nas}/attachments-deleted/20200101`, 1577836800, 1577836800);
  const r = run(b, "complex-backup.sh", ["daily"]);
  assert.equal(r.status, 0, r.out);
  assert.ok(!fs.existsSync(`${b.nas}/attachments/evidence-files/cert.jpg`), "本机已删的附件还留在 NAS");
  const days = fs.readdirSync(`${b.nas}/attachments-deleted`);
  assert.deepEqual(days.map((day) => read(`${b.nas}/attachments-deleted/${day}/evidence-files/cert.jpg`)), ["学生证"]);
});

test("855：发布在切换版本之前先备份数据库；备份不成就不切换", () => {
  const ok = box();
  const done = run(ok, "complex-deploy-api.sh", [], { SHIM_PID: "" });
  assert.equal(archives(`${ok.root}/opt/complex/backups/pre-deploy`).length, 1, `发布前没有备份：${done.out}`);
  assert.notEqual(releaseOf(ok), "20260102-000000");
  assert.equal(fs.statSync(`${ok.root}/opt/complex/keyvault/usb-key.sh`).mode & 0o777, 0o755, "读盘脚本没有随发布放好");

  const bad = box();
  const failed = run(bad, "complex-deploy-api.sh", [], { SHIM_CONTAINERS: "", REQUIRE_CONTAINERS: "false" });
  assert.notEqual(failed.status, 0, failed.out);
  assert.equal(releaseOf(bad), "20260102-000000", "备份失败仍切换了版本");
});
