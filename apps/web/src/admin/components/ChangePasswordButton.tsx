// 文件版本：V0.01
import React from "react";
import type { AdminApi } from "../client/adminClient";
import { FormModal } from "./FormModal";

/** 第十八批 FJ 段第 852 条：后台右上角本人改密。改成后该账号全部会话已作废，由外壳退回登录页（onChanged）。 */
export function ChangePasswordButton({ api, onChanged }: { api: AdminApi; onChanged: () => void }) {
  const [open, setOpen] = React.useState(false);
  return (
    <>
      <button type="button" data-testid="admin-change-password" onClick={() => setOpen(true)}>修改密码</button>
      {open ? <ChangePasswordModal api={api} onChanged={onChanged} onClose={() => setOpen(false)} /> : null}
    </>
  );
}

function ChangePasswordModal({ api, onChanged, onClose }: { api: AdminApi; onChanged: () => void; onClose: () => void }) {
  const [oldPassword, setOldPassword] = React.useState("");
  const [newPassword, setNewPassword] = React.useState("");
  const [repeat, setRepeat] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const [error, setError] = React.useState("");

  async function submit() {
    setSubmitting(true);
    setError("");
    try {
      await api.post("/api/v1/access/me/password", { oldPassword, newPassword });
      onChanged();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "修改密码失败");
      setSubmitting(false);
    }
  }

  return (
    <FormModal
      open
      title="修改密码"
      description="改成后，本账号在所有设备上的登录都会退出，须用新密码重新登录。"
      testId="change-password"
      submitTestId="change-password-submit"
      submitLabel="确认修改"
      submitting={submitting}
      error={error}
      validate={() => {
        if (!oldPassword) return "请填写原密码。";
        if (newPassword.length < 8) return "新密码不能少于 8 位。";
        return newPassword === repeat ? null : "两次输入的新密码不一致。";
      }}
      onSubmit={() => void submit()}
      onClose={onClose}
    >
      <label>原密码<input type="password" autoComplete="current-password" data-testid="change-password-old" value={oldPassword} onChange={(event) => setOldPassword(event.target.value)} /></label>
      <label>新密码（不少于 8 位）<input type="password" autoComplete="new-password" data-testid="change-password-new" value={newPassword} onChange={(event) => setNewPassword(event.target.value)} /></label>
      <label>再输一次新密码<input type="password" autoComplete="new-password" data-testid="change-password-repeat" value={repeat} onChange={(event) => setRepeat(event.target.value)} /></label>
    </FormModal>
  );
}
