// 文件版本：V0.05
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { BoundsInputs, boundsText, inBounds, inWholeBounds } from "../components/BoundsInputs";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { PermissionButton } from "../security/Can";

// 会员忠诚度运营配置（会员忠诚度 PRD §3 等级 / §6 连续签到 + 生日加倍）。后端新增端点 /api/v1/loyalty/config/*。
type MemberLevelRow = {
  id: string; levelCode: string; levelName: string; levelRank: number;
  upgradeThreshold: number;
  pointMultiplierBasisPoints: number; status: string;
  minUpgradeThreshold?: number | null; maxUpgradeThreshold?: number | null;
  minPointMultiplierBasisPoints?: number | null; maxPointMultiplierBasisPoints?: number | null;
};
type CheckInTierRow = { id: string; projectId?: string | null; streakDays: number; awardPoints: number; minAwardPoints?: number | null; maxAwardPoints?: number | null; status: string };
type BirthdayRuleRow = { id: string; ruleName: string; windowType: string; multiplierBasisPoints: number; minMultiplierBasisPoints?: number | null; maxMultiplierBasisPoints?: number | null; status: string };

const VIEW = ["customer.loyalty.view"];
const MANAGE = ["customer.loyalty.manage"];

const LEVEL_STATUSES: Array<[string, string]> = [["active", "生效"], ["inactive", "停用"], ["archived", "归档"]];
const TIER_STATUSES: Array<[string, string]> = [["active", "生效"], ["inactive", "停用"]];
const WINDOW_TYPES: Array<[string, string]> = [["birthday_day", "生日当天"], ["birthday_month", "生日当月"]];

function label(pairs: Array<[string, string]>, code?: string | null): string {
  return pairs.find(([c]) => c === code)?.[1] ?? code ?? "—";
}
function bpToMultiplier(bp?: number | null): string {
  return bp == null ? "—" : `${(bp / 10000).toFixed(2)} 倍`;
}
const BP = 10000;
// 库里的数带进输入框、输入框换回库里的数；倍率按「倍」填，原样带出不四舍五入，免得数值和它的上下限对不上。
const toText = (value?: number | null, scale = 1) => (value == null ? "" : String(value / scale));
const toNumber = (value: string, scale = 1) => (value.trim() === "" ? null : Math.round(Number(value) * scale));
// 1100-R7（BSM:521；规矩 112）：在用的上下限必填；停用的可以不填，填了照核。
const boundsNeeded = (status: string, min: string, max: string) => status === "active" || min.trim() !== "" || max.trim() !== "";

type LevelForm = { editingId: string; levelCode: string; levelName: string; levelRank: string; upgradeThreshold: string; thresholdMin: string; thresholdMax: string; multiplier: string; multiplierMin: string; multiplierMax: string; status: string };
const EMPTY_LEVEL: LevelForm = { editingId: "", levelCode: "", levelName: "", levelRank: "", upgradeThreshold: "", thresholdMin: "", thresholdMax: "", multiplier: "1.0", multiplierMin: "", multiplierMax: "", status: "active" };
type TierForm = { editingId: string; projectId?: string | null; streakDays: string; awardPoints: string; awardMin: string; awardMax: string; status: string };
const EMPTY_TIER: TierForm = { editingId: "", streakDays: "", awardPoints: "", awardMin: "", awardMax: "", status: "active" };
type BirthdayForm = { editingId: string; ruleName: string; windowType: string; multiplier: string; multiplierMin: string; multiplierMax: string; status: string };
const EMPTY_BIRTHDAY: BirthdayForm = { editingId: "", ruleName: "", windowType: "birthday_day", multiplier: "2.0", multiplierMin: "", multiplierMax: "", status: "active" };

/**
 * 会员等级与忠诚度配置页（ADM-CUS-004）：会员等级档位/升级门槛/积分倍率、连续签到阶梯奖励、生日加倍规则。
 * OBS-13-01（BSM L820）：等级按滚动统计周期内的成长值定级；滚动统计周期、保护期、提前通知天数三项参数全平台统一，在「门票积分、成长值与销售责任」页提交审批。
 * 第十八批第 12 条：会员等级与生日加倍规则全平台一套（BSM L820/L821/L831），仅全国范围账号可写；签到阶梯综合体编号留空即全平台档位
 * （签到发奖只取这一类），填了按综合体（project_id）配置，项目级管理员由登录归属自动绑定（服务层覆盖）。
 * 查看需 customer.loyalty.view，维护需 customer.loyalty.manage。
 * 备注：列表仅显示生效中(active)配置；将某项改为停用/归档后即从列表隐去。
 */
export function MemberLoyaltyConfigPage({ api, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  const [projectId, setProjectId] = React.useState("");
  const [query, setQuery] = React.useState("");
  const [levels, setLevels] = React.useState<MemberLevelRow[]>([]);
  const [tiers, setTiers] = React.useState<CheckInTierRow[]>([]);
  const [birthdays, setBirthdays] = React.useState<BirthdayRuleRow[]>([]);
  const [levelForm, setLevelForm] = React.useState<LevelForm>(EMPTY_LEVEL);
  const [tierForm, setTierForm] = React.useState<TierForm>(EMPTY_TIER);
  const [birthdayForm, setBirthdayForm] = React.useState<BirthdayForm>(EMPTY_BIRTHDAY);

  const qs = query.trim() ? `?project_id=${encodeURIComponent(query.trim())}` : "";
  const { loading, error, reload } = useAdminResource(
    async () => {
      const [lv, ti, bd] = await Promise.all([
        api.get<MemberLevelRow[]>("/api/v1/loyalty/config/member-levels"),
        api.get<CheckInTierRow[]>(`/api/v1/loyalty/config/check-in-tiers${qs}`),
        api.get<BirthdayRuleRow[]>("/api/v1/loyalty/config/birthday-rules"),
      ]);
      setLevels(lv ?? []); setTiers(ti ?? []); setBirthdays(bd ?? []);
    },
    { onError: setGlobalError, fallbackMessage: "会员忠诚度配置读取失败" },
  );

  // 查询按钮改变 committed query 时重取（首次挂载已由 useAdminResource 自身拉取，故跳过）。
  const firstRender = React.useRef(true);
  React.useEffect(() => {
    if (firstRender.current) { firstRender.current = false; return; }
    void reload();
  }, [query, reload]);

  async function saveLevel() {
    if (!levelForm.levelCode.trim() || !levelForm.levelName.trim()) { setGlobalError("请填写等级代码与等级名称"); return; }
    const mult = Math.round(Number(levelForm.multiplier) * 10000);
    if (!Number.isFinite(mult) || mult <= 0) { setGlobalError("积分倍率需为大于 0 的数字（如 1.0、1.5）"); return; }
    if (boundsNeeded(levelForm.status, levelForm.thresholdMin, levelForm.thresholdMax) && !inWholeBounds(levelForm.upgradeThreshold, levelForm.thresholdMin, levelForm.thresholdMax)) {
      setGlobalError("请填写升级门槛的下限和上限（成长值，整数），升级门槛须在上下限内"); return;
    }
    if (boundsNeeded(levelForm.status, levelForm.multiplierMin, levelForm.multiplierMax) && !inBounds(levelForm.multiplier, levelForm.multiplierMin, levelForm.multiplierMax, 1 / BP)) {
      setGlobalError("请填写积分倍率的下限和上限（倍，大于 0），积分倍率须在上下限内"); return;
    }
    await api.post("/api/v1/loyalty/config/member-levels", {
      id: levelForm.editingId || null,
      levelCode: levelForm.levelCode.trim(), levelName: levelForm.levelName.trim(),
      levelRank: Number(levelForm.levelRank) || 0,
      upgradeThreshold: Number(levelForm.upgradeThreshold) || 0,
      minUpgradeThreshold: toNumber(levelForm.thresholdMin), maxUpgradeThreshold: toNumber(levelForm.thresholdMax),
      pointMultiplierBasisPoints: mult, status: levelForm.status,
      minPointMultiplierBasisPoints: toNumber(levelForm.multiplierMin, BP), maxPointMultiplierBasisPoints: toNumber(levelForm.multiplierMax, BP),
    });
    setActionResult({ action: levelForm.editingId ? "member_level_updated" : "member_level_created", levelCode: levelForm.levelCode.trim() });
    setLevelForm(EMPTY_LEVEL); reload();
  }

  async function saveTier() {
    if (Number(tierForm.streakDays) < 1) { setGlobalError("连续签到天数需为不小于 1 的整数"); return; }
    if (Number(tierForm.awardPoints) < 0) { setGlobalError("奖励积分需为不小于 0 的数字"); return; }
    if (boundsNeeded(tierForm.status, tierForm.awardMin, tierForm.awardMax) && !inWholeBounds(tierForm.awardPoints, tierForm.awardMin, tierForm.awardMax)) {
      setGlobalError("请填写奖励积分的下限和上限（整数），奖励积分须在上下限内；不送就都填 0"); return;
    }
    await api.post("/api/v1/loyalty/config/check-in-tiers", {
      id: tierForm.editingId || null, projectId: tierForm.editingId ? tierForm.projectId : projectId.trim(),
      streakDays: Number(tierForm.streakDays), awardPoints: Number(tierForm.awardPoints), status: tierForm.status,
      minAwardPoints: toNumber(tierForm.awardMin), maxAwardPoints: toNumber(tierForm.awardMax),
    });
    setActionResult({ action: tierForm.editingId ? "check_in_tier_updated" : "check_in_tier_created", streakDays: Number(tierForm.streakDays) });
    setTierForm(EMPTY_TIER); reload();
  }

  async function saveBirthday() {
    if (!birthdayForm.ruleName.trim()) { setGlobalError("请填写生日规则名称"); return; }
    const mult = Math.round(Number(birthdayForm.multiplier) * 10000);
    if (!Number.isFinite(mult) || mult <= 10000) { setGlobalError("生日倍率需大于 1.0 倍（如 2.0）"); return; }
    if (boundsNeeded(birthdayForm.status, birthdayForm.multiplierMin, birthdayForm.multiplierMax) && !inBounds(birthdayForm.multiplier, birthdayForm.multiplierMin, birthdayForm.multiplierMax, 1 + 1 / BP)) {
      setGlobalError("请填写生日倍率的下限和上限（倍，大于 1），生日倍率须在上下限内"); return;
    }
    await api.post("/api/v1/loyalty/config/birthday-rules", {
      id: birthdayForm.editingId || null,
      ruleName: birthdayForm.ruleName.trim(), windowType: birthdayForm.windowType,
      multiplierBasisPoints: mult, status: birthdayForm.status,
      minMultiplierBasisPoints: toNumber(birthdayForm.multiplierMin, BP), maxMultiplierBasisPoints: toNumber(birthdayForm.multiplierMax, BP),
    });
    setActionResult({ action: birthdayForm.editingId ? "birthday_rule_updated" : "birthday_rule_created", ruleName: birthdayForm.ruleName.trim() });
    setBirthdayForm(EMPTY_BIRTHDAY); reload();
  }

  return (
    <section data-testid="member-loyalty-config-page">
      <AdminPageHeader
        title="会员等级与忠诚度配置"
        description="会员等级档位/升级门槛/积分倍率与生日加倍规则全平台统一（仅全国范围账号可维护）；签到奖励按全平台档位发放，新增连续签到阶梯时综合体编号留空。改配置不改代码；列表仅显示生效中配置。查看需会员忠诚度查看权限，维护需会员忠诚度维护权限。"
      />
      <div className="admin-form-row" data-testid="loyalty-project-filter">
        <label>综合体编号<input aria-label="综合体编号查询" placeholder="综合体编号（留空看平台缺省）" value={projectId} onChange={(e) => setProjectId(e.target.value)} /></label>
        <button type="button" data-testid="loyalty-query" onClick={() => setQuery(projectId)}>查询该综合体配置</button>
        <span className="admin-muted-action">项目级管理员由登录归属自动绑定，无需填写。</span>
      </div>
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        {/* ---- 会员等级 ---- */}
        <h3>会员等级档位（全平台统一；按滚动统计周期内的成长值定级，达到升级门槛立即升级）</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="member-levels-table">
            <thead><tr><th>排序</th><th>代码</th><th>名称</th><th>升级门槛</th><th>积分倍率</th><th>状态</th><th>操作</th></tr></thead>
            <tbody>
              {levels.map((r) => (
                <tr key={r.id} data-testid={`member-level-${r.id}`}>
                  <td>{r.levelRank}</td><td>{r.levelCode}</td><td>{r.levelName}</td>
                  <td>{r.upgradeThreshold}{boundsText(r.minUpgradeThreshold, r.maxUpgradeThreshold)}</td>
                  <td>{bpToMultiplier(r.pointMultiplierBasisPoints)}{boundsText(r.minPointMultiplierBasisPoints, r.maxPointMultiplierBasisPoints, BP)}</td><td>{label(LEVEL_STATUSES, r.status)}</td>
                  <td><PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`member-level-edit-${r.id}`}
                    onClick={() => setLevelForm({ editingId: r.id, levelCode: r.levelCode, levelName: r.levelName, levelRank: String(r.levelRank), upgradeThreshold: String(r.upgradeThreshold), thresholdMin: toText(r.minUpgradeThreshold), thresholdMax: toText(r.maxUpgradeThreshold), multiplier: toText(r.pointMultiplierBasisPoints, BP), multiplierMin: toText(r.minPointMultiplierBasisPoints, BP), multiplierMax: toText(r.maxPointMultiplierBasisPoints, BP), status: r.status })}>编辑</PermissionButton></td>
                </tr>
              ))}
              {levels.length === 0 && <tr><td colSpan={7} className="admin-muted-action">暂无等级配置。</td></tr>}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="member-level-form">
          <label>代码<input aria-label="等级代码" placeholder="gold" value={levelForm.levelCode} onChange={(e) => setLevelForm({ ...levelForm, levelCode: e.target.value })} /></label>
          <label>名称<input aria-label="等级名称" placeholder="金卡" value={levelForm.levelName} onChange={(e) => setLevelForm({ ...levelForm, levelName: e.target.value })} /></label>
          <label>排序<input aria-label="等级排序" type="number" min="0" value={levelForm.levelRank} onChange={(e) => setLevelForm({ ...levelForm, levelRank: e.target.value })} /></label>
          <label>升级门槛<input aria-label="升级门槛" type="number" min="0" placeholder="滚动统计周期内的成长值" value={levelForm.upgradeThreshold} onChange={(e) => setLevelForm({ ...levelForm, upgradeThreshold: e.target.value })} /></label>
          <BoundsInputs name="升级门槛" unit="成长值" min={levelForm.thresholdMin} max={levelForm.thresholdMax} testId="member-level-threshold" onChange={(thresholdMin, thresholdMax) => setLevelForm({ ...levelForm, thresholdMin, thresholdMax })} />
          <label>积分倍率<input aria-label="积分倍率" type="number" min="0" step="0.1" placeholder="1.0" value={levelForm.multiplier} onChange={(e) => setLevelForm({ ...levelForm, multiplier: e.target.value })} /></label>
          <BoundsInputs name="积分倍率" unit="倍" min={levelForm.multiplierMin} max={levelForm.multiplierMax} testId="member-level-multiplier" onChange={(multiplierMin, multiplierMax) => setLevelForm({ ...levelForm, multiplierMin, multiplierMax })} />
          <label>状态<select aria-label="等级状态" value={levelForm.status} onChange={(e) => setLevelForm({ ...levelForm, status: e.target.value })}>{LEVEL_STATUSES.map(([c, l]) => <option key={c} value={c}>{l}</option>)}</select></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="member-level-save" onClick={() => void saveLevel()}>{levelForm.editingId ? "保存修改" : "新增等级"}</PermissionButton>
          {levelForm.editingId && <button type="button" data-testid="member-level-cancel" onClick={() => setLevelForm(EMPTY_LEVEL)}>取消编辑</button>}
        </div>

        {/* ---- 连续签到阶梯 ---- */}
        <h3>连续签到阶梯奖励（连续签到达天数发对应积分；断签重置）</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="check-in-tiers-table">
            <thead><tr><th>连续天数</th><th>奖励积分</th><th>状态</th><th>操作</th></tr></thead>
            <tbody>
              {tiers.map((r) => (
                <tr key={r.id} data-testid={`check-in-tier-${r.id}`}>
                  <td>{r.streakDays}</td><td>{r.awardPoints}{boundsText(r.minAwardPoints, r.maxAwardPoints)}</td><td>{label(TIER_STATUSES, r.status)}</td>
                  <td><PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`check-in-tier-edit-${r.id}`}
                    onClick={() => setTierForm({ editingId: r.id, projectId: r.projectId ?? null, streakDays: String(r.streakDays), awardPoints: String(r.awardPoints), awardMin: toText(r.minAwardPoints), awardMax: toText(r.maxAwardPoints), status: r.status })}>编辑</PermissionButton></td>
                </tr>
              ))}
              {tiers.length === 0 && <tr><td colSpan={4} className="admin-muted-action">暂无签到阶梯配置。</td></tr>}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="check-in-tier-form">
          <label>连续天数<input aria-label="连续签到天数" type="number" min="1" placeholder="7" value={tierForm.streakDays} onChange={(e) => setTierForm({ ...tierForm, streakDays: e.target.value })} /></label>
          <label>奖励积分<input aria-label="签到奖励积分" type="number" min="0" placeholder="100" value={tierForm.awardPoints} onChange={(e) => setTierForm({ ...tierForm, awardPoints: e.target.value })} /></label>
          <BoundsInputs name="奖励积分" unit="分" min={tierForm.awardMin} max={tierForm.awardMax} testId="check-in-tier-award" onChange={(awardMin, awardMax) => setTierForm({ ...tierForm, awardMin, awardMax })} />
          <label>状态<select aria-label="签到阶梯状态" value={tierForm.status} onChange={(e) => setTierForm({ ...tierForm, status: e.target.value })}>{TIER_STATUSES.map(([c, l]) => <option key={c} value={c}>{l}</option>)}</select></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="check-in-tier-save" onClick={() => void saveTier()}>{tierForm.editingId ? "保存修改" : "新增阶梯"}</PermissionButton>
          {tierForm.editingId && <button type="button" data-testid="check-in-tier-cancel" onClick={() => setTierForm(EMPTY_TIER)}>取消编辑</button>}
        </div>

        {/* ---- 生日加倍 ---- */}
        <h3>生日加倍规则（全平台统一；生日当天/当月消费积分加倍，与等级倍率叠加）</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="birthday-rules-table">
            <thead><tr><th>规则名称</th><th>生效窗口</th><th>倍率</th><th>状态</th><th>操作</th></tr></thead>
            <tbody>
              {birthdays.map((r) => (
                <tr key={r.id} data-testid={`birthday-rule-${r.id}`}>
                  <td>{r.ruleName}</td><td>{label(WINDOW_TYPES, r.windowType)}</td><td>{bpToMultiplier(r.multiplierBasisPoints)}{boundsText(r.minMultiplierBasisPoints, r.maxMultiplierBasisPoints, BP)}</td><td>{label(TIER_STATUSES, r.status)}</td>
                  <td><PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`birthday-rule-edit-${r.id}`}
                    onClick={() => setBirthdayForm({ editingId: r.id, ruleName: r.ruleName, windowType: r.windowType, multiplier: toText(r.multiplierBasisPoints, BP), multiplierMin: toText(r.minMultiplierBasisPoints, BP), multiplierMax: toText(r.maxMultiplierBasisPoints, BP), status: r.status })}>编辑</PermissionButton></td>
                </tr>
              ))}
              {birthdays.length === 0 && <tr><td colSpan={5} className="admin-muted-action">暂无生日加倍规则。</td></tr>}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="birthday-rule-form">
          <label>规则名称<input aria-label="生日规则名称" placeholder="生日双倍积分" value={birthdayForm.ruleName} onChange={(e) => setBirthdayForm({ ...birthdayForm, ruleName: e.target.value })} /></label>
          <label>生效窗口<select aria-label="生日生效窗口" value={birthdayForm.windowType} onChange={(e) => setBirthdayForm({ ...birthdayForm, windowType: e.target.value })}>{WINDOW_TYPES.map(([c, l]) => <option key={c} value={c}>{l}</option>)}</select></label>
          <label>倍率<input aria-label="生日倍率" type="number" min="1" step="0.1" placeholder="2.0" value={birthdayForm.multiplier} onChange={(e) => setBirthdayForm({ ...birthdayForm, multiplier: e.target.value })} /></label>
          <BoundsInputs name="生日倍率" unit="倍" min={birthdayForm.multiplierMin} max={birthdayForm.multiplierMax} testId="birthday-rule-multiplier" onChange={(multiplierMin, multiplierMax) => setBirthdayForm({ ...birthdayForm, multiplierMin, multiplierMax })} />
          <label>状态<select aria-label="生日规则状态" value={birthdayForm.status} onChange={(e) => setBirthdayForm({ ...birthdayForm, status: e.target.value })}>{TIER_STATUSES.map(([c, l]) => <option key={c} value={c}>{l}</option>)}</select></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="birthday-rule-save" onClick={() => void saveBirthday()}>{birthdayForm.editingId ? "保存修改" : "新增规则"}</PermissionButton>
          {birthdayForm.editingId && <button type="button" data-testid="birthday-rule-cancel" onClick={() => setBirthdayForm(EMPTY_BIRTHDAY)}>取消编辑</button>}
        </div>
      </AdminDataState>
    </section>
  );
}
