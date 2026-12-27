# TimeWise V1.0 — 技术可行性核查与 M1 验证计划

> 状态：桌面资料核查完成；设备实测尚未完成。
> 范围：只核查 PRD 已确认的核心能力，不构成需求变更。
> 仓库当前状态：截至本次核查，main 分支仅包含 README、AGENTS.md 与 PRD 文档，尚无 Android 源码，因此不能声称已构建或设备验证。

## 1. 初步结论

**结论：V1.0 核心方向有条件可行；M1 前台应用识别验证可先行。**

关键条件：
- AccessibilityService 可以接收窗口/界面状态事件，并从事件中读取来源包名；但不同应用、系统界面和厂商设备的事件覆盖与时序必须实测。
- UsageStatsManager 可查询使用事件和统计，但需要用户授予“使用情况访问”特殊访问权限；数据是系统记录，不应作为秒级实时计时主时钟。
- Android 11+ 默认过滤可见应用包；读取完整已安装应用列表需要合理声明包可见性。QUERY_ALL_PACKAGES 有隐私和 Google Play 审核约束，不应未经评估直接加入。
- Foreground Service 并非可随意从后台启动。Android 12+ 对后台启动有严格限制；Android 14+ 对服务类型及对应权限有要求。不能先假定必须使用它，也不能在没有合规服务类型的情况下强行加入。
- 普通第三方应用不能保证在所有设备上永久运行，也不能保证绝对阻止其他应用。产品必须如实呈现监控中断。

## 2. 可行性矩阵

| 需求点 | 初步实现路径 | 权限/条件 | 主要风险与限制 | 结论 | 验证方法 |
|---|---|---|---|---|---|
| Android 8.0+ 原生应用 | Kotlin + Compose | 正常应用安装 | 需按目标 SDK 处理各 Android 版本行为差异 | 可行 | 建立空项目，API 26 编译并在设备安装 |
| 已安装应用列表 | PackageManager 查询 launcher activities / installed packages | Android 11+ 包可见性声明；若要查询所有应用，评估 QUERY_ALL_PACKAGES 与发布政策 | Android 11+ 默认过滤应用；完整列表权限可能受应用商店政策审查 | 有条件可行 | API 26、30+ 对比查询结果；检查缺失应用 |
| 前台应用识别 | AccessibilityService 监听窗口状态/窗口变化事件，读取 event.packageName | 用户在系统设置中手动启用无障碍服务 | 事件不保证覆盖所有应用和所有设备；多窗口、系统弹窗、输入法、启动器等需定义处理 | 有条件可行，M1 首要验证项 | 逐一切换目标应用、桌面、系统设置、通知栏、输入法、弹窗并记录事件 |
| 锁屏/息屏识别 | 结合屏幕交互/锁屏事件、服务回调及可用系统信号 | 无额外敏感权限的方案优先 | 锁屏状态与前台窗口事件可能存在竞态；必须采用保守暂停策略 | 有条件可行 | 锁屏、息屏、亮屏、解锁重复测试；未知状态不计时 |
| UsageStats 辅助校验 | UsageStatsManager.queryEvents / queryUsageStats | 用户授予 Usage Access；PACKAGE_USAGE_STATS 为特殊访问，不是普通运行时弹窗权限 | 事件记录可能延迟/不完整；系统保留窗口有限；不适合作为实时秒级主时钟 | 可行，定位为辅助 | 比对无障碍事件日志与 UsageEvents 查询结果 |
| 有效前台计时 | M1 识别事件驱动状态机；M2 使用 elapsedRealtime 等单调时钟累计确认区间 | 依赖识别状态可靠 | 事件丢失、进程死亡、系统时间调整、跨日边界 | 有条件可行 | 前后台切换、息屏、重启、进程回收、时间调整测试 |
| 后台持续监控 | 优先验证 AccessibilityService 自身生命周期；仅在证明确有必要后评估 Foreground Service | Android 版本相关；Android 12+ 后台启动限制，Android 14+ 类型/权限要求 | 不应把前台服务视为绕过系统限制的手段；厂商电池管理可能终止进程 | 有条件可行 | 屏幕关闭、长时间待机、后台限制、重启及厂商设备实测 |
| 达到限额提醒/普通限制 | 在已确认目标应用前台时触发应用内提示/限制界面 | 依赖可靠前台识别与合法界面呈现方式 | 后台启动 Activity 受系统限制；不能保证覆盖所有系统场景 | 有条件可行，M3 再验证 | 达限额时在目标应用前台触发；检查系统版本差异 |
| 本地数据保存 | Room + DataStore | 无特殊权限 | 进程异常时事务一致性、迁移 | 可行 | 单元测试、重启后恢复测试 |
| 每日重置/次日生效规则 | 本地日期周期与待生效规则；单调时钟用于区间时长，墙上时钟用于日历边界 | 本地时区/时间变更监听与恢复逻辑 | 时区切换、用户改时间、跨日会话 | 可行但需严谨实现 | 模拟跨日、重置时间修改、时区与系统时间变化 |
| 5/10 分钟临时延长 | 本地授权记录 + 当前目标应用有效前台时长扣减 | 无新增权限 | 必须与有效前台计时状态机共享同一计时口径 | 可行 | 切换应用/锁屏暂停，恢复后继续；每日次数边界测试 |
| 统计报告 | 基于本地会话聚合 | 无新增权限 | 统计口径依赖会话数据可信 | 可行 | 与原始会话逐项核对 |

## 3. 关键技术判断

### 3.1 AccessibilityService 是 M1 的主验证方向

Android 官方文档说明无障碍服务可接收界面/窗口事件；AccessibilityEvent 提供 packageName 等事件信息。窗口状态事件可作为前台变化的线索，但并不等同于 Android 为所有应用提供了一个绝对可靠的“当前前台应用”API。

因此：
- M1 只记录事件类型、来源包名、事件时间和服务状态。
- 不读取 event.text、节点文本或其他应用内容。
- 对无法判定的系统窗口、空包名或事件冲突，记录为 UNKNOWN，不猜测归属。
- 必须在真实设备上覆盖常见应用、桌面、系统界面和锁屏流程。

参考：
- https://developer.android.com/guide/topics/ui/accessibility/views/service
- https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent

### 3.2 UsageStatsManager 只作辅助

官方 API 的 queryEvents 从 API 21 起可用，但需要 Usage Access；系统事件记录不是面向实时逐秒计时的高频回调机制。它适合用于辅助核对或在服务恢复后检查有限范围内的系统记录，不可用来补算无法确认的时间。

参考：
- https://developer.android.com/reference/android/app/usage/UsageStatsManager

### 3.3 已安装应用列表需要控制包可见性范围

Android 11（API 30）起，应用查询其他已安装应用时会受到 package visibility 过滤。应先用最小化的查询声明验证产品所需应用是否能完整列出；只有确实无法满足核心场景时，才评估 QUERY_ALL_PACKAGES，并单独评估发布渠道政策。不要默认申请全量可见权限。

参考：
- https://developer.android.com/training/package-visibility
- https://developer.android.com/training/package-visibility/declaring

### 3.4 暂不决定引入 Foreground Service

PRD 当前写有 Foreground Service 作为可能的监控承载方式，但这不是未经验证就必须实现的前提。Android 12+ 限制后台启动前台服务；Android 14+ 要求声明适当服务类型及权限。若没有适配本产品用途的合法服务类型或必要性证据，不应为“看起来更稳定”而强行引入。

先验证 AccessibilityService 在目标设备上的实际生命周期与稳定性，再决定是否需要补充前台服务；如需调整 PRD 技术表述，先向用户说明并取得确认。

参考：
- https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- https://developer.android.com/develop/background-work/services/fgs/service-types
- https://developer.android.com/about/versions/14/changes/fgs-types-required

## 4. M1 最小验证范围

只实现以下内容：
1. Kotlin + Compose 最小可构建工程。
2. 已安装应用列表读取和简单展示。
3. AccessibilityService 配置与启用状态展示。
4. 监听窗口状态变化并记录来源 packageName。
5. 展示实时识别结果和有限事件日志。
6. 识别未知/系统状态并安全降级，不累计、不猜测。
7. 基础诊断信息：Android 版本、服务连接状态、权限状态。

明确不做：
- 每日限额和超时拦截。
- 使用统计报表。
- 临时延长授权。
- 复杂首页、主题、美化和动画。
- 云同步、账号、网络服务。
- 未经批准的额外权限或后台常驻方案。

## 5. M1 设备验证清单

每项至少重复 10 次，记录原始事件与预期结果；不能只凭 UI 看起来正常判定通过。

| 场景 | 预期 |
|---|---|
| 启动受控候选应用 A | 事件日志能识别 A 的包名 |
| A 切换到应用 B | 记录 B，A 的前台区间结束 |
| B 返回桌面 | 识别为桌面/非目标状态或 UNKNOWN，不归属给 B |
| 打开系统设置 | 不错误归属给上一个应用 |
| 展开通知栏/快捷设置 | 不错误归属给之前的应用 |
| 打开输入法并输入 | 不把输入法错误识别为被管理应用使用 |
| 弹出系统权限对话框 | 状态可解释；无法确定时为 UNKNOWN |
| 锁屏/息屏 | 停止有效计时依据；不能把锁屏时间计入应用 |
| 亮屏/解锁 | 重新确认前台后才恢复 |
| 无障碍服务关闭/被停止 | 明确显示监控不可用，不显示正常 |
| 设备重启 | 服务状态重新检查；确认前不补计时 |
| 长时间后台待机 | 记录服务是否存活及事件是否丢失，不预设通过 |

### M1 通过条件

- 构建成功并可安装。
- 应用列表结果与设备实际情况经核对，任何可见性缺失均有记录。
- 对测试场景中的前台切换，识别结果可重复、可解释。
- 服务关闭、权限缺失和 UNKNOWN 状态均能被正确展示。
- 未确认的时间绝不被错误归属。
- Android 8.0（API 26）至少完成编译与基础运行验证；更高版本设备需按实际设备矩阵逐步验证。
- 所有尚未实测的设备兼容性标记为“待验证”。

## 6. 当前阻塞与需要的实测设备

仓库当前没有 Android 工程代码，无法直接构建或运行 M1。

开始 M1 设备验证前，需要明确实际测试设备的 Android 版本与型号。若沿用此前测试过的 Android 10 设备，可先以该设备作为首个验证目标；这不代表已验证 Android 8.0+ 全部设备。

## 7. 官方参考资料

- Accessibility service：https://developer.android.com/guide/topics/ui/accessibility/views/service
- AccessibilityEvent：https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent
- UsageStatsManager：https://developer.android.com/reference/android/app/usage/UsageStatsManager
- Package visibility：https://developer.android.com/training/package-visibility
- Declare package visibility：https://developer.android.com/training/package-visibility/declaring
- Foreground service background-start restrictions：https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Foreground service types：https://developer.android.com/develop/background-work/services/fgs/service-types
- Android 14 foreground service type requirements：https://developer.android.com/about/versions/14/changes/fgs-types-required
