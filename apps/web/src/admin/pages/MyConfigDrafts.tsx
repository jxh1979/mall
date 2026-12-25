// 文件版本：V0.01
import React from "react";
import { loadSecondary } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { WithdrawDraft } from "./configVersions";

type MyDraft = { id: string; summary: string; updatedBy?: string | null };

// 第 1152 条 1152-R2（规矩 48「送审的申请没批的能撤回：申请人自己撤回」）：提交配置的页面列出本人没批的草案并能撤回；没有草案或取不到时什么都不显示，不挡页面。
export function MyConfigDrafts({ api, user, effectivePermissions, setGlobalError, permissions, configType }:
  Pick<AdminPageProps, "api" | "user" | "effectivePermissions" | "setGlobalError"> & { permissions: string[]; configType: string }) {
  const [drafts, setDrafts] = React.useState<MyDraft[]>([]);
  const load = React.useCallback(async () => {
    setDrafts((await loadSecondary(() => api.get<MyDraft[]>(`/api/v1/settlement/config/my-drafts?config_type=${configType}`), [])).data);
  }, [api, configType]);
  React.useEffect(() => void load(), [load]);
  if (drafts.length === 0) return null;
  return (
    <div data-testid="my-config-drafts">
      <p>我提交的、还没批准的草案：</p>
      <ul>
        {drafts.map((draft) => (
          <li key={draft.id} data-testid={`my-config-draft-${draft.id}`}>
            {draft.summary}{" "}
            <WithdrawDraft api={api} user={user} effectivePermissions={effectivePermissions} setGlobalError={setGlobalError} permissions={permissions}
              configType={configType} row={{ ...draft, isDraft: true }} onDone={() => void load()} />
          </li>
        ))}
      </ul>
    </div>
  );
}
