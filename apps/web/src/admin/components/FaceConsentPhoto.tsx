// 文件版本：V0.01
import React from "react";

const MAX_BYTES = 10 * 1024 * 1024;

/**
 * 第十八批 ES 段第 750、751 条（BSM:890「采集……人脸……等敏感信息前先单独取得同意」）：最高权限钥匙保管人的人脸照，移交、登记预留信息与遗失恢复共用。
 * 先勾同意才能选或拍；撤回同意、这一块从页面上拿掉，都清掉照片。onChange 给出照片的 Base64，没有就是空，所以有照片就等于已同意。
 */
export function FaceConsentPhoto({ onChange }: { onChange: (photo: string | null) => void }) {
  const [consent, setConsent] = React.useState(false);
  const [error, setError] = React.useState("");
  // 照片存在用它的页面里：不清的话，重新出现时没勾同意、文件框是空的，却还能把上次的照片交出去。
  React.useEffect(() => () => onChange(null), [onChange]);

  function pick(file: File | undefined) {
    onChange(null);
    setError("");
    if (!file) return;
    if (file.size > MAX_BYTES) {
      setError("照片不能超过 10 MB");
      return;
    }
    const reader = new FileReader();
    reader.onload = () => onChange(String(reader.result).split(",")[1] ?? null);
    reader.onerror = () => setError("照片读取失败，请重新选择");
    reader.readAsDataURL(file);
  }

  return (
    <>
      <label style={{ display: "flex", alignItems: "center", gap: 8 }}>
        <input type="checkbox" style={{ width: 18, height: 18, minWidth: 18, minHeight: 18, flex: "none" }} checked={consent} onChange={(event) => {
          setConsent(event.target.checked);
          pick(undefined);
        }} />
        <span>本人同意采集人脸照片，只用于最高权限钥匙丢了或坏了时核对本人</span>
      </label>
      {/* 换 key 重建文件框：撤回同意后不留着上次的文件名。 */}
      <label><span>人脸照片</span><input key={String(consent)} type="file" accept="image/*" capture="user" disabled={!consent} onChange={(event) => pick(event.target.files?.[0])} /></label>
      {error ? <div className="admin-inline-error" role="alert">{error}</div> : null}
    </>
  );
}
