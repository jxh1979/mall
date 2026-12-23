// 文件版本：V0.01
import React from "react";
import type { DashboardScope } from "../types";

/** 给看板与同页明细的地址带上综合体；没选时原样返回，由后端按本人范围定。 */
export function withProject(url: string, projectId?: string | null): string {
  return projectId ? `${url}${url.includes("?") ? "&" : "?"}project_id=${encodeURIComponent(projectId)}` : url;
}

/**
 * 第十八批 EO 段 486-R3（PGM:448「全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看；只逐个勾选了项目的人，只能分别查看被选中项目各自的数据」）：
 * 看板顶部换综合体。没带综合体时响应的 projectId 为空，说明这个人能看全平台，第一项给「全平台合计」；只有一个可看时写明名称；
 * 商户口径等没有清单的，什么都不显示。
 */
export function DashboardProjectSelect({ scope, disabled, onSelect }: {
  scope: DashboardScope | null;
  disabled: boolean;
  onSelect: (projectId: string) => void;
}) {
  const projects = scope?.projects ?? [];
  const [canSeeAll, setCanSeeAll] = React.useState(false);
  if (!canSeeAll && projects.length > 0 && !scope?.projectId) setCanSeeAll(true);
  if (projects.length > 1) {
    return (
      <div className="admin-form-row">
        <label>综合体<select data-testid="dashboard-project-select" value={scope?.projectId ?? ""} disabled={disabled} onChange={(event) => onSelect(event.target.value)}>
          {canSeeAll ? <option value="">全平台合计</option> : null}
          {projects.map((project) => <option key={project.id} value={project.id}>{project.name}</option>)}
        </select></label>
      </div>
    );
  }
  return projects.length === 1 && !canSeeAll
    ? <div className="admin-muted-action" data-testid="dashboard-project-current">当前综合体：{projects[0]?.name}</div>
    : null;
}
