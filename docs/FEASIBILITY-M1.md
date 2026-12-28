# TimeWise V1.0 — 技术可行性核查与 M1 验证计划

> 状态：**M1 已在用户批准调整后的范围内通过并收口**（2026-12-28，见第 10.15 节）。PCT-AL10 / API 29 上核心前台识别、授权撤销/恢复、桌面/系统设置、锁屏/息屏/亮屏/解锁、快捷设置独立展开、系统权限弹窗均已 10/10 可重复验证通过；分屏/多窗口 UNKNOWN 降级缺口已闭环（23/23 单测 + 5 轮正常切换 + 5 轮真实分屏复测，见 10.12）；14 分钟熄屏待机、进程回收重启 20+ 次通过。画中画、API 26–28 差异、小时级后台待机已移出 M1 范围，转列后续风险 / M2 前置，仍为未实测 / 暂缓（清单见 10.14）。**未进入 M2，进入 M2 需用户另行明确批准。**
> 范围：只核查 PRD 已确认的核心能力；前台识别技术路线已按用户确认改为 UsageStatsManager。

## 1. 初步结论

**结论：V1.0 核心方向有条件可行；M1 必须验证 UsageStatsManager 在目标设备上的事件完整性、时序和恢复行为。**

- UsageStatsManager 可查询系统记录的应用使用事件；需要用户在系统设置中授予“使用情况访问”特殊访问权限，不需要启用无障碍服务。
- API 29+ 使用 ACTIVITY_RESUMED / ACTIVITY_PAUSED；较早版本使用 MOVE_TO_FOREGROUND / MOVE_TO_BACKGROUND。屏幕交互和锁屏事件可用于保守清空前台推断状态。
- UsageEvents 是系统历史事件，不是保证秒级实时的前台回调。当前 M1 探针查询最近 24 小时事件并定时刷新，仅用于技术验证，不可直接作为最终计时主时钟。
- 分屏、多窗口、画中画、系统界面切换、OEM 定制和事件缺失可能使“最近恢复的 Activity”不等于唯一焦点窗口。无法确认时必须 UNKNOWN，不得补算。
- Android 11+ 默认过滤可见应用包；应用列表使用 launcher intent 最小查询声明。完整安装包清单需单独评估包可见性与发布政策。
- 当前 M1 不引入 AccessibilityService 或 Foreground Service。

## 2. 核心能力可行性矩阵

| 需求点 | 实现路径 | 权限/条件 | 风险与限制 | 结论 | 验证 |
|---|---|---|---|---|---|
| Android 8.0+ 原生应用 | Kotlin + Compose | 正常安装 | 需按 API 版本适配 | 可行 | API 26 编译及设备运行 |
| 启动器应用列表 | PackageManager launcher intent | 最小化 queries 声明 | 不等于完整安装包清单 | 有条件可行 | 与设备启动器逐项核对 |
| 前台应用识别 | UsageStatsManager.queryEvents | 用户授予 Usage Access 特殊访问权限 | 历史事件延迟、多窗口和 OEM 差异 | 有条件可行，M1 首要验证项 | 连续切换应用并核对事件顺序和时间 |
| 锁屏/息屏 | PowerManager、KeyguardManager 与 UsageEvents 屏幕/锁屏事件 | 系统状态 API | 事件顺序竞态；状态不明时必须暂停 | 有条件可行 | 锁屏、息屏、亮屏、解锁重复测试 |
| 有效前台计时 | 识别可靠后，以状态机和单调时钟累计确认区间 | 依赖 M1 识别准确 | UsageEvents 不能保证秒级实时 | 待 M1 验证 | 对比切换时间及保守误差 |
| 后台监控 | 暂不决定常驻服务；先验证查询可用性和进程恢复 | Usage Access | 后台进程调度与厂商限制 | 待验证 | 后台待机、进程回收后恢复 |
| 限额、延长、统计 | 依 PRD 后续阶段 | 依赖可信会话数据 | M1 未验证前不得开发 | 未验证 | M1 通过后再进入后续阶段 |

## 3. UsageStatsManager 技术边界

- queryEvents(begin, end) 返回系统记录的使用事件。
- Android Q（API 29）起优先使用 ACTIVITY_RESUMED / ACTIVITY_PAUSED；较早版本使用 MOVE_TO_FOREGROUND / MOVE_TO_BACKGROUND。
- 使用情况访问通过 AppOpsManager.OPSTR_GET_USAGE_STATS 检查，用户需在系统“使用情况访问”设置中授权。
- UsageEvents 是历史事件，不保证实时回调或精确到秒的切换边界。M1 探针轮询与事件重建仅用于观察，不代表最终计时架构已确定。
- 分屏、多窗口、画中画和系统窗口可能出现多个 Activity 状态；不能把最后一个事件简单等同于唯一焦点应用。
- 屏幕关闭、锁屏、权限撤销、事件缺失、空包名、进程重启后的状态不确定时，必须显示 UNKNOWN 并暂停，不允许推断或补计。
- 不读取无障碍节点、其他应用文本、聊天内容或通知。

参考：
- https://developer.android.com/reference/android/app/usage/UsageStatsManager
- https://developer.android.com/reference/android/app/usage/UsageEvents
- https://developer.android.com/reference/android/app/AppOpsManager#OPSTR_GET_USAGE_STATS
- https://developer.android.com/training/package-visibility

## 4. M1 最小验证范围

1. Kotlin + Compose 最小可构建工程。
2. 读取并展示可从启动器启动的应用列表。
3. 检查 Usage Access 授权状态，并提供打开系统授权页面的入口。
4. 通过 UsageEvents 识别并展示最近前台包名、事件类型和时间。
5. 对屏幕关闭、锁屏、无授权、无事件和无法确认状态安全降级为 UNKNOWN。
6. 不实现计时、限额、拦截、统计、临时延长或后台常驻服务。

## 5. M1 原始事件诊断

为定位 OEM 设备上“状态机包名不变但事件时间变化”的现象，诊断页同时展示：
- 状态机推断的前台包名、最近处理的状态事件类型与时间。
- 本轮查询返回的最后一条原始 UsageEvents 包名、事件类型、事件时间及事件数量。

原始事件字段只用于诊断，不代表该包名就是唯一焦点窗口；事件数量为 0 或原始事件与状态机结果不一致时，不得据此开始计时。设备验证仍需逐项核对应用切换、桌面和锁屏行为。

## 6. 设备验证清单

M1 范围内每项至少重复 10 次并记录设备型号、Android 版本、授权状态和事件时间（范围调整见 10.15）：
- 首次授权与撤销授权。
- 在两个普通应用间反复切换，核对包名和切换顺序。
- 返回桌面、打开系统设置、展开通知栏和快捷设置。
- 输入法显示、系统权限弹窗。
- 锁屏、息屏、亮屏、解锁。
- 分屏、多窗口（画中画已移出 M1 范围，见 10.15）。
- 进程回收后重新打开探针（小时级后台待机已移出 M1 范围，见 10.15；14 分钟待机见 10.11）。
- API 29+ 事件类型映射（API 26–28 差异已移出 M1 范围，见 10.15）。

**通过条件：**事件顺序和状态边界可重复解释；无授权或无法确认时明确 UNKNOWN；锁屏/息屏不保留旧应用作为前台；不将未知区间归属给应用。构建成功不等于设备实测通过。通知栏 / 控制中心 / 输入法期间无前台边界事件已按用户决定不作为待处理项；系统权限弹窗产生明确边界事件，M2 计时须按 PRD 排除系统界面包名。

## 7. 其他技术风险

- Foreground Service 在 Android 12+ 和 Android 14+ 有后台启动、服务类型及权限限制；当前 M1 不引入。
- Room、DataStore、每日重置、限额和临时延长属于后续阶段，不在 M1 实现。
- 未实测的 Android 版本与厂商行为均标记为待验证。

## 8. 官方参考资料

- UsageStatsManager：https://developer.android.com/reference/android/app/usage/UsageStatsManager
- UsageEvents：https://developer.android.com/reference/android/app/usage/UsageEvents
- Usage Access：https://developer.android.com/reference/android/app/AppOpsManager#OPSTR_GET_USAGE_STATS
- Package visibility：https://developer.android.com/training/package-visibility
- Foreground service restrictions：https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start


## 9. M1 探针查询与状态生命周期修正

- 轮询查询采用 2 分钟重叠窗口，避免仅从上次查询时间之后读取而永久漏掉短暂延迟写入的事件；重叠区间按时间顺序重放。
- 锁屏/息屏期间仍查询 UsageEvents 并推进查询游标，随后强制将前台状态置空，避免跳过锁屏区间内的系统事件；此时不暴露任何前台应用。
- Compose 识别结果状态不再因应用列表/权限刷新键变化而重建，避免轮询协程继续更新已经脱离界面的旧状态对象。
- 这些改动属于探针诊断可靠性修正，不代表华为设备上的 OEM 事件完整性已经实测通过。UsageEvents 延迟超过重叠窗口、分屏和多窗口等情况仍需设备验证。

## 10. 真机实测记录（2026-12-28）

### 10.1 环境与基线

- 设备：PCT-AL10（华为），Android 10 / API 29，`GET_USAGE_STATS: allow`。
- 应用：`com.junctioner.timewise` 0.1.0-m1，分支 `fix/m1-usageevents-cursor-overlap`（ae70317）构建产物 `app-debug.apk`（2026-12-27 23:12）。
- 本地单测：`:app:testDebugUnitTest` 9 tests / 0 failures / 0 errors。
- 证据来源：探针界面 `uiautomator dump` 文本、`dumpsys usagestats` 的 `Last 24 hour events` 事件段、`dumpsys input_method`、`appops get`。仅读取系统事件与自身界面，未读取其他应用 UI、文字或通知。

### 10.2 逐项结果

| 清单项 | 重复次数 | 实测结果 | 判定 |
|---|---|---|---|
| 授权撤销与恢复 | 10 轮 | 撤销后每轮均显示「未授权使用情况访问 / 包名暂无 / UNKNOWN / 0 事件」；恢复后 10/10 显示「已授权 / ACTIVITY_RESUMED / com.junctioner.timewise」；最终 `GET_USAGE_STATS: allow` | 通过 |
| 两个普通应用反复切换（com.baidu.searchbox ↔ com.quark.browser） | 10 轮 | 系统事件顺序可重复解释：A 的 PAUSED/STOPPED 与 B 的 RESUMED 按时间到达，10 轮中 B 最终 RESUMED 均为 `com.quark.browser`；探针原始事件字段与系统日志一致（末条为 `EVENT_23` = `ACTIVITY_STOPPED`，reducer 正确忽略） | 系统事件通过；**探针识别结果不通过**（见 10.3） |
| 返回桌面 / 打开系统设置 | 10 轮 | 每轮依次产生 `com.quark.browser` → `com.huawei.android.launcher` → `com.android.settings` 的 `ACTIVITY_RESUMED`，顺序与时间戳一致 | 系统事件通过；探针识别结果不通过 |
| 展开通知栏 / 快捷设置 | 10 轮 | 通知栏面板展开（「没有通知」），10/10 期间无新增 `ACTIVITY_RESUMED`/`ACTIVITY_PAUSED`/屏幕/锁屏事件，最后前台事件仍停留在 `com.android.settings`；快捷设置面板未通过 UI 文本确认独立展开 | 事件边界已记录；快捷设置独立展开待验证 |
| 输入法显示 | 10 轮 | `mInputShown=true→false` 10/10；期间无新增前台/屏幕/锁屏事件，前台事件仍停留在 `com.baidu.searchbox` | 事件边界已记录 |
| 进程回收后重新打开探针 | 20+ 次 | 每轮采样前 `am force-stop` 后重新启动，权限状态与事件读取均正常恢复 | 通过 |
| 锁屏、息屏、亮屏、解锁 | 0 | 设备存在锁屏密码，触发熄屏/锁屏会导致设备锁死且无法由 adb 自动解锁，本轮未执行 | 待验证（需用户解锁配合） |
| 系统权限弹窗 | 0（原始轮次） | 未找到可稳定触发的运行时权限弹窗场景；后续已补测 10/10，见 10.13 A | 事件边界通过（结论以 10.13 A 为准） |
| 分屏、多窗口、画中画 | 1 次尝试 | `am start --windowingMode 3` 后窗口配置仍为 `fullscreen`，未能进入分屏；画中画无法由 adb 稳定触发 | 待验证 |
| 长时间后台待机 | 0 | 未执行小时级待机 | 待验证 |
| API 26–28 与 API 29+ 差异 | API 29 | 仅覆盖 Android 10（API 29）；`ACTIVITY_RESUMED=1`、`ACTIVITY_PAUSED=2`、`ACTIVITY_STOPPED=23`，其中 `ACTIVITY_STOPPED` 映射为 `OTHER` 并忽略 | API 29 已记录；API 26–28 待验证 |

### 10.3 关键发现（阻塞 M1 通过）

1. **探针自身前台事件覆盖识别状态**：10/10 轮切换采样中，探针 UI 的「最近识别的包名」始终为 `com.junctioner.timewise`，「最近一次状态转换」始终为 `ACTIVITY_RESUMED`，「状态转换时间」为探针自身被启动的时刻。原因是将探针自身包纳入 `ForegroundEventReducer`，每次打开探针都会产生更晚的 `ACTIVITY_RESUMED`，把此前推断的第三方前台应用覆盖。因此当前探针**无法验证对其他应用包名的识别**，这正是此前「状态机包名不变但事件时间变化」现象的根因。
2. **原始事件诊断与系统日志一致**：10 轮中「最近一条原始事件包名/类型/时间」均与 `dumpsys usagestats` 末条事件吻合（如 `com.quark.browser / EVENT_23 / 1798412888888`），说明 `UsageEvents.queryEvents` 的读取与 2 分钟重叠窗口重放本身工作正常；`EVENT_23`（`ACTIVITY_STOPPED`）被正确归为 `OTHER` 而不改变状态。
3. **通知栏与输入法不产生前台边界事件**：这两类系统界面期间 UsageEvents 不发出 `ACTIVITY_PAUSED`/`ACTIVITY_RESUMED` 或屏幕事件，基于 UsageEvents 的状态机会继续保持此前应用为前台。**用户决定（2026-12-28）：该现象事件边界已由 10/10 实测记录并解释，不再作为待考虑风险或 M2 额外处理项**；不针对通知栏、控制中心、输入法新增特殊分支。M2 通用保守规则（状态不明即 UNKNOWN / 暂停、不推断归属、不补计）不变。

### 10.4 结论与下一步

按第 6 节通过条件，M1 **未通过**：核心识别结果显示探针自身而非目标应用；锁屏/息屏、分屏/多窗口/画中画、权限弹窗、长时间待机、API 26–28 仍待验证。

需要用户明确批准后才能改动探针，再重新执行清单验证；在此之前不得推进 M2。

### 10.5 排除探针自身包后的复测（2026-12-28 07:30）

- 已批准的改动：`ForegroundEventReducer.reduce` 增加 `ownPackageName` 参数并过滤自身事件；`UsageStatsProbe` 采集与原始事件诊断均跳过自身包；新增 3 个 JUnit 用例（总计 12 tests / 0 failures / 0 errors），`:app:testDebugUnitTest :app:assembleDebug` 通过，新 APK 已安装到 PCT-AL10。
- 授权撤销/恢复复测 10/10：撤销均显示「未授权 / UNKNOWN / 0 事件」；恢复后 10/10 不再误报 `com.junctioner.timewise`，均显示「已授权 / UNKNOWN / ACTIVITY_PAUSED」。最终 `GET_USAGE_STATS: allow`。
- 双应用切换复测 10/10：探针 UI 10/10 显示「无法确认前台应用（UNKNOWN） / 包名暂无 / ACTIVITY_PAUSED」，原始事件末条仍为 `com.quark.browser / EVENT_23`（`ACTIVITY_STOPPED`），与系统日志一致。
- 解锁后一次观察：状态转换为 `SCREEN_NOT_INTERACTIVE`，包名暂无，原始事件 `android / EVENT_18`（`KEYGUARD_HIDDEN`）；为「锁屏/息屏不保留旧应用作为前台」提供部分证据，但锁屏期间 UI 不可读，该项仍标记待验证。
- **新根因**：排除自身包后，打开探针必然使此前前台应用产生 `ACTIVITY_PAUSED`，而探针自身 `ACTIVITY_RESUMED` 已被过滤；按保守规则，PAUSED 清空前台状态，因此探针界面恒为 UNKNOWN，仍无法验证「识别到其他应用包名」。
- **判定**：M1 仍未通过。后续需用户明确批准进一步调整诊断语义（例如忽略由探针自身打开引起的 PAUSED，或展示最近一次第三方 `ACTIVITY_RESUMED`），或明确改以系统 UsageEvents 日志作为 M1 验证依据；在此之前不得推进 M2。

### 10.6 忽略探针打开引起的 PAUSED 后复测（2026-12-28 07:45）

- 已批准改动：`ForegroundEventReducer.reduce` 增加 `selfResumeTimeMillis` 参数与 1000ms 容差，忽略紧邻探针自身 `ACTIVITY_RESUMED` 之前的第三方 `ACTIVITY_PAUSED`；`UsageStatsProbe` 采集最近一次自身前台事件时间。`SCREEN_*` / `KEYGUARD_*` 事件仍无条件清空前台状态。新增 4 个 JUnit 用例，总计 **16 tests / 0 failures / 0 errors**；`:app:testDebugUnitTest :app:assembleDebug` 通过，新 APK 已安装到 PCT-AL10。
- 双应用切换 10/10：探针 UI 均显示「根据最近使用事件推断 / `com.quark.browser` / `ACTIVITY_RESUMED`」，状态转换时间与系统事件一致；不再误报 `com.junctioner.timewise`，也不再恒为 UNKNOWN。
- 授权撤销与恢复 10/10：撤销均显示「未授权 / UNKNOWN / 0 事件」；恢复后均显示「已授权 / `com.huawei.android.launcher` / `ACTIVITY_RESUMED`」。最终 `GET_USAGE_STATS: allow`。
- 返回桌面 / 打开系统设置 10/10：桌面 10/10 显示 `com.huawei.android.launcher`，系统设置 10/10 显示 `com.android.settings`，顺序与时间戳一致。
- 锁屏/息屏：解锁后观察到 `SCREEN_NOT_INTERACTIVE` → UNKNOWN（见 10.5），但锁屏期间 UI 不可读且未主动执行 10 次锁屏/息屏循环，仍标记待验证。
- **判定**：核心前台识别链路（事件顺序可重复解释、状态边界与探针输出一致、无授权/无法确认时明确 UNKNOWN）在 PCT-AL10 / API 29 上**通过**；按第 6 节全量清单与 AGENTS.md 完成定义，锁屏/息屏主动循环、分屏/多窗口/画中画、系统权限弹窗、长时间后台待机、API 26–28 仍待验证，因此**不宣告 M1 全量完成，不进入 M2**。通知栏/控制中心/输入法期间无前台边界事件（见 10.3）按用户决定不再单列为待处理项。

### 10.7 锁屏 / 息屏 / 亮屏 / 解锁 10 轮实测（2026-12-28 07:55–07:59）

- 环境：PCT-AL10（华为），Android 10 / API 29，`GET_USAGE_STATS: allow`，`com.junctioner.timewise` 0.1.0-m1（提交 `3cb874b` 构建）。
- 每轮流程：先切到 `com.quark.browser` 并打开探针，确认锁屏前显示第三方包名 → 电源键熄屏并锁屏 → 亮屏、上滑、输入密码解锁 → 读取探针界面与系统事件。
- 结果 10/10：
  - 锁屏前：探针均显示「根据最近使用事件推断 / `com.quark.browser` / `ACTIVITY_RESUMED`」（状态转换时间示例 `1798415770516`、`1798415973639`）。
  - 锁屏事件：每轮均产生 `SCREEN_NON_INTERACTIVE` 与 `KEYGUARD_SHOWN`（`package=android`，示例 `07:56:18`、`07:59:41`）。
  - 解锁事件：每轮均产生 `SCREEN_INTERACTIVE` 与 `KEYGUARD_HIDDEN`（示例 `07:56:22` / `07:56:26`、`07:59:45` / `07:59:49`）。
  - 解锁后探针界面：10/10 显示「无法确认前台应用（UNKNOWN） / 最近识别的包名：暂无」，最近一次状态转换为 `KEYGUARD_HIDDEN` 或 `SCREEN_NOT_INTERACTIVE`；**不保留旧应用作为前台，不推断或补计未知区间**。
- 判定：第 6 节通过条件「无授权或无法确认时明确 UNKNOWN」「锁屏/息屏不保留旧应用作为前台」「不将未知区间归属给应用」在 API 29 上 10/10 通过。
- 剩余待验证：分屏/多窗口/画中画、系统权限弹窗、长时间后台待机、API 26–28 差异、快捷设置面板独立展开。设备最终状态 `GET_USAGE_STATS: allow`，`screen_off_timeout` 已恢复 300000ms。

### 10.8 待验证项暂缓记录（2026-12-28 08:03）

用户明确决定：第 10.7 节列出的 5 项暂不处理。随后用户要求「PCT-AL10 可测试的先执行」，因此分屏/多窗口、快捷设置独立展开与后台待机已补测，见 10.9–10.11；系统权限弹窗与画中画各探测 1 次，见 10.13；系统权限弹窗随后按 ≥10 次门槛补测 10/10 通过，见 10.13 A。下表保留原始证据边界，结论以 10.9–10.11、10.13 为准。画中画、API 26–28 与小时级待机仍暂缓。

| 暂缓项 | 当前证据边界 |
|---|---|
| 分屏 / 多窗口 / 画中画 | 仅尝试一次 `am start --windowingMode 3`，未进入分屏；分屏/多窗口见 10.9、10.12，画中画仍无实测结论（10.13 B） |
| 系统权限弹窗 | 原始未触发；10.13 A 已补测 10/10 通过，移出暂缓 |
| 长时间后台待机 | 未执行小时级待机；仅验证 `am force-stop` 后重启恢复及 14 分 28 秒熄屏待机（10.11） |
| API 26–28 差异 | 仅覆盖 API 29；API 26–28 事件类型映射未实测 |
| 快捷设置面板独立展开 | 通知栏展开期间无前台边界事件已记录；快捷设置见 10.10，10/10 事件边界已记录 |

范围与影响：

- 上述项目状态由「待验证」调整为「暂缓验证」，不是「通过」；按 AGENTS.md 仍须如实标记为未实测，不得据此推断这些场景安全。（此为该时点记录；后续补测结论以 10.9–10.11、10.13 为准。）
- M1 判定维持：PCT-AL10 / API 29 上核心前台识别与第 6 节通过条件 10/10 可重复验证通过；因存在暂缓项，不宣告 M1 全量完成。
- 后续若进入 M2，涉及多窗口、未知后台区间的分支必须继续按保守规则处理（状态不明即 UNKNOWN / 暂停，不推断归属、不补计）。通知栏/控制中心/输入法期间无前台边界事件（见 10.3、10.10）已由用户决定不再作为待考虑风险或 M2 额外处理项。
- 进入 M2 仍需用户明确批准；本决定仅暂缓验证项，不构成阶段推进授权。

### 10.9 分屏 / 多窗口 10 轮实测（2026-12-28 09:04–09:10）

- 环境：PCT-AL10 / API 29，`GET_USAGE_STATS: allow`。临时将 `settings put secure split_screen_mode 1`（测试结束恢复 0），每轮先 `am force-stop` 百度/夸克/探针/`com.huawei.intelligent.Workspace` 并 `input keyevent 3`，再以 `am start --windowingMode 3 -n com.baidu.searchbox/.SplashActivity` 建立主窗口、`am start --windowingMode 4 -n com.quark.browser/com.ucpro.MainActivity` 建立副窗口，最后以 `--windowingMode 4` 打开探针读取自身界面。
- 10/10 轮确认 `dumpsys activity activities` 同时存在 `split-screen-primary` 与 `split-screen-secondary`（并留存实际分屏截图）。
- 系统事件：每轮 1–2 秒内对 `com.baidu.searchbox` 与 `com.quark.browser` **均产生 `ACTIVITY_RESUMED`**，说明分屏下存在多个同时处于恢复态的 Activity。
- 探针结果：10/10 显示「根据最近使用事件推断 / `com.quark.browser` / `ACTIVITY_RESUMED`」，只取末条 RESUMED 包名，**未按第 4 节与 AGENTS.md 要求输出 UNKNOWN**。
- 附加观察：交替主副应用顺序（夸克主、百度副）的 5 轮未能建立分屏，说明该 OEM 分屏重建对启动顺序敏感；不影响上述 10 轮有效分屏结论。
- **判定：不通过（暴露代码缺口）**。`ForegroundEventReducer` 当前仅按时间戳取最后一条 RESUMED，不检测多窗口/并发 RESUMED。后续若进入 M2，必须先增加多窗口状态检测或并发 RESUMED 判定，状态不明即 UNKNOWN / 暂停，不得推断归属；此项需用户批准后方可改动。
- 修复与复测结果见第 10.12 节：已按批准修复并在真机 5/5 轮分屏复测中输出 UNKNOWN，原缺口闭环。

### 10.10 快捷设置面板独立展开 10 轮实测（2026-12-28 09:16–09:19）

- 触发：从状态栏右侧下滑（`input swipe 900 20 900 1000 250`）独立展开 EMUI「控制中心 / 快捷设置」，以 `content-desc="屏幕亮度"`、`content-desc="展开快捷设置"` 确认展开（截图证据留存）。
- 10/10 轮：展开前、展开中、收起后 `dumpsys usagestats` 末条前台/屏幕事件完全相同（均为 `com.quark.browser / ACTIVITY_RESUMED`，时间戳不变）；探针界面前后一致，10/10 显示「根据最近使用事件推断 / `com.quark.browser`」。
- **判定：事件边界记录完成、可重复解释**。与通知栏、输入法一致：遮挡期间 UsageEvents 不发出前台边界事件，状态机继续保持此前应用为前台。按用户决定，该类界面不再作为待考虑风险或 M2 额外处理项；M2 通用保守规则不变。

### 10.11 屏幕关闭后台待机实测（2026-12-28 09:20:49–09:35:17，14 分 28 秒）

- 不执行 `am force-stop`，探针保持前台启动后通过电源键熄屏；权限保持 `GET_USAGE_STATS: allow`；测试前 `screen_off_timeout` 临时设为 3600000，结束后恢复 300000。
- 进程：09:20:41 `pidof com.junctioner.timewise` = 31991；09:27:53、09:35:17 两次采样均为 31991，未回收；`logcat -b crash` 无 timewise 崩溃。
- 电源状态：`mAwake=false`，`dumpsys deviceidle` 为 `mState=INACTIVE mLightState=IDLE`。
- 事件：09:20:49 产生 `SCREEN_NON_INTERACTIVE` + `KEYGUARD_SHOWN` 及两个应用的 `ACTIVITY_PAUSED`/`ACTIVITY_STOPPED`；此后 14 分钟内无 `ACTIVITY_RESUMED`，系统仍持续写入 `STANDBY_BUCKET_CHANGED`（09:21:03、09:25:53、09:31:02），无事件断档。
- 判定：14 分钟熄屏待机下进程存活、授权保持、无错误前台归属。**小时级待机仍未覆盖**；待机结束后因锁屏密码界面未能读取探针 UI，未对解锁后探针内部状态作推断。

### 10.12 分屏 UNKNOWN 降级缺口修复与复测（2026-12-28 10:00–10:14）

- 用户批准改动 `ForegroundEventReducer` 后实施。新增 `CONCURRENT_RESUME_WINDOW_MILLIS = 5000L` 与 `AMBIGUOUS_MULTI_WINDOW` 状态：
  - 当不同包在 5 秒内先后 `ACTIVITY_RESUMED` / `MOVE_TO_FOREGROUND` 且先前包未 `ACTIVITY_PAUSED` / `MOVE_TO_BACKGROUND` 时，判定为并发恢复（分屏/多窗口/画中画），输出 `UNKNOWN`（`packageName=null`，`eventType=AMBIGUOUS_MULTI_WINDOW`），不再取末条 RESUMED 推断归属。
  - 若先前包的 PAUSED 在窗口内到达，则按延迟 PAUSED 的正常单窗口切换处理，保留已验证的切换容错。
  - 歧义状态在重叠重放中幂等保持；仅在出现真实 PAUSED 且超过歧义窗口后的稳定单一 RESUMED，或 `SCREEN_*` / `KEYGUARD_*` 边界后解除，避免退出分屏后永久停留在 UNKNOWN，也避免单条迟到 RESUMED 过早解除歧义。
- 单测：新增 7 个用例（含歧义恢复与窗口内保持），`:app:testDebugUnitTest :app:assembleDebug` **BUILD SUCCESSFUL，23 tests / 0 failures / 0 errors**；新 APK 已安装到 PCT-AL10。
- 真机复测（用户手动解锁后执行，PCT-AL10 / API 29，`GET_USAGE_STATS: allow`）：
  - 正常双应用切换 5/5：探针均显示「根据最近使用事件推断 / `com.quark.browser` / `ACTIVITY_RESUMED`」，状态转换时间与系统事件一致，无回归。
  - 真实分屏 5/5：`dumpsys activity activities` 同时出现 `split-screen-primary` 与 `split-screen-secondary`，探针均显示「无法确认前台应用（UNKNOWN）」，不再推断为末条 RESUMED 的包名。分屏窗口较小导致诊断页仅渲染到「识别状态」一行，不影响 UNKNOWN 判定。
  - 退出分屏后 1 次正常切换：探针恢复显示 `com.quark.browser / ACTIVITY_RESUMED`，确认歧义可解除。
- **判定：10.9 节暴露的分屏 UNKNOWN 缺口已闭环**。边界：画中画、API 26–28 与小时级待机仍暂缓（系统权限弹窗当时暂缓，随后于 10.13 A 补测 10/10 通过）；通知栏/控制中心/输入法期间无前台边界事件按用户决定不再作为待考虑风险或 M2 额外处理项（见 10.3、10.10），M2 通用保守规则不变。设备已恢复 `split_screen_mode=0`、`screen_off_timeout=300000ms`、`GET_USAGE_STATS: allow`。

### 10.13 系统权限弹窗与画中画探测（2026-12-28 10:25–10:37）

用户要求「画中画和权限弹窗先各跑一次，结果出来再定」，随后决定「权限弹窗按 ≥10 次重复验证来定」。本次只做探测与记录，未修改代码、未改 PRD、未改业务规则。

**A. 系统权限弹窗（10/10 通过）**

- 触发：临时撤销 `com.huawei.camera` 的 `android.permission.CAMERA`（原 `GRANTED_BY_DEFAULT`），启动 `com.huawei.camera/com.huawei.camera`。系统窗口为 `com.android.permissioncontroller/com.android.packageinstaller.permission.ui.GrantPermissionsActivity`，`Intent act=android.content.pm.action.REQUEST_PERMISSIONS`。
- 单次基线（10:26:59，状态转换时间 `1798424819707`）：`ACTIVITY_RESUMED com.huawei.camera` → `ACTIVITY_PAUSED com.huawei.camera` → `ACTIVITY_RESUMED com.android.permissioncontroller`。随后打开探针，探针 UI 显示「识别状态：根据最近使用事件推断 / 最近识别的包名：`com.android.permissioncontroller` / `ACTIVITY_RESUMED` / `1798424819707`」，与系统事件一致；打开探针产生 `ACTIVITY_PAUSED com.android.permissioncontroller` → `ACTIVITY_RESUMED com.junctioner.timewise`。
- 10 轮补测（10:35:06–10:36:58，每轮：`am force-stop` 相机与探针 → `pm revoke` CAMERA → 启动相机 → 读取 `mCurrentFocus` 与 `dumpsys usagestats` → 打开探针读取自身 UI → `pm grant` 恢复 CAMERA）：
  - 10/10 轮 `mCurrentFocus` 均为 `com.android.permissioncontroller/.GrantPermissionsActivity`。
  - 10/10 轮系统事件均产生 `ACTIVITY_RESUMED com.android.permissioncontroller`，状态转换时间依次为 `1798425306535`、`1798425316934`、`1798425327082`、`1798425337187`、[第 5 轮 UI 采样失败，补采 `1798425418418`]、`1798425357738`、`1798425367906`、`1798425379070`、`1798425388811`、`1798425398607`。
  - 10/10 轮探针 UI 均显示「根据最近使用事件推断 / `com.android.permissioncontroller` / `ACTIVITY_RESUMED`」，状态转换时间与当轮系统事件一致；第 5 轮 `uiautomator dump` 偶发为空，按同流程补采 1 次成功（共 11 次触发），补采结果同样一致。
- 判定：**权限弹窗与通知栏/控制中心/输入法不同，会产生明确的前台边界事件 `ACTIVITY_PAUSED` + `ACTIVITY_RESUMED`（`com.android.permissioncontroller`）**；事件顺序与状态边界 10/10 可重复解释，探针输出与系统事件一致，该项达到第 6 节 ≥10 次门槛，**通过**。边界：`com.android.permissioncontroller` 属系统界面包名，M2 计时须按 PRD「进入系统界面不计入有效前台时间」排除，这不影响 M1 前台识别链路的判定。本次未改代码与 M2 规则。

**B. 画中画（1 次探测，未能建立真实画中画窗口）**

- 环境：PCT-AL10 / API 29，`GET_USAGE_STATS: allow`。同一轮内尝试 4 种触发路径：
  1. 本地视频 `content://media/external/video/media/82875` → `com.huawei.himovie` 全屏播放 → 按 Home：系统建立 `TaskRecord{... A=10050:com.huawei.himovie.pip ...}` 且 Activity 带 `supportsEnterPipOnTaskSwitch: true`，但窗口仍为 `mWindowingMode=fullscreen`、`mViewVisibility=0x8`、`mHasSurface=false`，`mResumedActivity=com.huawei.android.launcher`，未进入 PINNED 小窗；UsageEvents 为 himovie PAUSED → launcher RESUMED。
  2. `am start --windowingMode 2` 启动同一视频：被系统忽略，无新事件。
  3. 最近任务点击系统控件 `com.huawei.android.launcher:id/splitscreen_task`（`content-desc="点击启动悬浮窗"`）：创建 `com.huawei.himovie.pip` 任务并产生 `10:29:44 ACTIVITY_RESUMED com.huawei.himovie`（此前 `10:29:21 launcher ACTIVITY_RESUMED` 且 launcher 未 PAUSED，间隔 23 秒）；窗口未变为 pinned，随后回到 `com.huawei.himovie/...LocalVideoActivity` 全屏列表，截图确认无悬浮小窗。
  4. YouTube VIEW intent 打开视频链接并按 Home：Activity 带 `supportsEnterPipOnTaskSwitch: true`，但 `dumpsys media_session` 无 `state=PLAYING`（视频未播放），按 Home 后仅 youtube PAUSED → launcher RESUMED，未进入 PiP。
- 判定：**未能建立真实画中画窗口，PiP 仍无实测结论**。10:29:21 launcher RESUMED → 10:29:44 himovie RESUMED（间隔 23 秒、launcher 未 PAUSED）的事件序列因无法确认对应真实 PiP 小窗，不作为有效 PiP 证据；仅作为「超过 5 秒歧义窗口后迟到 RESUMED」的观察记录，不据此改动状态机。
- 设备恢复：`GET_USAGE_STATS: allow`、`split_screen_mode=0`、`float_task_state=0`、`screen_off_timeout=300000ms`；临时撤销的 `com.huawei.camera` CAMERA 与 `com.baidu.BaiduMap` 定位权限均已恢复原值（含 flags）；A 节 10 轮补测结束后同样核对并恢复上述状态。

### 10.14 移出 M1 范围的后续验证项清单（2026-12-28）

按第 10.15 节用户批准的范围调整，下列 3 项不再属于 M1 通过条件，转列后续风险 / M2 前置。三项均为**未实测 / 暂缓验证**，不是「通过」；不得据此推断这些场景安全。本清单不构成阶段推进授权，进入 M2 仍需用户明确批准。

| # | 待办项 | 当前状态与证据 | 所需测试环境 / 条件 | 验证内容与通过口径 |
|---|---|---|---|---|
| 1 | 画中画（PiP）前台边界实测 ≥10 轮 | 暂缓验证；0 轮有效实测。10.13 B 四条路径（华为视频本地播放 + Home、`--windowingMode 2`、最近任务悬浮窗、YouTube + Home）均未建立 PINNED 小窗 | 可稳定进入标准 Android PiP（`WINDOWING_MODE_PINNED`）且能实际播放媒体的应用与环境；当前设备 YouTube 无可用视频播放、华为视频未进入 PINNED。若需自建可调用 `enterPictureInPictureMode()` 的测试应用，须用户先批准 | 记录进入/处于/退出 PiP 时的 `UsageEvents` 边界（是否 PAUSED/RESUMED/并发恢复）与探针输出；状态不明即 UNKNOWN / 暂停，不推断归属、不补计；≥10 次可重复解释。若暴露缺口，须先批准修复状态机 |
| 2 | API 26–28 与 API 29+ 事件类型差异实测 | 暂缓验证；仅覆盖 PCT-AL10 / API 29（`ACTIVITY_RESUMED=1`、`ACTIVITY_PAUSED=2`、`ACTIVITY_STOPPED=23` 映射为 OTHER） | Android 8.0（API 26）、8.1（API 27）、9（API 28）真机，安装同版 M1 APK 并手动授予 Usage Access；不能用 API 29 或模拟器替代 | 逐版本核对 `MOVE_TO_FOREGROUND` / `MOVE_TO_BACKGROUND` 映射、屏幕与锁屏事件、并发恢复判定、授权撤销/恢复、桌面与系统设置切换；每台设备 ≥10 次可重复记录，差异须闭环解释 |
| 3 | 小时级后台待机实测 | 暂缓验证；已完成 14 分 28 秒熄屏待机（10.11：进程存活、授权保持、事件无断档），小时级未覆盖 | 目标设备保持 `GET_USAGE_STATS: allow`，探针前台启动后熄屏连续待机 ≥1 小时，不执行 `am force-stop`；测试前临时延长 `screen_off_timeout`，结束后恢复 300000；结束时由用户手动解锁后读取探针 UI（避免锁屏密码尝试次数耗尽） | 定时采样 `pidof`、`appops get`、`dumpsys deviceidle`、`dumpsys usagestats`（采样点 ≥10 次），核对进程存活/回收恢复、权限保持、事件是否断档、无错误前台归属、解锁后状态恢复 |

共同约束：

- 每项须记录设备型号、Android 版本、授权状态与事件时间；构建成功不等于设备实测通过。
- 实测若暴露代码缺口，按 AGENTS.md 先报告并获用户批准后再改动；不得为通过验证放宽 UNKNOWN / 暂停与不推断归属的保守规则。
- 三项已移出 M1 范围，须在 M2 及后续阶段按上表条件补测；通知栏/控制中心/输入法已按用户决定不作为待处理项（见 10.3、10.10）。

### 10.15 M1 范围调整与收口结论（用户批准，2026-12-28 10:44）

用户明确选择「2 调整范围后收口」，批准修改 `AGENTS.md` 第 3 节 B 与本文档第 6 节的 M1 通过条件，将 3 项未实测项移出 M1 范围。此前 10.4、10.5、10.8、10.12、10.13 中「M1 未通过 / 不宣告全量完成」等表述均为当时时点的结论，最终判定以本节为准。

**调整内容**

| 调整项 | 调整前（M1 必测） | 调整后 |
|---|---|---|
| 画中画前台边界 | 第 6 节清单「分屏、多窗口及画中画」 | 移出 M1，转列后续风险 / M2 前置；10.13 B 已记录 0 轮有效实测 |
| API 26–28 事件类型差异 | 第 6 节清单「API 26–28 与 API 29+ 事件类型差异」 | 移出 M1，仅保留 API 29+ 映射在 M1 范围内；API 26/27/28 转列后续风险 / M2 前置 |
| 小时级后台待机 | 第 6 节清单「长时间后台待机」 | 移出 M1，转列后续风险 / M2 前置；14 分 28 秒熄屏待机（10.11）与进程回收重启 20+ 次仍在 M1 已验证范围内 |

**M1 在调整后范围内的收口判定：通过**

- 已实现：Kotlin + Compose 最小可构建工程、launcher 应用列表、Usage Access 状态检查与设置入口、UsageEvents 采集与 `ForegroundEventReducer` 状态机、2 分钟重叠窗口重放与幂等去重、原始事件诊断、UNKNOWN / 锁屏 / 息屏安全降级；未实现限额、统计、拦截、临时延长、复杂 UI、云功能或后台常驻服务。
- 已验证（PCT-AL10 / API 29，`GET_USAGE_STATS: allow`）：授权撤销/恢复 10/10；双应用切换 10/10；桌面与系统设置 10/10；通知栏/快捷设置与输入法 10/10 事件边界；系统权限弹窗 10/10（产生明确边界事件）；锁屏/息屏/亮屏/解锁 10/10（UNKNOWN、不保留旧应用、不推断归属）；真实分屏 10/10 暴露缺口后经修复并 5/5 正常切换 + 5/5 分屏复测闭环；进程回收后重启 20+ 次；14 分 28 秒熄屏待机；`:app:testDebugUnitTest :app:assembleDebug` 23/23 单测通过。
- 已按用户决定不处理：通知栏 / 控制中心 / 输入法期间无前台边界事件（10.3、10.10）。
- 未实测 / 暂缓（移出 M1，见 10.14）：画中画、API 26–28 差异、小时级后台待机。不得据此推断这些场景安全。
- 文档一致性：`AGENTS.md` 第 3 节 B/C 与本文档头部状态、第 6 节、10.14 节已同步；`docs/PRD-V1.0.md` 冻结业务规则未改。

**边界：** M1 收口不等于进入 M2。进入 M2 需用户另行明确批准；M2 须处理 10.14 三项转列项，并按 PRD 排除系统界面包名（含 `com.android.permissioncontroller`）的计时，以及按保守规则处理多窗口与未知后台区间（状态不明即 UNKNOWN / 暂停，不推断归属、不补计）。

### 10.16 M1 代码合并与阶段归档（2026-12-28）

本节记录真机验证完成后的代码集成与仓库收尾；不改变第 10.15 节已批准的 M1 范围和技术结论。

- **正式实现 PR**：[#6 — M1: separate foreground history and installed apps pages](https://github.com/junctioner/TimeWise/pull/6)，已于 2026-12-28 通过 Squash Merge 合并至 `main`。
- **合并提交**：`e677d582ee1c904f85656cee13f552d3bfb25116`。
- **实现内容**：前台应用识别历史与已安装应用分为独立页面；历史按时间倒序展示；历史记录显示时间、应用名称、包名和事件类型。
- **验证状态**：PR #6 的 JVM 单元测试 CI 通过（Run #40）；用户确认本地 APK 构建、安装及华为 Android 10（API 29）真机验收通过。
- **CI 安全约束**：GitHub Actions 仅运行 `:app:testDebugUnitTest`；未执行云端 APK 构建，也未上传 APK Artifact。后续仍遵守“APK 默认仅本地构建，云端构建须用户明确授权”的约束。
- **旧候选 PR**：[#5](https://github.com/junctioner/TimeWise/pull/5) 已关闭且未合并；其分支保留作为历史参考，不作为后续开发基线。
- **阶段状态**：M1 在第 10.15 节批准调整后的范围内完成并归档。此归档仅确认 M1 交付与验收状态，不代表 M2 已启动或获得授权。

后续如启动 M2，必须先取得用户明确批准，并依据 `AGENTS.md` 处理已列出的 M2 前置风险；不得将本节的 M1 通过结论外推至未实测平台或场景。
