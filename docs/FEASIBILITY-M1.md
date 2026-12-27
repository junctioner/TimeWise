# TimeWise V1.0 — 技术可行性核查与 M1 验证计划

> 状态：桌面资料核查完成；UsageStatsManager 设备实测尚未完成。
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

每项至少重复 10 次并记录设备型号、Android 版本、授权状态和事件时间：
- 首次授权与撤销授权。
- 在两个普通应用间反复切换，核对包名和切换顺序。
- 返回桌面、打开系统设置、展开通知栏和快捷设置。
- 输入法显示、系统权限弹窗。
- 锁屏、息屏、亮屏、解锁。
- 分屏、多窗口及画中画（若设备支持）。
- 长时间后台待机、进程回收后重新打开探针。
- API 26-28 与 API 29+ 事件类型差异。

**通过条件：**事件顺序和状态边界可重复解释；无授权或无法确认时明确 UNKNOWN；锁屏/息屏不保留旧应用作为前台；不将未知区间归属给应用。构建成功不等于设备实测通过。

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
