// 文件版本：V0.06
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { BoundsInputs, boundsText, inBounds, inWholeBounds } from "../components/BoundsInputs";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { PermissionButton } from "../security/Can";
import { useScopeBusinessDate } from "../hooks/useScopeBusinessDate";
import { EFFECTIVE_FROM_REQUIRED, SavedNotice, VersionCells, VersionHeads, WithdrawDraft, isInUse, savedText, type ConfigVersion } from "./configVersions";

// 会员忠诚度运营配置（会员忠诚度 PRD §3 等级 / §6 连续签到 + 生日加倍）。后端新增端点 /api/v1/loyalty/config/*。
type MemberLevelRow = ConfigVersion & {
  levelCode: string; levelName: string; levelRank: number;
  upgradeThreshold: number;
  pointMultiplierBasisPoints: number;
  minUpgradeThreshold?: number | null; maxUpgradeThreshold?: number | null;
  minPointMultiplierBasisPoints?: number | null; maxPointMultiplierBasisPoints?: number | null;
};
type CheckInTierRow = ConfigVersion & { projectId?: string | null; streakDays: number; awardPoints: number; minAwardPoints?: number | null; maxAwardPoints?: number | null };
type BirthdayRuleRow = ConfigVersion & { ruleName: string; windowType: string; multiplierBasisPoints: number; minMultiplierBasisPoints?: number | null; maxMultiplierBasisPoints?: number | null };

const VIEW = ["customer.loyalty.view"];
const MANAGE = ["customer.loyalty.manage"];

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

// editing＝从在用那一版带出来的：等级代码、签到天数和它的综合体不能改，提交的是新的一版。
type LevelForm = { editing: boolean; levelCode: string; levelName: string; levelRank: string; upgradeThreshold: string; thresholdMin: string; thresholdMax: string; multiplier: string; multiplierMin: string; multiplierMax: string; effectiveFrom: string };
const EMPTY_LEVEL: LevelForm = { editing: false, levelCode: "", levelName: "", levelRank: "", upgradeThreshold: "", thresholdMin: "", thresholdMax: "", multiplier: "1.0", multiplierMin: "", multiplierMax: "", effectiveFrom: "" };
type TierForm = { editing: boolean; projectId?: string | null; streakDays: string; awardPoints: string; awardMin: string; awardMax: string; effectiveFrom: string };
const EMPTY_TIER: TierForm = { editing: false, streakDays: "", awardPoints: "", awardMin: "", awardMax: "", effectiveFrom: "" };
type BirthdayForm = { editing: boolean; ruleName: string; windowType: string; multiplier: string; multiplierMin: string; multiplierMax: string; effectiveFrom: string };
const EMPTY_BIRTHDAY: BirthdayForm = { editing: false, ruleName: "", windowType: "birthday_day", multiplier: "2.0", multiplierMin: "", multiplierMax: "", effectiveFrom: "" };

/**
 * 会员等级与忠诚度配置页（ADM-CUS-004）：会员等级档位/升级门槛/积分倍率、连续签到阶梯奖励、生日加倍规则。
 * OBS-13-01（BSM L820）：等级按滚动统计周期内的成长值定级；滚动统计周期、保护期、提前通知天数三项参数全平台统一，在「门票积分、成长值与销售责任」页提交审批。
 * 第十八批第 12 条：会员等级与生日加倍规则全平台一套（BSM L820/L821/L831），仅全国范围账号可写；签到阶梯综合体编号留空即全平台档位
 * （签到发奖只取这一类），填了按综合体（project_id）配置，项目级管理员由登录归属自动绑定（服务层覆盖）。
 * 查看需 customer.loyalty.view，维护需 customer.loyalty.manage。
 * 第 1136 条 1136-R8：每次提交都是新的一版，填生效起始日期、换人复核转正；列表按版本列（在用、待复核、待生效、已被替换）。
 */
export function MemberLoyaltyConfigPage({ api, user, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  const [projectId, setProjectId] = React.useState("");
  const [query, setQuery] = React.useState("");
  const [levels, setLevels] = React.useState<MemberLevelRow[]>([]);
  const [tiers, setTiers] = React.useState<CheckInTierRow[]>([]);
  const [birthdays, setBirthdays] = React.useState<BirthdayRuleRow[]>([]);
  const [levelForm, setLevelForm] = React.useState<LevelForm>(EMPTY_LEVEL);
  const [tierForm, setTierForm] = React.useState<TierForm>(EMPTY_TIER);
  const [birthdayForm, setBirthdayForm] = React.useState<BirthdayForm>(EMPTY_BIRTHDAY);
  const [notice, setNotice] = React.useState({ at: "", text: "" });
  const businessDate = useScopeBusinessDate(api, null, null, true);
  const tierProject = tierForm.editing ? tierForm.projectId ?? null : projectId.trim() || null;
  const tierBusinessDate = useScopeBusinessDate(api, tierProject, null, tierProject !== null);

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

  // 被拒（如倍率没按顺序改、没有全国范围）把后端的话写出来，表单留着。
  async function submit(at: string, path: string, body: Record<string, unknown>, onSaved: () => void) {
    setGlobalError(null);
    try {
      setNotice({ at, text: savedText(await api.post<ConfigVersion>(`/api/v1/loyalty/config/${path}`, body)) });
      onSaved();
      void reload();
    } catch (error) {
      setGlobalError(error instanceof Error ? error.message : "提交失败");
    }
  }
  const versionActions = (row: ConfigVersion, configType: string, editTestId: string, edit: () => void) => (
    <td>
      {isInUse(row) ? <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={editTestId} onClick={edit}>修改</PermissionButton> : null}
      <WithdrawDraft api={api} user={user} effectivePermissions={effectivePermissions} setGlobalError={setGlobalError} permissions={MANAGE}
        configType={configType} row={row} onDone={() => { setNotice({ at: "", text: "" }); void reload(); }} />
    </td>
  );

  async function saveLevel() {
    if (!levelForm.levelCode.trim() || !levelForm.levelName.trim()) { setGlobalError("请填写等级代码与等级名称"); return; }
    const mult = Math.round(Number(levelForm.multiplier) * 10000);
    if (!Number.isFinite(mult) || mult <= 0) { setGlobalError("积分倍率需为大于 0 的数字（如 1.0、1.5）"); return; }
    if (!inWholeBounds(levelForm.upgradeThreshold, levelForm.thresholdMin, levelForm.thresholdMax)) {
      setGlobalError("请填写升级门槛的下限和上限（成长值，整数），升级门槛须在上下限内"); return;
    }
    if (!inBounds(levelForm.multiplier, levelForm.multiplierMin, levelForm.multiplierMax, 1 / BP)) {
      setGlobalError("请填写积分倍率的下限和上限（倍，大于 0），积分倍率须在上下限内"); return;
    }
    if (!levelForm.effectiveFrom) { setGlobalError(EFFECTIVE_FROM_REQUIRED); return; }
    await submit("level", "member-levels", {
      levelCode: levelForm.levelCode.trim(), levelName: levelForm.levelName.trim(),
      levelRank: Number(levelForm.levelRank) || 0,
      upgradeThreshold: Number(levelForm.upgradeThreshold) || 0,
      minUpgradeThreshold: toNumber(levelForm.thresholdMin), maxUpgradeThreshold: toNumber(levelForm.thresholdMax),
      pointMultiplierBasisPoints: mult, effectiveFrom: levelForm.effectiveFrom,
      minPointMultiplierBasisPoints: toNumber(levelForm.multiplierMin, BP), maxPointMultiplierBasisPoints: toNumber(levelForm.multiplierMax, BP),
    }, () => {
      setActionResult({ action: "member_level_saved", levelCode: levelForm.levelCode.trim() });
      setLevelForm(EMPTY_LEVEL);
    });
  }

  async function saveTier() {
    if (Number(tierForm.streakDays) < 1) { setGlobalError("连续签到天数需为不小于 1 的整数"); return; }
    if (Number(tierForm.awardPoints) < 0) { setGlobalError("奖励积分需为不小于 0 的数字"); return; }
    if (!inWholeBounds(tierForm.awardPoints, tierForm.awardMin, tierForm.awardMax)) {
      setGlobalError("请填写奖励积分的下限和上限（整数），奖励积分须在上下限内；不送就都填 0"); return;
    }
    if (!tierForm.effectiveFrom) { setGlobalError(EFFECTIVE_FROM_REQUIRED); return; }
    await submit("tier", "check-in-tiers", {
      projectId: tierForm.editing ? tierForm.projectId : projectId.trim(),
      streakDays: Number(tierForm.streakDays), awardPoints: Number(tierForm.awardPoints), effectiveFrom: tierForm.effectiveFrom,
      minAwardPoints: toNumber(tierForm.awardMin), maxAwardPoints: toNumber(tierForm.awardMax),
    }, () => {
      setActionResult({ action: "check_in_tier_saved", streakDays: Number(tierForm.streakDays) });
      setTierForm(EMPTY_TIER);
    });
  }

  async function saveBirthday() {
    if (!birthdayForm.ruleName.trim()) { setGlobalError("请填写生日规则名称"); return; }
    const mult = Math.round(Number(birthdayForm.multiplier) * 10000);
    if (!Number.isFinite(mult) || mult <= 10000) { setGlobalError("生日倍率需大于 1.0 倍（如 2.0）"); return; }
    if (!inBounds(birthdayForm.multiplier, birthdayForm.multiplierMin, birthdayForm.multiplierMax, 1 + 1 / BP)) {
      setGlobalError("请填写生日倍率的下限和上限（倍，大于 1），生日倍率须在上下限内"); return;
    }
    if (!birthdayForm.effectiveFrom) { setGlobalError(EFFECTIVE_FROM_REQUIRED); return; }
    await submit("birthday", "birthday-rules", {
      ruleName: birthdayForm.ruleName.trim(), windowType: birthdayForm.windowType,
      multiplierBasisPoints: mult, effectiveFrom: birthdayForm.effectiveFrom,
      minMultiplierBasisPoints: toNumber(birthdayForm.multiplierMin, BP), maxMultiplierBasisPoints: toNumber(birthdayForm.multiplierMax, BP),
    }, () => {
      setActionResult({ action: "birthday_rule_saved", ruleName: birthdayForm.ruleName.trim() });
      setBirthdayForm(EMPTY_BIRTHDAY);
    });
  }

  return (
    <section data-testid="member-loyalty-config-page">
      <AdminPageHeader
        title="会员等级与忠诚度配置"
        description="会员等级档位/升级门槛/积分倍率与生日加倍规则全平台统一（仅全国范围账号可维护）；签到奖励按全平台档位发放，新增连续签到阶梯时综合体编号留空。改动由另一位同事在结算配置中心复核转正，按生效起始日期起用。查看需会员忠诚度查看权限，维护需会员忠诚度维护权限。"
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
            <thead><tr><th>排序</th><th>代码</th><th>名称</th><th>升级门槛</th><th>积分倍率</th><VersionHeads /><th>操作</th></tr></thead>
            <tbody>
              {levels.map((r) => (
                <tr key={r.id} data-testid={`member-level-${r.id}`}>
                  <td>{r.levelRank}</td><td>{r.levelCode}</td><td>{r.levelName}</td>
                  <td>{r.upgradeThreshold}{boundsText(r.minUpgradeThreshold, r.maxUpgradeThreshold)}</td>
                  <td>{bpToMultiplier(r.pointMultiplierBasisPoints)}{boundsText(r.minPointMultiplierBasisPoints, r.maxPointMultiplierBasisPoints, BP)}</td><VersionCells row={r} />
                  {versionActions(r, "member_level", `member-level-edit-${r.id}`,
                    () => setLevelForm({ editing: true, levelCode: r.levelCode, levelName: r.levelName, levelRank: String(r.levelRank), upgradeThreshold: String(r.upgradeThreshold), thresholdMin: toText(r.minUpgradeThreshold), thresholdMax: toText(r.maxUpgradeThreshold), multiplier: toText(r.pointMultiplierBasisPoints, BP), multiplierMin: toText(r.minPointMultiplierBasisPoints, BP), multiplierMax: toText(r.maxPointMultiplierBasisPoints, BP), effectiveFrom: "" }))}
                </tr>
              ))}
              {levels.length === 0 && <tr><td colSpan={9} className="admin-muted-action">暂无等级配置。</td></tr>}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="member-level-form">
          <p className="admin-muted-action">往上调从最高一级开始改，往下调从最低一级开始改，复核照同样顺序。</p>
          <label>代码<input aria-label="等级代码" placeholder="gold" disabled={levelForm.editing} value={levelForm.levelCode} onChange={(e) => setLevelForm({ ...levelForm, levelCode: e.target.value })} /></label>
          <label>名称<input aria-label="等级名称" placeholder="金卡" value={levelForm.levelName} onChange={(e) => setLevelForm({ ...levelForm, levelName: e.target.value })} /></label>
          <label>排序<input aria-label="等级排序" type="number" min="0" value={levelForm.levelRank} onChange={(e) => setLevelForm({ ...levelForm, levelRank: e.target.value })} /></label>
          <label>升级门槛<input aria-label="升级门槛" type="number" min="0" placeholder="滚动统计周期内的成长值" value={levelForm.upgradeThreshold} onChange={(e) => setLevelForm({ ...levelForm, upgradeThreshold: e.target.value })} /></label>
          <BoundsInputs name="升级门槛" unit="成长值" min={levelForm.thresholdMin} max={levelForm.thresholdMax} testId="member-level-threshold" onChange={(thresholdMin, thresholdMax) => setLevelForm({ ...levelForm, thresholdMin, thresholdMax })} />
          <label>积分倍率<input aria-label="积分倍率" type="number" min="0" step="0.1" placeholder="1.0" value={levelForm.multiplier} onChange={(e) => setLevelForm({ ...levelForm, multiplier: e.target.value })} /></label>
          <BoundsInputs name="积分倍率" unit="倍" min={levelForm.multiplierMin} max={levelForm.multiplierMax} testId="member-level-multiplier" onChange={(multiplierMin, multiplierMax) => setLevelForm({ ...levelForm, multiplierMin, multiplierMax })} />
          <label>生效起始日期<input data-testid="member-level-effective-from" type="date" min={businessDate} value={levelForm.effectiveFrom} onChange={(e) => setLevelForm({ ...levelForm, effectiveFrom: e.target.value })} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="member-level-save" onClick={() => void saveLevel()}>{levelForm.editing ? "提交修改" : "新增等级"}</PermissionButton>
          {levelForm.editing && <button type="button" data-testid="member-level-cancel" onClick={() => setLevelForm(EMPTY_LEVEL)}>取消修改</button>}
        </div>
        <SavedNotice text={notice.at === "level" ? notice.text : ""} />

        {/* ---- 连续签到阶梯 ---- */}
        <h3>连续签到阶梯奖励（连续签到达天数发对应积分；断签重置）</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="check-in-tiers-table">
            <thead><tr><th>连续天数</th><th>奖励积分</th><VersionHeads /><th>操作</th></tr></thead>
            <tbody>
              {tiers.map((r) => (
                <tr key={r.id} data-testid={`check-in-tier-${r.id}`}>
                  <td>{r.streakDays}</td><td>{r.awardPoints}{boundsText(r.minAwardPoints, r.maxAwardPoints)}</td><VersionCells row={r} />
                  {versionActions(r, "check_in_tier", `check-in-tier-edit-${r.id}`,
                    () => setTierForm({ editing: true, projectId: r.projectId ?? null, streakDays: String(r.streakDays), awardPoints: String(r.awardPoints), awardMin: toText(r.minAwardPoints), awardMax: toText(r.maxAwardPoints), effectiveFrom: "" }))}
                </tr>
              ))}
              {tiers.length === 0 && <tr><td colSpan={6} className="admin-muted-action">暂无签到阶梯配置。</td></tr>}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="check-in-tier-form">
          <p className="admin-muted-action">这一档不想单独送，就填和前一档一样，第一档填 0。</p>
          <label>连续天数<input aria-label="连续签到天数" type="number" min="1" placeholder="7" disabled={tierForm.editing} value={tierForm.streakDays} onChange={(e) => setTierForm({ ...tierForm, streakDays: e.target.value })} /></label>
          <label>奖励积分<input aria-label="签到奖励积分" type="number" min="0" placeholder="100" value={tierForm.awardPoints} onChange={(e) => setTierForm({ ...tierForm, awardPoints: e.target.value })} /></label>
          <BoundsInputs name="奖励积分" unit="分" min={tierForm.awardMin} max={tierForm.awardMax} testId="check-in-tier-award" onChange={(awardMin, awardMax) => setTierForm({ ...tierForm, awardMin, awardMax })} />
          <label>生效起始日期<input data-testid="check-in-tier-effective-from" type="date" min={tierProject ? tierBusinessDate : businessDate} value={tierForm.effectiveFrom} onChange={(e) => setTierForm({ ...tierForm, effectiveFrom: e.target.value })} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="check-in-tier-save" onClick={() => void saveTier()}>{tierForm.editing ? "提交修改" : "新增阶梯"}</PermissionButton>
          {tierForm.editing && <button type="button" data-testid="check-in-tier-cancel" onClick={() => setTierForm(EMPTY_TIER)}>取消修改</button>}
        </div>
        <SavedNotice text={notice.at === "tier" ? notice.text : ""} />

        {/* ---- 生日加倍 ---- */}
        <h3>生日加倍规则（全平台统一；生日当天/当月消费积分加倍，与等级倍率叠加）</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="birthday-rules-table">
            <thead><tr><th>规则名称</th><th>生效窗口</th><th>倍率</th><VersionHeads /><th>操作</th></tr></thead>
            <tbody>
              {birthdays.map((r) => (
                <tr key={r.id} data-testid={`birthday-rule-${r.id}`}>
                  <td>{r.ruleName}</td><td>{label(WINDOW_TYPES, r.windowType)}</td><td>{bpToMultiplier(r.multiplierBasisPoints)}{boundsText(r.minMultiplierBasisPoints, r.maxMultiplierBasisPoints, BP)}</td><VersionCells row={r} />
                  {versionActions(r, "birthday_rule", `birthday-rule-edit-${r.id}`,
                    () => setBirthdayForm({ editing: true, ruleName: r.ruleName, windowType: r.windowType, multiplier: toText(r.multiplierBasisPoints, BP), multiplierMin: toText(r.minMultiplierBasisPoints, BP), multiplierMax: toText(r.maxMultiplierBasisPoints, BP), effectiveFrom: "" }))}
                </tr>
              ))}
              {birthdays.length === 0 && <tr><td colSpan={7} className="admin-muted-action">暂无生日加倍规则。</td></tr>}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="birthday-rule-form">
          <label>规则名称<input aria-label="生日规则名称" placeholder="生日双倍积分" value={birthdayForm.ruleName} onChange={(e) => setBirthdayForm({ ...birthdayForm, ruleName: e.target.value })} /></label>
          <label>生效窗口<select aria-label="生日生效窗口" value={birthdayForm.windowType} onChange={(e) => setBirthdayForm({ ...birthdayForm, windowType: e.target.value })}>{WINDOW_TYPES.map(([c, l]) => <option key={c} value={c}>{l}</option>)}</select></label>
          <label>倍率<input aria-label="生日倍率" type="number" min="1" step="0.1" placeholder="2.0" value={birthdayForm.multiplier} onChange={(e) => setBirthdayForm({ ...birthdayForm, multiplier: e.target.value })} /></label>
          <BoundsInputs name="生日倍率" unit="倍" min={birthdayForm.multiplierMin} max={birthdayForm.multiplierMax} testId="birthday-rule-multiplier" onChange={(multiplierMin, multiplierMax) => setBirthdayForm({ ...birthdayForm, multiplierMin, multiplierMax })} />
          <label>生效起始日期<input data-testid="birthday-rule-effective-from" type="date" min={businessDate} value={birthdayForm.effectiveFrom} onChange={(e) => setBirthdayForm({ ...birthdayForm, effectiveFrom: e.target.value })} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="birthday-rule-save" onClick={() => void saveBirthday()}>{birthdayForm.editing ? "提交修改" : "新增规则"}</PermissionButton>
          {birthdayForm.editing && <button type="button" data-testid="birthday-rule-cancel" onClick={() => setBirthdayForm(EMPTY_BIRTHDAY)}>取消修改</button>}
        </div>
        <SavedNotice text={notice.at === "birthday" ? notice.text : ""} />
      </AdminDataState>
    </section>
  );
}
