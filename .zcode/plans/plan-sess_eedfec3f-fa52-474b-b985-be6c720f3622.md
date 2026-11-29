DIY 改版四组（全部实现，按 A→B→C→D 顺序提交，编译验证一律走 workflow）：

## A. 实例高级设置 —— 自定义 JVM 参数 + nogui 开关（DIY 核心件）

现状：启动命令由 `DefaultServerManager.javaArgs/forgeArgs` 硬编码（只有内存和固定 flags），唯一用户参数入口是 Forge 的 user_jvm_args.txt。

- `ServerInstance` / `StoredInstance` 增加 `extraJvmArgs: String = ""`（InstanceStore 的 StoredInstance 带默认值，旧 JSON 兼容）；新增 `@Synchronized setExtraJvmArgs(id, s)`（跟随 setMemory 模式）
- `DefaultServerManager.javaArgs` 与 `forgeArgs`：在固定 flags 之后、`-jar`/@args 之前追加 `extraJvmArgs.trim().split(白空白)`（空串不加）；EULA 探测阶段同样带上
- UI：InstanceDetailScreen 新增「高级设置」卡片 —— 多行输入框（占位 `-XX:+UseG1GC -Dlog4j…`，空格分隔）+「无图形界面 nogui」开关（nogui 已持久化但从未暴露）+ 保存按钮；保存后往控制台发系统行提示"重启后生效"
- 校验：拒绝换行；按空白切分

## B. 控制台 DIY 包

- **快捷命令按钮**：SettingsPrefs 新增 `consoleQuickCommands`（JSON 数组，≤12 条、每条 ≤200 字符、去空白）。ConsoleScreen 输入框上方加横向滚动 chip 行：点 chip = sendCommand（沿用 Running 守卫）；「＋」打开编辑对话框（列表 + 增删 + 文本框）；chip 长按删除
- **字体大小**：新 pref `consoleFontSp`（10..20，默认 12），动作行加「Aa」按钮弹 SliderDialog（复制 SettingsScreen 的 SliderDialog 样式），log 行 `fontSize = sp`
- **时间戳开关**：新 pref `consoleTimestamps`（默认关）；开时每行前缀 `[HH:mm:ss] `（buildAnnotatedString，时间戳用暗色 span；数据源 ConsoleLine.timestamp 已存在未使用）
- **日志过滤 + 搜索**：动作行下加一行 —— 级别 FilterChips（全部/信息/警告/错误，单选）+ 搜索图标展开文本框；在 consoleLines 与 LazyColumn 之间派生 `shown = lines.filter(type匹配 && contains(query, ignoreCase))`；跟随/回到底部逻辑改用过滤后列表

## C. 实例置顶

- `ServerInstance`/`StoredInstance` 增加 `pinned: Boolean = false`；`InstanceStore.setPinned(id, pinned)`
- ServerScreen：列表排序 = 置顶优先、组内保持原顺序；InstanceRow 的 ⋮ 菜单加「置顶/取消置顶」，置顶实例行尾显示图钉图标

## D. 停服自动备份

- `ServerInstance`/`StoredInstance` 增加 `autoBackup: Boolean = false`；InstanceDetailScreen「世界」卡加开关 + 说明"保留最近 5 份"
- 触发：DefaultServerManager 退出处理中（状态离开 Running 收尾处）若 instance.autoBackup，用 appScope 异步执行 BackupManager.backup；文件名加 `auto_` 前缀与手动备份区分；备份后清理同实例 `auto_*` 只留最近 5 份
- 不引入调度器（不加 WorkManager 依赖）：停服时机即世界已保存的最安全时机，够用

## 收尾

- 测试：AiCommandPolicyTest 同款新增 —— extraJvmArgs 切分纯函数、selectUpdate 不动、备份命名 `auto_` 前缀与保留清理
- 全程 workflow 编译验证，最后 CI 绿 + arm64 出包

不做的（说明）：底栏自定义（4 个 tab 固定足够）、全局字体缩放（与系统 fontScale 冲突风险）、env 环境变量（LinuxEnvironment 已支持 transport，但 UI/转义复杂度高收益低，后续有需要再加）、LLM 历史压缩（历史已有条数上限）。