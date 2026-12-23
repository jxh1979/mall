# 文件版本：V0.02
# keyvault ops 脚本共享助手（只 source，不直接执行）。

# 输出 keys.list 中的密钥名（跳过注释与空行）。
kv_keys_list() {
    grep -vE '^\s*(#|$)' "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/keys.list"
}

# 列出插着的 U 盘目录。只认 lsblk 报的可移动盘：盘拔走后残留的挂载目录、/media 下的普通目录都不是盘。已挂载的用原挂载点；
# 没挂载的按 $1（ro|rw）挂到 ${COMPLEX_INSTALL_ROOT}/run/complex-usb/<名> 下，用完调 kv_usb_release 卸载。
kv_usb_dirs() {
    local root="${COMPLEX_INSTALL_ROOT:-}" d name rm type mnt
    command -v lsblk >/dev/null 2>&1 || return 0
    lsblk -nrpo NAME,RM,TYPE,MOUNTPOINT | while read -r name rm type mnt; do
        [ "$rm" = 1 ] && { [ "$type" = part ] || [ "$type" = disk ]; } || continue
        # 挂载点里的空格、中文，lsblk 写成 \x20 一类的转义，用 %b 还原。
        [ -n "$mnt" ] && { printf '%b\n' "$root$mnt"; continue; }
        d="$root/run/complex-usb/$(basename "$name")"
        umask 077 # FAT、exFAT 盘不存权限，挂上后按这时的 umask 显示；放宽了，挂着时本机别的账号也读得到私钥
        mkdir -p "$d" && mount -o "$1,nosuid,nodev,noexec" "$name" "$d" 2>/dev/null && printf '%s\n' "$d"
    done
}

# 授权 U 盘＝含 complex-keys/keystore.env 的 U 盘（由 U盘首次制钥.sh 制成）。全平台只有一把钥匙（不预制备用），取找到的第一个。
kv_find_usb() {
    local d
    while read -r d; do
        [ -f "$d/complex-keys/keystore.env" ] && { printf '%s\n' "$d"; return 0; }
    done < <(kv_usb_dirs ro)
    return 0
}

# 盘上那把钥匙的公钥指纹，与 MasterAuthorityService.fingerprint 同算法（SPKI DER 的 SHA-256 前 16 位十六进制）。
kv_fingerprint() {
    openssl pkey -in "$1/complex-keys/master_authority.key" -pubout -outform DER 2>/dev/null | sha256sum | cut -c1-16
}

# 库里登记的当前有效钥匙指纹（换过钥匙后以库为准）。还没登记时输出为空，库连不上时返回非 0。
kv_active_fingerprint() {
    runuser -u postgres -- psql -d complex -Atqc "SELECT fingerprint FROM master_authority_keys WHERE status = 'active'"
}

kv_usb_release() {
    local d
    for d in "${COMPLEX_INSTALL_ROOT:-}"/run/complex-usb/*; do
        [ -d "$d" ] || continue
        umount "$d" 2>/dev/null || true
        rmdir "$d" 2>/dev/null || true
    done
    return 0
}
