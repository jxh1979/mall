// 文件版本：V0.01
import React from "react";
import { signerFromKeyFile, type MasterSigner } from "../security/masterKeyDrive";

/** 这一次用哪张盘：给出签名器＝盘插在这台电脑上；给出空＝盘插在服务器上，由后端当场读盘。 */
export type ReadMasterKey = () => Promise<MasterSigner | undefined>;

type Props = { label: string; fileLabel?: string; disabled: boolean; onReady: (readKey: ReadMasterKey) => void };

/**
 * 第十八批 ES 段第 750 条（规矩 78「插上就是验证」、规矩 79 两种插法都要能用）：登录、企微清理、换钥匙共用的插盘入口。
 * 点按钮＝盘插在服务器上；选盘里的钥匙文件＝盘插在这台电脑上，选完就办。每次都重新读盘、重新选，不记住。
 */
export function MasterKeySource({ label, fileLabel = "盘插在这台电脑上：选择 U 盘 complex-keys 文件夹里的 master_authority.key", disabled, onReady }: Props) {
  const ready = (sign?: () => Promise<MasterSigner>) => onReady(async () => {
    // 浏览器只在 https 下给定位和签名；用 http 打开的，登录成功了也会卡在地理识别那一页（BSM:1876）。
    if (window.isSecureContext === false) throw new Error("请用 https 开头的网址打开后台");
    return sign?.();
  });
  return (
    <>
      <button type="button" data-testid="master-key-server" disabled={disabled} onClick={() => ready()}>{label}</button>
      <label><span>{fileLabel}</span>
        <input type="file" accept=".key" data-testid="master-key-file" disabled={disabled} onChange={(event) => {
          const file = event.target.files?.[0];
          event.target.value = ""; // 不清空的话，再选同一个文件浏览器不触发事件
          if (file) ready(() => signerFromKeyFile(file));
        }} />
      </label>
    </>
  );
}
