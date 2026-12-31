#!/usr/bin/env bash
# TimeWise M3 真机验收公共函数库（被 m3d.sh / m3d-08-14.sh source）。
# 依赖：先由调用方解析 --serial / --rounds / --out / --app / --label 并调用 init_result_dir。

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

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
  # 强制重建 Activity，确保限额页参数通过 onCreate 生效（top-most 复用时 onNewIntent 可能不刷新 Compose 状态）。
  adb -s "$DEVICE" shell "am force-stop $PKG" >/dev/null 2>&1
  adb -s "$DEVICE" shell "am start -n $PKG/.MainActivity \
    --es com.junctioner.timewise.extra.LIMIT_PACKAGE '$APP' \
    --es com.junctioner.timewise.extra.LIMIT_APP_LABEL '$APP_LABEL' \
    --es com.junctioner.timewise.extra.LIMIT_CYCLE '$CYCLE' \
    --el com.junctioner.timewise.extra.LIMIT_USED_SECONDS '$used' \
    --el com.junctioner.timewise.extra.LIMIT_SECONDS '$limit'" >/dev/null
  sleep 1
  # dismiss_system_dialogs 结束时 $WORK/ui.xml 已是最新界面 dump，无需重复 dump。
  dismiss_system_dialogs
  expect_ui "延长 5 分钟" "限额页面"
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

auth_field() {
  snap_db
  db_scalar "SELECT $1 FROM extra_authorizations WHERE package_name='$APP' AND cycle_id='$CYCLE' ORDER BY daily_sequence LIMIT 1"
}

stat_used() {
  snap_db
  db_scalar "SELECT total_effective_seconds FROM daily_statistics WHERE package_name='$APP' AND cycle_id='$CYCLE'"
}

# 焦点包名；用于确认目标应用或桌面/其他应用已处于前台。
foreground_pkg() {
  adb -s "$DEVICE" shell "dumpsys window | grep -m1 'mCurrentFocus=' | sed -n 's/.* u0 \([^/ ]*\).*/\1/p'" | tr -d '\r'
}

# 通过超时页面点击「延长 5 分钟」创建授权；假定前置状态已设为达到限额。
grant_5min_via_ui() {
  launch_limit_page 1800 "$LIMIT"
  tap_current_label "延长 5 分钟"
  sleep 1
  ui_dump
  expect_ui "已授权延长 5 分钟" "授权创建"
  assert_eq "$(grant_count)" 1 "授权创建数量"
  assert_eq "$(auth_field granted_duration_seconds)" 300 "授权时长"
  assert_eq "$(auth_field consumed_seconds)" 0 "授权初始消耗"
  assert_eq "$(auth_field remaining_seconds)" 300 "授权初始剩余"
}

# 点击「返回应用继续使用」进入目标应用并确认前台。
return_to_target_app() {
  tap_current_label "返回应用继续使用"
  local i
  for i in 1 2 3; do
    sleep 1
    if [ "$(foreground_pkg)" = "$APP" ]; then return 0; fi
  done
  log_fail "返回应用继续使用后前台不是 $APP（实际 $(foreground_pkg)）"
  return 1
}

open_target_app() {
  adb -s "$DEVICE" shell "monkey -p $APP -c android.intent.category.LAUNCHER 1" >/dev/null 2>&1
  local i
  for i in 1 2 3; do
    sleep 1
    if [ "$(foreground_pkg)" = "$APP" ]; then return 0; fi
  done
  log_fail "启动目标应用失败，前台为 $(foreground_pkg)"
  return 1
}

# 切回 TimeWise 触发目标会话关闭与授权消耗结算。
settle_to_timewise() {
  adb -s "$DEVICE" shell "am start -n $PKG/.MainActivity" >/dev/null 2>&1
  sleep 2
  dismiss_system_dialogs
}

run_case() {
  local name="$1" round="$2" status="$3" detail="$4"
  record_round "$name" "$round" "$detail" "$status"
}

case_check() {
  local name="$1" round="$2" detail
  if detail=$("$name" 2>&1); then
    run_case "$name" "$round" "PASS" "PASS"
  else
    run_case "$name" "$round" "FAIL" "${detail//$'\n'/ | }"
  fi
}
