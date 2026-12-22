// 文件版本：V0.02
import { Alert } from "antd";
import React from "react";

import { onReplayedNotice } from "./operationKey";

/** M725-F03：重复提交返回第一次的结果时，在页面顶部提示已完成；下一次提交开始即撤下。 */
export function ReplayedNotice(): React.ReactElement | null {
  const [notice, setNotice] = React.useState<string | null>(null);
  // 用 layout effect：普通 effect 晚一拍才订阅，页面刚显示就返回的提示会漏掉。
  React.useLayoutEffect(() => onReplayedNotice(setNotice), []);
  return notice ? (
    <Alert type="success" showIcon role="status" message={notice} data-testid="replayed-notice" style={{ marginBottom: 12 }} />
  ) : null;
}
