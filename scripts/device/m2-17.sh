#!/usr/bin/env bash
# M2-17 应用进程被系统回收后的恢复验收（PRD 6.3 / 8.1 保守重新确认）。
# 用法：m2-17.sh [--serial SERIAL] [--rounds N] [--out DIR] [--boss-pkg PKG] [--alter-pkg PKG]
# 通过口径：每轮 force-stop 后服务 0；重启后遗留 ACTIVE 会话以 PROCESS_RESTART / INVALID 闭合、
#           不补算停机区间、不把未重新确认的前台自动计时；主动切换后可正常产生新会话。

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=common.sh
source "$SCRIPT_DIR/common.sh"

TEST_NAME=M2-17
usage() {
  cat <<EOF
用法: $0 [--serial SERIAL] [--rounds N] [--out DIR] [--boss-pkg PKG] [--alter-pkg PKG]
  --serial      adb 设备序列号（默认自动识别单一在线设备）
  --rounds      复测轮数（默认 10）
  --out         结果目录（默认系统临时目录/timewise-device-results/时间戳）
  --boss-pkg    奇数轮切换的受控应用包名（默认 $BOSS_PKG）
  --alter-pkg   偶数轮切换的受控应用包名（默认 $ALTER_PKG）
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
ROUND_LOG="$OUT/m2-17.tsv"
printf 'case\tround\tstatus\tdetail\n' > "$ROUND_LOG"

check() {
  local label="$1" actual="$2" expected="$3"
  assert_eq "$actual" "$expected" "$label" || fail_round "$label"
}

fail_round() {
  record_round "$TEST_NAME" "$round" "$1" FAIL
  exit 1
}

# 确保起点存在一条 ACTIVE 会话可供结算。
snap_db
pre_id=$(db_scalar 'select max(session_id) from usage_sessions where session_end_ms is null')
if [ -z "$pre_id" ]; then
  launch_pkg "$ALTER_PKG"
  sleep 8
  snap_db
  pre_id=$(db_scalar 'select max(session_id) from usage_sessions where session_end_ms is null')
fi
[ -n "$pre_id" ] || die "无法建立起点 ACTIVE 会话，请确认受控应用当日已生效"

for round in $(seq 1 "$ROUNDS"); do
  snap_db
  pre_id=$(db_scalar 'select max(session_id) from usage_sessions where session_end_ms is null')
  [ -n "$pre_id" ] || fail_round "R$round 起点无 ACTIVE 会话"
  pre_pkg=$(db_scalar "select package_name from usage_sessions where session_id=$pre_id")

  adb -s "$DEVICE" shell "am force-stop $PKG"
  sleep 2
  check "R$round 停止后进程为空" "$(pid_of)" ""
  check "R$round 停止后服务数" "$(service_count)" 0

  launch_app || fail_round "R$round 重启应用失败"
  sleep 3
  assert_ne "$(pid_of)" "" "R$round 恢复后进程存在" || fail_round "R$round 恢复后进程为空"
  check "R$round 恢复后服务数" "$(service_count)" 1
  check "R$round 恢复后事件为 SELF_FOREGROUND" "$(last_event)" SELF_FOREGROUND

  snap_db
  closed=$(db_scalar "select end_reason||'|'||end_status||'|'||(session_end_ms-session_start_ms) from usage_sessions where session_id=$pre_id")
  closed_reason=${closed%%|*}
  closed_rest=${closed#*|}
  closed_status=${closed_rest%%|*}
  closed_ms=${closed_rest#*|}
  check "R$round 遗留会话结束原因" "$closed_reason" PROCESS_RESTART
  check "R$round 遗留会话有效性" "$closed_status" INVALID
  if [ "$closed_ms" -le 0 ]; then fail_round "R$round 遗留会话时长非正: $closed_ms"; fi

  after_max=$(db_scalar 'select max(session_id) from usage_sessions')
  check "R$round 未自动为未确认前台开新会话" "$after_max" "$pre_id"

  if [ $((round % 2)) -eq 1 ]; then target="$BOSS_PKG"; else target="$ALTER_PKG"; fi
  launch_pkg "$target"
  sleep 10
  snap_db
  new_max=$(db_scalar 'select max(session_id) from usage_sessions')
  check "R$round 主动切换产生新会话" "$new_max" "$((pre_id + 1))"
  new_pkg=$(db_scalar "select package_name from usage_sessions where session_id=$new_max")
  check "R$round 新会话包名" "$new_pkg" "$target"

  record_round "$TEST_NAME" "$round" "active:$pre_id($pre_pkg)->$closed_reason/$closed_status/${closed_ms}ms; noAutoNew:$after_max; switch:$new_max($new_pkg)" PASS
done

# 收尾：切回应用让最后一轮 ACTIVE 会话正常闭合，避免遗留活跃会话。
launch_app || true
sleep 2
print_summary "$TEST_NAME"
