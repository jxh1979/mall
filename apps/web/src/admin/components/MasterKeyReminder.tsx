// 文件版本：V0.01
import React from "react";
import { Button, Modal } from "antd";
import type { AdminPageProps } from "../types";

/**
 * 第十八批 ES 段第 752 条 752-R2（PGM:868「系统按周期向最高权限本人弹窗提醒更新钥匙」「提醒只作提示」）：外壳只在最高权限本人登录时渲染。
 * 点「知道了」从这时起重新计天；读不到提醒不挡页面。
 */
export function MasterKeyReminder({ api }: Pick<AdminPageProps, "api">) {
  const [activeDays, setActiveDays] = React.useState<number | null>(null);
  React.useEffect(() => {
    api.get<{ reminder: { due: boolean; activeDays: number } }>("/api/v1/access/master-key")
      .then(({ reminder }) => setActiveDays(reminder.due ? reminder.activeDays : null)).catch(() => undefined);
  }, [api]);
  if (activeDays === null) return null;
  const acknowledge = () => {
    setActiveDays(null);
    void api.post("/api/v1/access/master-key/reminder/acknowledge").catch(() => undefined);
  };
  return (
    <Modal open title="最高权限钥匙更新提醒" closable={false} footer={<Button type="primary" onClick={acknowledge}>知道了</Button>}>
      <p>最高权限钥匙已启用 {activeDays} 天，请考虑更新</p>
    </Modal>
  );
}
