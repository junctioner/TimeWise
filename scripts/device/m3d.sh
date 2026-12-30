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
CYCLE=$(adb -s "$DEVICE" shell date +%Y-%m-%d | tr -d '\r')
LIMIT=${TW_LIMIT_SECONDS:-1800}
log_info "目标应用=$APP ($APP_LABEL) 周期=$CYCLE 限额=${LIMIT}s"

# 每轮前置状态：force-stop 后回写干净主库，避免 WAL/SHM 干扰。
prepare_state() {
  adb -s "$DEVICE" shell "am force-stop $PKG" >/dev/null 2>&1
  adb -s "$DEVICE" exec-out run-as "$PKG" cat databases/timewise.db > "$WORK/state.db"
  adb -s "$DEVICE" exec-out run-as "$PKG" cat databases/timewise.db-wal > "$WORK/state.db-wal" 2>/dev/null || true
  adb -s "$DEVICE" exec-out run-as "$PKG" cat databases/timewise.db-shm > "$WORK/state.db-shm" 2>/dev/null || true
  "$PYTHON" - "$(host_path "$WORK/state.db")" "$APP" "$CYCLE" \
    "${STATE_USED:-1800}" "${STATE_LIMIT:-$LIMIT}" "${STATE_STATUS:-LIMIT_REACHED}" \
    "${STATE_MANAGED:-ACTIVE}" "${STATE_GRANTS:-0}" <<'PY'
import sqlite3, sys, time
db, app, cycle, used, limit, status, managed, grants = sys.argv[1:9]
used, limit, grants = int(used), int(limit), int(grants)
now_ms = int(time.time() * 1000)
c = sqlite3.connect(db)
c.execute("DELETE FROM extra_authorizations WHERE package_name=? AND cycle_id=?", (app, cycle))
c.execute("DELETE FROM daily_statistics WHERE package_name=? AND cycle_id=?", (app, cycle))
c.execute("UPDATE managed_apps SET management_status=? WHERE package_name=?", (managed, app))
c.execute("UPDATE limit_rules SET active_limit_seconds=?, pending_limit_seconds=NULL, pending_effective_date=NULL WHERE package_name=?", (limit, app))
c.execute("UPDATE usage_sessions SET session_end_ms=session_start_ms, end_reason='PROCESS_RESTART', end_status='INVALID' WHERE package_name=? AND session_end_ms IS NULL", (app,))
c.execute(
    "INSERT INTO daily_statistics(cycle_id,cycle_start_ms,cycle_end_ms,package_name,total_effective_seconds,applied_limit_seconds,over_limit_status,summary_data) VALUES(?,?,?,?,?,?,?,?)",
    (cycle, 0, 0, app, used, limit, status, '{"extensionCount":%d,"extensionConsumedSeconds":0}' % grants),
)
for i in range(grants):
    c.execute(
        "INSERT INTO extra_authorizations(package_name,cycle_id,daily_sequence,granted_duration_seconds,consumed_seconds,remaining_seconds,granted_at_ms,authorization_status,granted_elapsed_realtime_ms,granted_boot_count) VALUES(?,?,?,?,?,?,?,?,?,?)",
        (app, cycle, i + 1, 300, 0, 300, now_ms - (grants - i) * 1000, "ACTIVE", -1, -1),
    )
c.commit()
c.execute("PRAGMA wal_checkpoint(TRUNCATE)")
c.close()
PY
  MSYS_NO_PATHCONV=1 adb -s "$DEVICE" push "$(host_path "$WORK/state.db")" /data/local/tmp/timewise.db >/dev/null
  adb -s "$DEVICE" shell "chmod 644 /data/local/tmp/timewise.db"
  adb -s "$DEVICE" shell "run-as $PKG sh -c 'cp /data/local/tmp/timewise.db databases/timewise.db; rm -f databases/timewise.db-wal databases/timewise.db-shm; rm -f shared_prefs/timewise_limit_notifications.xml'"
  adb -s "$DEVICE" shell "rm -f /data/local/tmp/timewise.db"
  local flag_from=false flag_to=true
  if [ "${STATE_MONITOR:-true}" = "false" ]; then flag_from=true; flag_to=false; fi
  adb -s "$DEVICE" shell "run-as $PKG sh -c 'sed -i s/$flag_from/$flag_to/ shared_prefs/monitor_enabled.xml'"
}

launch_limit_page() {
  local used="${1:-$LIMIT}" limit="${2:-$LIMIT}"
  adb -s "$DEVICE" shell "am start -n $PKG/.MainActivity \
    --es com.junctioner.timewise.extra.LIMIT_PACKAGE '$APP' \
    --es com.junctioner.timewise.extra.LIMIT_APP_LABEL '$APP_LABEL' \
    --es com.junctioner.timewise.extra.LIMIT_CYCLE '$CYCLE' \
    --el com.junctioner.timewise.extra.LIMIT_USED_SECONDS '$used' \
    --el com.junctioner.timewise.extra.LIMIT_SECONDS '$limit'" >/dev/null 2>&1
  sleep 1
  # dismiss_system_dialogs 结束时 $WORK/ui.xml 已是最新界面 dump，无需重复 dump。
  dismiss_system_dialogs
}

# 直接基于当前 $WORK/ui.xml 定位控件中心并点击，减少一次 uiautomator dump。
tap_current_label() {
  local label="$1" xy
  xy=$("$PYTHON" -c '
import re, sys
s = open(sys.argv[1], encoding="utf-8").read()
needle = "text=\"" + sys.argv[2] + "\""
for tag in re.findall(r"<node[^>]*>", s):
    if needle in tag:
        m = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
        if m:
            print((int(m.group(1)) + int(m.group(3))) // 2, (int(m.group(2)) + int(m.group(4))) // 2)
            break
' "$(host_path "$WORK/ui.xml")" "$label")
  if [ -z "$xy" ]; then
    log_fail "UI 中未找到可点击控件 [$label]"
    return 1
  fi
  adb -s "$DEVICE" shell "input tap $xy" >/dev/null 2>&1
}

expect_ui() {
  local text="$1" label="$2"
  assert_eq "$(ui_has "$text")" YES "$label UI 包含 [$text]"
}

expect_no_ui() {
  local text="$1" label="$2"
  assert_eq "$(ui_has "$text")" NO "$label UI 不应包含 [$text]"
}

grant_count() {
  snap_db
  db_scalar "SELECT COUNT(*) FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE'"
}

run_case() {
  local name="$1" round="$2" detail="$3"
  if [ "$detail" = "PASS" ]; then
    record_round "$name" "$round" "PASS" "PASS"
  else
    record_round "$name" "$round" "FAIL" "$detail"
  fi
}

case_check() {
  local name="$1" round="$2"
  local detail
  detail=$("$name" 2>&1) && run_case "$name" "$round" "PASS" || run_case "$name" "$round" "FAIL" "${detail//$'\n'/ | }"
}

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
