#!/usr/bin/env bash
# TimeWise M3D-01~07 真机验收脚本。
# 依赖：adb、python3（含 sqlite3）、可 run-as 读取 databases/timewise.db 的 debuggable 包。
# 前置状态通过设备数据库注入（仅测试夹具），被验收的授权判定、UI 点击与事务落库均走真实应用路径。
# 用法：bash scripts/device/m3d.sh [--serial SERIAL] [--rounds N] [--out DIR]

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$SCRIPT_DIR/common.sh"

usage() {
  cat <<EOF
用法: $0 [--serial SERIAL] [--rounds N] [--out DIR] [--app PKG] [--label LABEL]
  --rounds 为每个用例重复次数（默认 10），每轮独立重置前置状态
EOF
}

APP=${TW_APP:-com.danlan.xiaolan}
APP_LABEL=${TW_APP_LABEL:-Blued X}
TW_OUT_EXPLICIT=""
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) DEVICE="$2"; shift 2 ;;
    --rounds) ROUNDS="$2"; shift 2 ;;
    --out) TW_OUT_EXPLICIT="$2"; shift 2 ;;
    --app) APP="$2"; shift 2 ;;
    --label) APP_LABEL="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) die "未知参数: $1" ;;
  esac
done

init_result_dir
source "$SCRIPT_DIR/m3d-common.sh"

M3D_01() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  launch_limit_page 1800 "$LIMIT"
  expect_ui "$APP_LABEL" M3D-01
  expect_ui "今日已使用 30 分钟 / 每日限额 30 分钟" M3D-01
  expect_ui "延长 5 分钟" M3D-01
  expect_ui "延长 10 分钟" M3D-01
  assert_eq "$(grant_count)" 0 "M3D-01 未创建授权"
}

M3D_02() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  launch_limit_page 1800 "$LIMIT"
  tap_current_label "延长 5 分钟"
  sleep 1
  ui_dump
  expect_ui "今日已申请延长：1/2 次；剩余 1 次" M3D-02
  expect_ui "当前剩余延长时间：5 分钟" M3D-02
  expect_ui "已授权延长 5 分钟" M3D-02
  snap_db
  assert_eq "$(db_scalar "SELECT COUNT(*) FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 1 "M3D-02 授权数量"
  assert_eq "$(db_scalar "SELECT granted_duration_seconds FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 300 "M3D-02 授权时长"
  assert_eq "$(db_scalar "SELECT remaining_seconds FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 300 "M3D-02 剩余时长"
  assert_eq "$(db_scalar "SELECT authorization_status FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" ACTIVE "M3D-02 授权状态"
  assert_eq "$(db_scalar "SELECT daily_sequence FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 1 "M3D-02 当日序号"
  local granted_at boot_count
  granted_at=$(db_scalar "SELECT granted_at_ms FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")
  boot_count=$(db_scalar "SELECT granted_boot_count FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")
  [ "$granted_at" -gt 1700000000000 ] || { log_fail "M3D-02 授权时间异常: $granted_at"; return 1; }
  [ "$boot_count" -ge 0 ] || { log_fail "M3D-02 启动标识异常: $boot_count"; return 1; }
  log_info "M3D-02 授权时间(ms)=$granted_at 启动标识=$boot_count"
}

M3D_03() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  launch_limit_page 1800 "$LIMIT"
  tap_current_label "延长 10 分钟"
  sleep 1
  ui_dump
  expect_ui "今日已申请延长：1/2 次；剩余 1 次" M3D-03
  expect_ui "当前剩余延长时间：10 分钟" M3D-03
  expect_ui "已授权延长 10 分钟" M3D-03
  snap_db
  assert_eq "$(db_scalar "SELECT COUNT(*) FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 1 "M3D-03 授权数量"
  assert_eq "$(db_scalar "SELECT granted_duration_seconds FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 600 "M3D-03 授权时长"
  assert_eq "$(db_scalar "SELECT remaining_seconds FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" 600 "M3D-03 剩余时长"
  assert_eq "$(db_scalar "SELECT authorization_status FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'")" ACTIVE "M3D-03 授权状态"
}

M3D_04() {
  STATE_USED=1200 STATE_LIMIT=$LIMIT STATE_STATUS=WITHIN_LIMIT STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  launch_limit_page 1200 "$LIMIT"
  tap_current_label "延长 5 分钟"
  sleep 1
  ui_dump
  expect_ui "当前记录尚未达到限额，不能申请延长。" M3D-04
  assert_eq "$(grant_count)" 0 "M3D-04 未达到限额不得创建授权"
}

M3D_05() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=2 STATE_MONITOR=true prepare_state
  launch_limit_page 1800 "$LIMIT"
  expect_ui "今日已申请延长：2/2 次；剩余 0 次" M3D-05
  expect_ui "今日延长次数已用完。" M3D-05
  expect_no_ui "延长 5 分钟" M3D-05
  expect_no_ui "延长 10 分钟" M3D-05
  assert_eq "$(grant_count)" 2 "M3D-05 第三次申请被拒绝（仍为 2 条）"
}

M3D_06() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=false prepare_state
  launch_limit_page 1800 "$LIMIT"
  tap_current_label "延长 5 分钟"
  sleep 1
  ui_dump
  expect_ui "监控与限制已关闭，无法申请延长。请先主动重新开启。" M3D-06
  assert_eq "$(grant_count)" 0 "M3D-06 监控关闭不得创建授权"
  adb -s "$DEVICE" shell "run-as $PKG sh -c 'sed -i s/false/true/ shared_prefs/monitor_enabled.xml'"
}

M3D_07() {
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=REMOVED STATE_GRANTS=0 STATE_MONITOR=true prepare_state
  launch_limit_page 1800 "$LIMIT"
  tap_current_label "延长 5 分钟"
  sleep 1
  ui_dump
  expect_ui "managed app not effective in cycle" M3D-07
  assert_eq "$(grant_count)" 0 "M3D-07 移除受控应用后不得创建授权"
  STATE_USED=1800 STATE_LIMIT=$LIMIT STATE_STATUS=LIMIT_REACHED STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
}

ROUND_LOG="$OUT/m3d-rounds.tsv"
: > "$ROUND_LOG"
log_info "开始执行 M3D-01~07，每用例 $ROUNDS 轮"
for round in $(seq 1 "$ROUNDS"); do
  log_info "===== ROUND $round ====="
  for case in M3D_01 M3D_02 M3D_03 M3D_04 M3D_05 M3D_06 M3D_07; do
    case_check "$case" "$round"
  done
done
# 最终恢复为监控开启、受控应用有效、无延长授权的中性状态。
STATE_USED=0 STATE_LIMIT=$LIMIT STATE_STATUS=WITHIN_LIMIT STATE_MANAGED=ACTIVE STATE_GRANTS=0 STATE_MONITOR=true prepare_state
print_summary "M3D-01~07"
