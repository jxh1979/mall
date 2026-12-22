// 文件版本：V0.01
import React from "react";

/** 内容区页面加载失败（换版后旧页面点没打开过的菜单）或渲染报错时只换掉内容区，菜单保留；不自动刷新，免得断网时把没填完的内容刷掉。 */
export class PageErrorBoundary extends React.Component<{ children: React.ReactNode }, { failed: boolean }> {
  state = { failed: false };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    if (!this.state.failed) return this.props.children;
    return (
      <div className="admin-inline-error" role="alert" data-testid="admin-page-error">
        页面出错，<button type="button" onClick={() => window.location.reload()}>点此刷新</button>
      </div>
    );
  }
}
