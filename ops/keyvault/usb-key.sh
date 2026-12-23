#!/usr/bin/env bash
# 第十八批 ES 段第 750 条 750-R3（规矩 78、79）：授权 U 盘插在服务器上时，由后端经 sudo 调用（人不用跑），现挂、现签、现卸。
# 用法：usb-key.sh sign <有效指纹> <文本>              用有效那张盘签这段文本
#       usb-key.sh make <有效指纹> <文本> < 业务密钥   在另一张盘上做一把新钥匙，卸下重挂后用它签
# 标准输出三行：公钥 Base64、盘上 keystore.env 的 SHA-256、签名 Base64。退出码：3 没有这把钥匙；4 要写的盘不是恰好一张；其他是读写失败。
# 私钥由 openssl 直接从只读挂着的盘上读，不复制、不落服务器磁盘、不输出。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/lib.sh"

MODE="${1:-}"; FP="${2:-}"; TEXT="${3:-}"; RUN="${COMPLEX_INSTALL_ROOT:-}/run"
{ [ "$MODE" = sign ] || [ "$MODE" = make ]; } && [ -n "$FP" ] && [ -n "$TEXT" ] || exit 64

exec 9>"$RUN/complex-usb.lock"
flock -w 20 9
# 签 Ed25519 不收管道，文本要落一个临时文件；它只是已经作废的挑战，不含密钥。
TXT="$(mktemp -p "$RUN")"
trap 'rm -f "$TXT"; kv_usb_release' EXIT

# 盘列表都先收全再找：边列边退出，后挂上的盘会漏卸。
if [ "$MODE" = make ]; then
    mapfile -t DIRS < <(kv_usb_dirs ro)
    TARGETS=()
    for d in "${DIRS[@]}"; do [ "$(kv_fingerprint "$d")" = "$FP" ] || TARGETS+=("$d"); done
    [ "${#TARGETS[@]}" -eq 1 ] || exit 4
    (umask 077; mount -o remount,rw "${TARGETS[0]}") # NTFS 重挂时会按这时的 umask 重定权限
    bash "$HERE/generate-keystore.sh" "${TARGETS[0]}" -
    FP="$(kv_fingerprint "${TARGETS[0]}")"
    sync
    kv_usb_release
fi

mapfile -t DIRS < <(kv_usb_dirs ro)
USB=""
for d in "${DIRS[@]}"; do [ "$(kv_fingerprint "$d")" != "$FP" ] || USB="$d"; done
[ -n "$USB" ] || exit 3
printf '%s' "$TEXT" > "$TXT"
KEY="$USB/complex-keys/master_authority.key"
openssl pkey -in "$KEY" -pubout -outform DER | base64 -w0; echo
sha256sum < "$USB/complex-keys/keystore.env" | cut -c1-64
openssl pkeyutl -sign -inkey "$KEY" -rawin -in "$TXT" | base64 -w0; echo
