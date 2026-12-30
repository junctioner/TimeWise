#!/usr/bin/env bash
# TimeWise 真机验收公共函数库。
# 依赖：adb、python3（含 sqlite3）、可 run-as 读取 databases/timewise.db 的 debuggable 包。
# 用法：由 m2-*.sh source 后调用，不要直接执行本文件。

set -u

PKG=${TW_PKG:-com.junctioner.timewise}
BOSS_PKG=${TW_BOSS_PKG:-com.hpbr.bosszhipin}
ALTER_PKG=${TW_ALTER_PKG:-com.altersend.mobile}
DEVICE=${TW_DEVICE:-}
ROUNDS=${TW_ROUNDS:-10}
OUT=${TW_OUT:-}
WORK=""

PASS_COUNT=0
FAIL_COUNT=0
ROUND_LOG=""

log_info()  { printf '[INFO]  %s\n' "$*"; }
log_pass()  { printf '[PASS]  %s\n' "$*"; }
log_fail()  { printf '[FAIL]  %s\n' "$*" >&2; }
die()       { log_fail "$*"; exit 1; }

detect_python() {
  if command -v python3 >/dev/null 2>&1; then
    PYTHON=python3
  elif command -v python >/dev/null 2>&1; then
    PYTHON=python
  else
    die "未找到 python3/python，数据库断言无法执行"
  fi
}

host_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1"
  else
    printf '%s' "$1"
  fi
}

detect_device() {
  if [ -n "$DEVICE" ]; then return 0; fi
  local lines
  lines=$(adb devices | awk 'NR>1 && $2=="device" {print $1}')
  local count
  count=$(printf '%s\n' "$lines" | grep -c . || true)
  if [ "$count" -eq 1 ]; then
    DEVICE=$(printf '%s\n' "$lines" | head -n 1)
  elif [ "$count" -eq 0 ]; then
    die "没有在线的 adb 设备，请用 --serial 指定并确认 USB/无线调试已开启"
  else
    die "检测到 $count 台在线设备，请用 --serial 指定目标设备：$lines"
  fi
}

require_device() {
  adb -s "$DEVICE" shell "true" >/dev/null 2>&1 || die "设备 $DEVICE 不可达"
  adb -s "$DEVICE" shell "pm path $PKG" >/dev/null 2>&1 || die "设备 $DEVICE 未安装 $PKG"
  local grant
  grant=$(adb -s "$DEVICE" shell "cmd appops get $PKG | grep -o 'GET_USAGE_STATS: [a-z]*' | head -n 1" | tr -d '\r')
  case "$grant" in
    'GET_USAGE_STATS: allow') : ;;
    *) die "使用情况访问权限未授予（$grant），请先手动授权" ;;
  esac
}

# 唤醒屏幕并检测是否处于密码锁屏；脚本不处理锁屏密码，需人工解锁。
ensure_unlocked() {
  local wake
  wake=$(adb -s "$DEVICE" shell "dumpsys power | grep -o 'mWakefulness=[A-Za-z]*' | head -n 1" | tr -d '\r')
  if [ "$wake" = "mWakefulness=Asleep" ]; then
    adb -s "$DEVICE" shell "input keyevent 82" >/dev/null 2>&1
    sleep 1
  fi
  local keyguard
  keyguard=$(adb -s "$DEVICE" shell "dumpsys window | grep -o 'isStatusBarKeyguard=[a-z]*' | head -n 1" | tr -d '\r')
  if [ "$keyguard" = "isStatusBarKeyguard=true" ]; then
    die "设备 $DEVICE 处于锁屏状态，请先手动解锁（脚本不处理锁屏密码）后重跑"
  fi
}

init_result_dir() {
  detect_python
  detect_device
  require_device
  ensure_unlocked
  if [ -n "${TW_OUT_EXPLICIT:-}" ]; then
    OUT="$TW_OUT_EXPLICIT"
  else
    local base="${OUT:-${TMPDIR:-/tmp}/timewise-device-results}"
    OUT="$base/$(date +%Y%m%d-%H%M%S)"
  fi
  mkdir -p "$OUT"
  WORK="$OUT/_work"
  mkdir -p "$WORK"
  log_info "设备=$DEVICE 结果目录=$OUT 轮次=$ROUNDS"
}

assert_eq() {
  local actual="$1" expected="$2" label="$3"
  if [ "$actual" = "$expected" ]; then
    return 0
  fi
  log_fail "$label: 期望 [$expected]，实际 [$actual]"
  return 1
}

assert_ne() {
  local actual="$1" unexpected="$2" label="$3"
  if [ "$actual" != "$unexpected" ]; then
    return 0
  fi
  log_fail "$label: 不应为 [$unexpected]"
  return 1
}

assert_ok() {
  local status="$1" label="$2"
  if [ "$status" -eq 0 ]; then
    return 0
  fi
  log_fail "$label"
  return 1
}

ui_dump() {
  adb -s "$DEVICE" shell "uiautomator dump /sdcard/w.xml >/dev/null 2>&1; cat /sdcard/w.xml" > "$WORK/ui.xml"
}

ui_has() {
  grep -Fq -- "$1" "$WORK/ui.xml" && echo YES || echo NO
}

# 从 UI dump 的同一 node 标签内解析 text 对应的 bounds 中心，避免布局变化导致坐标失效。
tap_label() {
  local label="$1"
  ui_dump
  local xy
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

# 关闭会遮挡应用界面的系统弹框（华为「可用更新」、USB 连接方式）。
dismiss_system_dialogs() {
  local i
  for i in 1 2; do
    ui_dump
    if grep -Fq '可用更新' "$WORK/ui.xml" && grep -Fq '以后再说' "$WORK/ui.xml"; then
      tap_label '以后再说' || return 1
      sleep 1
    elif grep -Fq 'USB 连接方式' "$WORK/ui.xml"; then
      tap_label '取消' || return 1
      sleep 1
    else
      return 0
    fi
  done
  return 0
}

launch_app() {
  local wake
  wake=$(adb -s "$DEVICE" shell "dumpsys power | grep -o 'mWakefulness=[A-Za-z]*' | head -n 1" | tr -d '\r')
  if [ "$wake" = "mWakefulness=Asleep" ]; then
    adb -s "$DEVICE" shell "input keyevent 82" >/dev/null 2>&1
    sleep 1
  fi
  adb -s "$DEVICE" shell "am start -n $PKG/.MainActivity" >/dev/null 2>&1
  sleep 2
  dismiss_system_dialogs || return 1
}

launch_pkg() {
  adb -s "$DEVICE" shell "monkey -p $1 -c android.intent.category.LAUNCHER 1" >/dev/null 2>&1
}

monitor_enabled() {
  adb -s "$DEVICE" shell "run-as $PKG cat shared_prefs/monitor_enabled.xml" | grep -o 'value="[a-z]*"' | head -n 1
}

service_running() {
  adb -s "$DEVICE" shell "run-as $PKG cat shared_prefs/monitor_health.xml" | grep -o 'service_running" value="[a-z]*"' | head -n 1
}

last_event() {
  adb -s "$DEVICE" shell "run-as $PKG cat shared_prefs/monitor_health.xml" | sed -n 's/.*name="last_event">\([^<]*\).*/\1/p' | tr -d '\r'
}

service_count() {
  adb -s "$DEVICE" shell "dumpsys activity services $PKG | grep -c ServiceRecord" | tr -d '\r'
}

pid_of() {
  adb -s "$DEVICE" shell "pidof $PKG" | tr -d '\r'
}

# 导出 Room 数据库（含 WAL），后续用 db_scalar 断言。
snap_db() {
  adb -s "$DEVICE" exec-out run-as "$PKG" cat databases/timewise.db > "$WORK/tw.db"
  adb -s "$DEVICE" exec-out run-as "$PKG" cat databases/timewise.db-wal > "$WORK/tw.db-wal" 2>/dev/null || true
  adb -s "$DEVICE" exec-out run-as "$PKG" cat databases/timewise.db-shm > "$WORK/tw.db-shm" 2>/dev/null || true
}

db_scalar() {
  "$PYTHON" -c '
import sqlite3, sys
c = sqlite3.connect(sys.argv[1])
r = c.execute(sys.argv[2]).fetchone()
print("" if r is None or r[0] is None else r[0])
' "$(host_path "$WORK/tw.db")" "$1"
}

record_round() {
  local name="$1" round="$2" detail="$3" status="$4"
  printf '%s\t%s\t%s\t%s\n' "$name" "$round" "$status" "$detail" >> "$ROUND_LOG"
  if [ "$status" = PASS ]; then
    PASS_COUNT=$((PASS_COUNT + 1))
    log_pass "$name R$round $detail"
  else
    FAIL_COUNT=$((FAIL_COUNT + 1))
    log_fail "$name R$round $detail"
  fi
}

print_summary() {
  local name="$1"
  printf '\n===== %s 汇总 =====\n' "$name"
  printf 'PASS=%s FAIL=%s 轮次=%s\n' "$PASS_COUNT" "$FAIL_COUNT" "$ROUNDS"
  printf '逐轮日志: %s\n' "$ROUND_LOG"
  printf '结果目录: %s\n' "$OUT"
  [ "$FAIL_COUNT" -eq 0 ] && [ "$PASS_COUNT" -eq "$ROUNDS" ]
}
