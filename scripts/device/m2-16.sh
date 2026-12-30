#!/usr/bin/env bash
# M2-16 监控服务停止与恢复入口验收（应用内「停止监控 / 恢复监控」按钮）。
# 用法：m2-16.sh [--serial SERIAL] [--rounds N] [--out DIR] [--boss-pkg PKG] [--alter-pkg PKG]
# 通过口径：每轮停止后开关关闭、服务 0、UI 明示关闭、受控应用前台无新会话；
#           恢复后开关开启、服务 1、UI 正常、切换到受控应用产生新会话。

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

TEST_NAME=M2-16
usage() {
  cat <<EOF
用法: $0 [--serial SERIAL] [--rounds N] [--out DIR] [--boss-pkg PKG] [--alter-pkg PKG]
  --serial      adb 设备序列号（默认自动识别单一在线设备）
  --rounds      复测轮数（默认 10）
  --out         结果目录（默认系统临时目录/timewise-device-results/时间戳）
  --boss-pkg    停止期间前台受控应用包名（默认 $BOSS_PKG）
  --alter-pkg   恢复后切换的受控应用包名（默认 $ALTER_PKG）
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --serial)    DEVICE="$2"; shift 2 ;;
    --rounds)    ROUNDS="$2"; shift 2 ;;
    --out)       TW_OUT_EXPLICIT="$2"; OUT="$2"; shift 2 ;;
    --boss-pkg)  BOSS_PKG="$2"; shift 2 ;;
    --alter-pkg) ALTER_PKG="$2"; shift 2 ;;
    -h|--help)   usage; exit 0 ;;
    *) die "未知参数: $1（使用 --help 查看用法）" ;;
  esac
done

init_result_dir
ROUND_LOG="$OUT/m2-16.tsv"
printf 'case\tround\tstatus\tdetail\n' > "$ROUND_LOG"

check() {
  local label="$1" actual="$2" expected="$3"
  assert_eq "$actual" "$expected" "$label" || fail_round "$label"
}

fail_round() {
  record_round "$TEST_NAME" "$round" "$1" FAIL
  exit 1
}

for round in $(seq 1 "$ROUNDS"); do
  launch_app || fail_round "启动应用失败"
  ui_dump
  check "R$round 停止前开关" "$(monitor_enabled)" 'value="true"'
  check "R$round 停止前服务数" "$(service_count)" 1
  check "R$round 停止按钮可见" "$(ui_has '停止监控')" YES

  tap_label '停止监控' || fail_round "R$round 点击停止监控失败"
  sleep 2
  dismiss_system_dialogs || fail_round "R$round 关闭系统弹框失败"
  ui_dump
  check "R$round 停止后开关" "$(monitor_enabled)" 'value="false"'
  check "R$round 停止后服务数" "$(service_count)" 0
  check "R$round 停止后健康状态" "$(service_running)" 'service_running" value="false"'
  check "R$round 关闭提示文案" "$(ui_has '监控已关闭（用户主动关闭）')" YES
  check "R$round 恢复按钮可见" "$(ui_has '恢复监控')" YES

  snap_db
  base_max=$(db_scalar 'select max(session_id) from usage_sessions')
  launch_pkg "$BOSS_PKG"
  sleep 10
  snap_db
  boss_max=$(db_scalar 'select max(session_id) from usage_sessions')
  check "R$round 停止期间无新会话" "$boss_max" "$base_max"

  launch_app || fail_round "R$round 切回应用失败"
  tap_label '恢复监控' || fail_round "R$round 点击恢复监控失败"
  sleep 2
  ui_dump
  check "R$round 恢复后开关" "$(monitor_enabled)" 'value="true"'
  check "R$round 恢复后服务数" "$(service_count)" 1
  check "R$round 恢复后健康状态" "$(service_running)" 'service_running" value="true"'
  check "R$round 恢复后 UI 状态" "$(ui_has '监控服务正常')" YES

  launch_pkg "$ALTER_PKG"
  sleep 10
  snap_db
  new_max=$(db_scalar 'select max(session_id) from usage_sessions')
  check "R$round 恢复后产生新会话" "$new_max" "$((boss_max + 1))"
  new_pkg=$(db_scalar "select package_name from usage_sessions where session_id=$new_max")
  check "R$round 新会话包名" "$new_pkg" "$ALTER_PKG"

  record_round "$TEST_NAME" "$round" "stop=$base_max->$boss_max; resume=$new_max($new_pkg)" PASS
done

print_summary "$TEST_NAME"
