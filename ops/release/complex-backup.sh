#!/usr/bin/env bash
# 文件版本：V0.01
# 安装包机器的备份：升级前由安装.sh 跑一次，complex-backup.timer 每天跑一次；任何一步不成都以失败退出。
# 第二份放到 /etc/complex/backup.env 记的 NAS_BACKUP_TARGET_DIR（安装时给）；没记就只有本机一份。成功时只输出本次数据库副本的路径。
# COMPLEX_INSTALL_ROOT 仅供沙箱演练，正式使用不设。
set -euo pipefail
umask 077
ROOT="${COMPLEX_INSTALL_ROOT:-}"
LOCAL="$ROOT/var/backups/complex"
FILES="$ROOT/var/lib/complex"
NAS_BACKUP_TARGET_DIR=""
[ ! -f "$ROOT/etc/complex/backup.env" ] || . "$ROOT/etc/complex/backup.env"

mkdir -p "$LOCAL" "$FILES"
DUMP="$LOCAL/complex-$(date +%Y%m%d-%H%M%S).dump"
trap 'rm -f "$DUMP.part"' EXIT
runuser -u postgres -- pg_dump -Fc complex > "$DUMP.part"
mv "$DUMP.part" "$DUMP"

if [ -n "$NAS_BACKUP_TARGET_DIR" ]; then
    # NAS 没挂上时这个目录就在本机硬盘上，拷过去不算第二份。
    mount_of() { findmnt -nro TARGET -T "$1"; }
    case "$(mount_of "$NAS_BACKUP_TARGET_DIR")" in
        "" | / | "$(mount_of "$LOCAL")")
            echo "备份目录 $NAS_BACKUP_TARGET_DIR 不存在或没有挂载，数据没有拷出本机" >&2
            exit 1 ;;
    esac
    rsync -rt "$LOCAL/" "$NAS_BACKUP_TARGET_DIR/db/"
    # 本机已删的（如客人注销时删掉的证件照片）移到按日期的目录，30 天后清掉。
    rsync -rt --delete --backup --backup-dir="$NAS_BACKUP_TARGET_DIR/deleted/$(date +%Y%m%d)" "$FILES/" "$NAS_BACKUP_TARGET_DIR/files/"
    [ ! -d "$NAS_BACKUP_TARGET_DIR/deleted" ] || find "$NAS_BACKUP_TARGET_DIR/deleted" -mindepth 1 -maxdepth 1 -mtime +30 -exec rm -rf {} +
fi
# 数据库副本留 30 天。
find "$LOCAL" ${NAS_BACKUP_TARGET_DIR:+"$NAS_BACKUP_TARGET_DIR/db"} -name 'complex-*.dump' -mtime +30 -delete
echo "$DUMP"
