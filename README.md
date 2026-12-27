# TimeWise / 专注时光

Android 个人自我管理应用，帮助用户管理指定应用的每日使用时间。

## 产品文档

- [V1.0 产品需求规格（PRD）](docs/PRD-V1.0.md)

## 当前基线

- Android 原生：Kotlin + Jetpack Compose
- 最低版本：Android 8.0（API 26）
- 本地优先：Room + DataStore
- 不依赖账号、云端同步或网络服务
- 每日限额修改及新增受控应用均次日生效
- 每个受控应用每天最多延长 2 次，每次 5 分钟或 10 分钟
- 连续使用提醒不纳入 V1.0

详细需求以 [V1.0 PRD](docs/PRD-V1.0.md) 为准。未经用户明确确认，不得擅自改变冻结需求。
