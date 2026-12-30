#!/usr/bin/env bash
# TimeWise M3D-08~14 真机验收脚本：延长授权消耗与暂停/恢复。
# 前置状态通过设备数据库注入（仅测试夹具）；授权创建、前台切换、锁屏与消耗结算均走真实应用路径。
# 锁屏用例需要环境变量 TW_LOCK_PASSWORD（不写入脚本或仓库）。
# 用法：TW_LOCK_PASSWORD=xxxxxx bash scripts/device/m3d-08-14.sh [--serial SERIAL] [--rounds N] [--out DIR]

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/common.sh"

usage() {
  cat <<EOF
用法: $0 [--serial SERIAL] [--rounds N] [--out DIR] [--app PKG] [--label LABEL]
  --rounds 为每个用例重复次数（默认 10），每轮独立重置前置状态
  锁屏用例（M3D-13/14）须提供环境变量 TW_LOCK_PASSWORD
EOF
}

APP=${TW_APP:-com.danlan.xiaolan}
APP_LABEL=${TW_APP_LABEL:-Blued X}
OTHER_APP=${TW_OTHER_APP:-com.hpbr.bosszhipin}
TW_OUT_EXPLICIT=""
ONLY_CASE=""
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) DEVICE="$2"; shift 2 ;;
    --rounds) ROUNDS="$2"; shift 2 ;;
    --out) TW_OUT_EXPLICIT="$2"; shift 2 ;;
    --app) APP="$2"; shift 2 ;;
    --label) APP_LABEL="$2"; shift 2 ;;
    --only) ONLY_CASE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) die "未知参数: $1" ;;
  esac
done

init_result_dir
source "$SCRIPT_DIR/m3d-common.sh"

if [ -z "${TW_LOCK_PASSWORD:-}" ]; then
  die "M3D-13/14 需要环境变量 TW_LOCK_PASSWORD（设备锁屏密码，不写入脚本）"
fi

# 等待前台应用处于目标应用，累计时长由调用方控制。
stay_in_target() {
  local seconds="$1"
  sleep "$seconds"
  assert_eq "$(foreground_pkg)" "$APP" "目标应用有效前台保持 ${seconds}s"
}

# 锁屏并等待结算。
lock_and_settle() {
  adb -s "$DEVICE" shell "input keyevent 26" >/dev/null 2>&1
  sleep 1
  local wake
  wake=$(adb -s "$DEVICE" shell "dumpsys power | grep -o 'mWakefulness=[A-Za-z]*' | head -n1" | tr -d '\r')
  assert_eq "$wake" "mWakefulness=Asleep" "锁屏后屏幕熄灭"
}

# 按设备锁屏密码解锁（仅用于本设备验收，不写入脚本）。
unlock_screen() {
  adb -s "$DEVICE" shell "input keyevent 82" >/dev/null 2>&1
  sleep 1
  adb -s "$DEVICE" shell "input swipe 540 1800 540 600 200" >/dev/null 2>&1
  sleep 1
  adb -s "$DEVICE" shell "input text '$TW_LOCK_PASSWORD'; input keyevent 66" >/dev/null 2>&1
  local i
  for i in 1 2 3; do
    sleep 1
    if [ "$(adb -s "$DEVICE" shell "dumpsys window | grep -o 'isStatusBarKeyguard=[a-z]*' | head -n1" | tr -d '\r')" = "isStatusBarKeyguard=false" ]; then
      dismiss_system_dialogs
      return 0
    fi
  done
  log_fail "解锁失败，请检查 TW_LOCK_PASSWORD 与设备锁屏状态"
  return 1
}

assert_consumption_range() {
  local label="$1" actual="$2" low="$3" high="$4"
  if [ "$actual" -ge "$low" ] && [ "$actual" -le "$high" ]; then
    return 0
  fi
  log_fail "$label 消耗 $actual 秒超出预期区间 [$low, $high]"
  return 1
}

# M3D-08 达到限额后申请5分钟授权，返回目标应用：授权开始正常消耗
M3D_08() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  grant_5min_via_ui
  return_to_target_app
  stay_in_target 8
  settle_to_timewise
  local consumed remaining
  consumed=$(auth_field consumed_seconds)
  remaining=$(auth_field remaining_seconds)
  assert_consumption_range "M3D-08" "$consumed" 3 15
  assert_eq "$remaining" "$((300 - consumed))" "M3D-08 剩余授权秒数"
  assert_eq "$(auth_field authorization_status)" ACTIVE "M3D-08 授权状态"
  local used
  used=$(stat_used)
  [ "$used" -ge 1803 ] || { log_fail "M3D-08 今日用量未增加: $used"; return 1; }
  log_info "M3D-08 consumed=${consumed}s remaining=${remaining}s used=${used}s"
}

# M3D-09 申请授权后停留在目标应用：授权时间随有效前台使用递减
M3D_09() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  grant_5min_via_ui
  return_to_target_app
  stay_in_target 8
  settle_to_timewise
  local consumed1
  consumed1=$(auth_field consumed_seconds)
  assert_consumption_range "M3D-09 第一段" "$consumed1" 3 15
  open_target_app
  stay_in_target 8
  settle_to_timewise
  local consumed2 delta
  consumed2=$(auth_field consumed_seconds)
  delta=$((consumed2 - consumed1))
  assert_consumption_range "M3D-09 第二段增量" "$delta" 3 15
  assert_eq "$(auth_field remaining_seconds)" "$((300 - consumed2))" "M3D-09 剩余授权秒数"
  log_info "M3D-09 consumed1=${consumed1}s consumed2=${consumed2}s delta=${delta}s"
}

# M3D-10 授权前已经超额使用一段时间再申请授权：授权前超额时间不扣除新授权
M3D_10() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  adb -s "$DEVICE" shell "am start -n $PKG/.MainActivity" >/dev/null 2>&1
  sleep 2
  dismiss_system_dialogs
  open_target_app
  stay_in_target 12
  settle_to_timewise
  local used_before pre_overage
  used_before=$(stat_used)
  pre_overage=$((used_before - 1800))
  [ "$pre_overage" -ge 6 ] || { log_fail "M3D-10 授权前超额时间不足: ${pre_overage}s"; return 1; }
  assert_eq "$(grant_count)" 0 "M3D-10 授权前无授权记录"
  launch_limit_page "$used_before" "$LIMIT"
  tap_current_label "延长 5 分钟"
  sleep 1
  ui_dump
  expect_ui "已授权延长 5 分钟" "M3D-10"
  assert_eq "$(auth_field consumed_seconds)" 0 "M3D-10 授权创建瞬间消耗必须为 0"
  local grant_elapsed
  grant_elapsed=$(auth_field granted_elapsed_realtime_ms)
  return_to_target_app
  stay_in_target 7
  settle_to_timewise
  local consumed_after used_after
  consumed_after=$(auth_field consumed_seconds)
  used_after=$(stat_used)
  assert_consumption_range "M3D-10 授权后消耗" "$consumed_after" 2 15
  [ "$consumed_after" -lt "$pre_overage" ] || {
    log_fail "M3D-10 新授权疑似扣除了授权前超额时间: pre_overage=${pre_overage}s consumed_after=${consumed_after}s"
    return 1
  }
  local used_delta=$((used_after - used_before))
  assert_consumption_range "M3D-10 授权后今日用量增量" "$used_delta" 2 15
  log_info "M3D-10 pre_overage=${pre_overage}s grant_elapsed=${grant_elapsed}ms consumed_after=${consumed_after}s used_delta=${used_delta}s"
}

# M3D-11 使用目标应用期间切换到桌面：授权消耗暂停
M3D_11() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  grant_5min_via_ui
  return_to_target_app
  stay_in_target 6
  adb -s "$DEVICE" shell "input keyevent 3" >/dev/null 2>&1
  sleep 2
  local consumed_at_home
  consumed_at_home=$(auth_field consumed_seconds)
  assert_consumption_range "M3D-11 切桌面时" "$consumed_at_home" 2 15
  sleep 10
  local consumed_after_wait
  consumed_after_wait=$(auth_field consumed_seconds)
  assert_eq "$consumed_after_wait" "$consumed_at_home" "M3D-11 桌面停留 10s 授权消耗暂停"
  assert_eq "$(snap_db; db_scalar "SELECT COUNT(*) FROM usage_sessions WHERE package_name='$APP' AND cycle_id='$CYCLE' AND session_end_ms IS NULL")" 0 "M3D-11 无目标应用活跃会话"
  log_info "M3D-11 consumed_at_home=${consumed_at_home}s consumed_after_wait=${consumed_after_wait}s"
}

# M3D-12 使用目标应用期间切换到其他应用：授权消耗暂停
M3D_12() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  grant_5min_via_ui
  return_to_target_app
  stay_in_target 6
  adb -s "$DEVICE" shell "monkey -p $OTHER_APP -c android.intent.category.LAUNCHER 1" >/dev/null 2>&1
  sleep 2
  assert_eq "$(foreground_pkg)" "$OTHER_APP" "M3D-12 已切换到其他应用"
  local consumed_at_switch
  consumed_at_switch=$(auth_field consumed_seconds)
  assert_consumption_range "M3D-12 切换时" "$consumed_at_switch" 2 15
  sleep 10
  assert_eq "$(auth_field consumed_seconds)" "$consumed_at_switch" "M3D-12 其他应用停留 10s 授权消耗暂停"
  assert_eq "$(snap_db; db_scalar "SELECT COUNT(*) FROM usage_sessions WHERE package_name='$APP' AND cycle_id='$CYCLE' AND session_end_ms IS NULL")" 0 "M3D-12 无目标应用活跃会话"
  log_info "M3D-12 consumed_at_switch=${consumed_at_switch}s"
}

# M3D-13 使用目标应用期间锁屏：授权消耗暂停
M3D_13() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  grant_5min_via_ui
  return_to_target_app
  stay_in_target 6
  lock_and_settle
  local consumed_at_lock
  consumed_at_lock=$(auth_field consumed_seconds)
  assert_consumption_range "M3D-13 锁屏时" "$consumed_at_lock" 2 15
  sleep 10
  assert_eq "$(auth_field consumed_seconds)" "$consumed_at_lock" "M3D-13 锁屏 10s 授权消耗暂停"
  unlock_screen
  log_info "M3D-13 consumed_at_lock=${consumed_at_lock}s"
}

# M3D-14 解锁后重新进入目标应用：授权继续消耗，不补算中断时间
M3D_14() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  grant_5min_via_ui
  return_to_target_app
  stay_in_target 6
  lock_and_settle
  local consumed_at_lock
  consumed_at_lock=$(auth_field consumed_seconds)
  assert_consumption_range "M3D-14 锁屏时" "$consumed_at_lock" 2 15
  sleep 10
  assert_eq "$(auth_field consumed_seconds)" "$consumed_at_lock" "M3D-14 锁屏期间不消耗"
  unlock_screen
  open_target_app
  stay_in_target 7
  settle_to_timewise
  local consumed_after_resume delta
  consumed_after_resume=$(auth_field consumed_seconds)
  delta=$((consumed_after_resume - consumed_at_lock))
  assert_consumption_range "M3D-14 解锁后增量（不得补算 10s 锁屏）" "$delta" 2 13
  assert_eq "$(auth_field remaining_seconds)" "$((300 - consumed_after_resume))" "M3D-14 剩余授权秒数"
  log_info "M3D-14 consumed_at_lock=${consumed_at_lock}s consumed_after_resume=${consumed_after_resume}s delta=${delta}s (lock=10s)"
}

ROUND_LOG="$OUT/m3d-08-14-rounds.tsv"
: > "$ROUND_LOG"
log_info "开始执行 M3D-08~14，每用例 $ROUNDS 轮"
for round in $(seq 1 "$ROUNDS"); do
  log_info "===== ROUND $round ====="
  for case in M3D_08 M3D_09 M3D_10 M3D_11 M3D_12 M3D_13 M3D_14; do
    if [ -n "$ONLY_CASE" ] && [ "$case" != "$ONLY_CASE" ]; then continue; fi
    case_check "$case" "$round"
  done
done
# 恢复中性状态：监控开启、无当日授权与统计、受控应用有效。
STATE_USED=0 STATE_LIMIT=$LIMIT STATE_STATUS=WITHIN_LIMIT STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
print_summary "M3D-08~14"
