#!/usr/bin/env bash
# provision：把 U 盘上的业务密钥母本写入运行态 EnvironmentFile(600)。运行态从此只读本地、不依赖 U 盘（R-004 模型①）。
# M008-F-I3-01（BSM-1.26.1 / R-004「运行时不依赖 U 盘、断电重启无需插盘」）：先写同目录临时文件，全部内容（app 密钥 + 破窗公钥）
# 就位并核过后再原子替换目标；盘坏了或中断时原 secrets.env 字节级不变，绝不把运行态密钥文件截空。
# 用法: provision-from-usb.sh <usb_dir> [target_env_file]   # 默认 /etc/complex/secrets.env
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/lib.sh"

USB_DIR="${1:?用法: provision-from-usb.sh <usb_dir> [target_env_file]}"
TARGET="${2:-/etc/complex/secrets.env}"
SRC="$USB_DIR/complex-keys"
[ -f "$SRC/keystore.env" ] || { echo "[keyvault] 找不到 $SRC/keystore.env" >&2; exit 1; }

# 装过的机器先对库里登记的有效钥匙：旧盘作废后不能再托管（PGM:868）。没装过的机器还没有库，不查。
if [ -f "${COMPLEX_INSTALL_ROOT:-}/etc/complex/install-state.env" ] || grep -qs '^COMPLEX_MASTER_AUTHORITY_PUBKEY=' "$TARGET"; then
    ACTIVE="$(kv_active_fingerprint)" || { echo "[keyvault] FAIL：查不到当前有效的钥匙，请先启动数据库；$TARGET 未改动。" >&2; exit 1; }
    [ -z "$ACTIVE" ] || [ "$ACTIVE" = "$(kv_fingerprint "$USB_DIR")" ] \
        || { echo "[keyvault] FAIL：这不是当前有效的授权 U 盘；$TARGET 未改动。" >&2; exit 1; }
fi

umask 077
mkdir -p "$(dirname "$TARGET")"
STAGING="$(mktemp "$(dirname "$TARGET")/.secrets.env.XXXXXX")"
trap 'rm -f "$STAGING"' EXIT

# 破窗验签公钥（公开信息，R-004：服务器只留公钥）由盘上私钥推出，与 app 密钥一起写入临时文件，核过再整体替换。
if ! PUB="$(openssl pkey -in "$SRC/master_authority.key" -pubout -outform DER | base64 -w0)" \
    || ! { cat "$SRC/keystore.env" && printf 'COMPLEX_MASTER_AUTHORITY_PUBKEY=%s\n' "$PUB"; } > "$STAGING" \
    || ! bash "$HERE/verify-provisioned.sh" "$STAGING" >&2; then
    echo "[keyvault] FAIL：U 盘里的钥匙不完整或已损坏；$TARGET 未改动。" >&2
    exit 1
fi

chmod 600 "$STAGING"
mv -f "$STAGING" "$TARGET"
trap - EXIT

echo "[keyvault] 已写入 $TARGET (600)。"
echo "[keyvault] DB 角色密码 / admin 等外部凭证请由 DBA/IT 按实际值追加到该文件（勿随机生成）。"
echo "[keyvault] 后端 systemd 以 EnvironmentFile=$TARGET 引用后，可拔出 U 盘离线保管。"
