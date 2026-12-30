#!/usr/bin/env bash
# 依次执行已迁移的真机验收脚本，并使用同一个结果目录。
# 用法：run-all.sh [--serial SERIAL] [--rounds N] [--out DIR] [--boss-pkg PKG] [--alter-pkg PKG]

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

usage() {
  cat <<EOF
用法: $0 [--serial SERIAL] [--rounds N] [--out DIR] [--boss-pkg PKG] [--alter-pkg PKG]
  当前包含: M2-16（停止/恢复入口）、M2-17（进程回收恢复）、m3d.sh（M3D-01~07）、m3d-08-14.sh（M3D-08~14）
  M3D-13/14 需设置环境变量 TW_LOCK_PASSWORD（设备锁屏密码）
  其余参数说明见 m2-16.sh --help
EOF
}

OUT_DIR=""
args=()
m3d_args=()
while [ $# -gt 0 ]; do
  case "$1" in
    --out)     OUT_DIR="$2"; shift 2 ;;
    --serial|--rounds|--app|--label)
               args+=("$1" "$2"); m3d_args+=("$1" "$2"); shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *)         args+=("$1"); shift ;;
  esac
done

if [ -z "$OUT_DIR" ]; then
  base="${TMPDIR:-/tmp}/timewise-device-results"
  OUT_DIR="$base/$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$OUT_DIR"
printf '统一结果目录: %s\n' "$OUT_DIR"

bash "$SCRIPT_DIR/m2-16.sh" "${args[@]}" --out "$OUT_DIR"
bash "$SCRIPT_DIR/m2-17.sh" "${args[@]}" --out "$OUT_DIR"
bash "$SCRIPT_DIR/m3d.sh" "${m3d_args[@]}" --out "$OUT_DIR"
bash "$SCRIPT_DIR/m3d-08-14.sh" "${m3d_args[@]}" --out "$OUT_DIR"
printf '\n全部验收完成，结果目录: %s\n' "$OUT_DIR"
