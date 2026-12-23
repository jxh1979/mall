#!/usr/bin/env bash
# 在授权 U 盘上做一把新钥匙，盘里 complex-keys 下只有两个文件，都不带口令（规矩 78：插上就是验证）：
#   keystore.env（业务密钥母本，按 keys.list 的顺序每行「名=值」）、master_authority.key（最高权限私钥 Ed25519）。
# 用法: generate-keystore.sh <usb_dir> [现有密钥来源文件，- 为标准输入]
#   给了来源就逐项沿用现值，缺一项报出名字并停、不写盘（自动补会把加密个人信息的那把也换掉）；没给就逐项随机生成。
# 值只在脚本变量里，私钥由 openssl 直接写到盘上，都不落服务器磁盘（BSM:1967「该机器不保留密钥」）。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/lib.sh"

DEST="${1:?用法: generate-keystore.sh <usb_dir> [现有密钥来源]}/complex-keys"
FROM="${2:-}"
umask 077

SOURCE=""
[ -z "$FROM" ] || SOURCE="$(cat "$FROM")"
KEYS=""
while read -r k; do
    if [ -n "$FROM" ]; then
        v="$(printf '%s\n' "$SOURCE" | sed -n "s/^$k=//p" | tail -n 1)"
        [ -n "$v" ] || { echo "[keyvault] 缺少 $k，没有写盘" >&2; exit 1; }
    else
        # 32 字节随机 → base64（44 字符，>=32 满足强度），url-safe 替换 / +。
        v="$(openssl rand -base64 32 | tr -d '\n' | tr '/+' '_-')"
    fi
    KEYS+="$k=$v"$'\n'
done < <(kv_keys_list)

mkdir -p "$DEST"
# 以前带口令的旧盘重做时，把旧式文件清掉。
rm -f "$DEST/keystore.env.enc" "$DEST/manifest.json" "$DEST/master_authority.key.enc" "$DEST/master_authority.pub.b64"
printf '%s' "$KEYS" > "$DEST/keystore.env"
openssl genpkey -algorithm ed25519 -out "$DEST/master_authority.key"
