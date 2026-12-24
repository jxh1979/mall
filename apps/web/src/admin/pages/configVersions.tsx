// 文件版本：V0.01
import React from "react";
import { cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";
import { person } from "./retro/PoolOverflowApply";

// 第 1136 条 1136-R8（BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案」）：物业费单价、退款额度与规则、会员等级、签到、生日加倍
// 在各自业务页提交、按版本列出，这里是三个页面共用的几列、提示和撤回。
export type ConfigVersion = {
  id: string; status?: string; isDraft?: boolean; effectiveFrom?: string | null; updatedBy?: string | null; updatedByName?: string | null;
};

export const EFFECTIVE_FROM_REQUIRED = "请填写生效起始日期";
// 第十八批 DS 段第 729 条 729-R3（JDS-28；规矩 36 事先知道必被拒的先变灰）：草案只有起草人本人或最高权限能撤回。
export const WITHDRAW_HINT = "只有起草人本人或最高权限能撤回";
/** 第 1135 条 1135-R8（规矩 36）：后端说这份你办不了（can_handle 为否）时写在按钮旁边。 */
export const cannotHandleHint = (projectId?: string | null) =>
  projectId ? "这份所属的综合体不在你能办的范围内" : "这份是全国通用的，要由有全部项目范围的人办";

/** 在用的那一版：「修改」只从它带值。 */
export const isInUse = (row: ConfigVersion) => !row.isDraft && row.status === "active";

export const versionFields = (row: ConfigVersion): RowDetailField[] => [
  // 没有生效起始日期的，是改成按版本之前就在用的。
  { label: "生效起始日期", value: row.effectiveFrom ? cnDate(row.effectiveFrom) : "从一开始" },
  { label: "状态", value: row.isDraft ? "待复核" : row.status === "active" ? "在用" : row.status === "scheduled" ? "待生效" : "已被替换" },
  // 批准后库里这一栏换成批准人，所以只写待复核草案的提交人。
  { label: "提交人", value: row.isDraft ? person(row.updatedByName, row.updatedBy) : "—" },
];

export function VersionHeads() {
  return <><th>生效起始日期</th><th>状态</th><th>提交人</th></>;
}

export function VersionCells({ row }: { row: ConfigVersion }) {
  return <>{versionFields(row).map((field) => <td key={field.label}>{field.value}</td>)}</>;
}

/** 提交后按返回的那一版说明现在到了哪一步（最高权限本人提交的不用再复核）。 */
export function savedText(row?: ConfigVersion | null): string {
  if (row?.isDraft) return "已提交，等另一位同事在结算配置中心复核转正";
  return row?.status === "scheduled" ? `已批准，${cnDate(row.effectiveFrom)}起生效` : "已生效";
}

export function SavedNotice({ text }: { text: string }) {
  return text ? <p role="status" className="admin-muted-action" data-testid="config-saved-notice">{text}</p> : null;
}

/** 撤回自己没批的草案（规矩 48）；不是起草人也不是最高权限的变灰并写明原因。 */
export function WithdrawDraft({ api, user, effectivePermissions, setGlobalError, permissions, configType, row, onDone }:
  Pick<AdminPageProps, "api" | "user" | "effectivePermissions" | "setGlobalError"> & {
    permissions: string[]; configType: string; row: ConfigVersion; onDone: () => void;
  }) {
  const [busy, setBusy] = React.useState(false);
  if (!row.isDraft) return null;
  const allowed = row.updatedBy === user.id || (user.id === "usr_master_authority" && user.username === "master-authority");
  async function withdraw() {
    setBusy(true);
    setGlobalError(null);
    try {
      await api.post(`/api/v1/settlement/config/${configType}/${encodeURIComponent(row.id)}/withdraw`, {});
      onDone();
    } catch (error) {
      setGlobalError(error instanceof Error ? error.message : "草案撤回失败");
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <PermissionButton permissionsState={effectivePermissions} permissions={permissions} data-testid={`config-withdraw-${row.id}`}
        disabled={busy || !allowed} disabledHint={allowed ? undefined : WITHDRAW_HINT} onClick={() => void withdraw()}>撤回</PermissionButton>
      {allowed ? null : <span className="admin-muted-action" data-testid={`config-withdraw-hint-${row.id}`}>{WITHDRAW_HINT}</span>}
    </>
  );
}
