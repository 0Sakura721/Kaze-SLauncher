# Kaze SLauncher 代码审查报告

> **状态（2026-09-11 更新）：已修复、已合并、已发布 v0.2.0**
>
> - 修复合并进 main：PR #1 → squash 提交 `525cbdd9`；版本提升提交 `fec4101`
> - **v0.2.0 已正式发布**：https://github.com/0Sakura721/Kaze-SLauncher/releases/tag/v0.2.0
>   （三个架构的已签名 APK；旧版 ≤ v0.1.2 用户**必须先卸载**再安装）
> - 已验证：`testArm64DebugUnitTest assembleArm64Debug assembleArm64Release` 全部通过，
>   **25 个单测 0 失败**；三个包均通过 `apksigner verify` 且 `aapt2 dump badging` 确认为
>   `versionName=0.2.0 / versionCode=4`；arm64 release 的 dex 由 16.75 MB 降至 1.24 MB
>
> 新发布密钥在仓库之外：`D:\dsh\keys\kaze-release.jks`，
> 证书 `CN=Kaze SLauncher, O=Kaze, C=CN`，
> SHA-256 `bcf85aa6093a640caeddd0a943342b891d68886dc7b1b905bd6c2f67d8725f1f`。
>
> **仍未做**：真机运行验证（R8 与全部改动只过编译 + Lint + 单测，未在设备上跑过）；
> Forge/NeoForge 的 `--installServer` 实现（本次只把误导性报错改为确切原因，见 P1-9）。

**审查对象**：`0Sakura721/Kaze-SLauncher` @ `main`（本地快照，`versionName 0.1.2` / `versionCode 3`）
**发布产物**：`v0.1.2` arm64-v8a APK（实测 48.7 MB，SHA256 与 GitHub 报告值一致）
**审查范围**：70 个 Kotlin/Java 文件、15,253 行；另有构建配置、Manifest、资源
**审查方式**：静态阅读 + 对发布产物做字节级实测验证（**未执行构建**：本机无 JDK/Android SDK）
**免责**：标注「需真机验证」的条目是静态推断，未在设备上复现

---

## 一、结论摘要

| 优先级 | 问题 | 影响 |
|---|---|---|
| 🔴 P0 | 发布 APK 用**仓库内公开的 debug.keystore** 签名 | 任何人可伪造被系统认可的"更新包" |
| 🔴 P0 | 更新下载**零完整性校验** + 经 **12 个第三方代理镜像** | 与上一条构成完整攻击链 |
| 🔴 P0 | shell 命令拼接转义不完整 | 含 `(`、`'`、`&` 的文件名导致启动失败；理论可注入 |
| 🔴 P0 | 清空备份会删掉**所有实例**的备份；`list()` 前缀串台 | 用户点一下即永久丢失全部存档备份 |
| 🟠 P1 | **Forge / NeoForge 实例永远无法启动**（缺 `--installServer`） | 宣称支持的功能实际不可用 |
| 🟠 P1 | 服务端进程可能**停不掉**；遗留协程会误杀新进程 | 孤儿进程占端口，UI 显示已停止 |
| 🟠 P1 | 服务端 jar / proot 落在共享外部存储且无校验 | 第三方应用可替换后借本应用 UID 执行 |
| 🟠 P1 | 核心 jar 下载未传 `validate`，且丢弃清单里的 sha1 | 镜像 HTML 错误页被当 jar 入库 |
| 🟠 P1 | release 未开 R8，且打包了**整套 Material 图标**（实际只用 28 个） | 白白多出约 10–15 MB |
| 🟠 P1 | **零测试、零 CI**，发布靠手工 | 回归成本高，release 签名问题正是由此漏出 |
| 🟠 P1 | `setup()` 的 900 秒超时分支**不可达** | 卡住时用户干等 15 分钟后静默返回 |
| 🟠 P1 | 4000 行 `ui/theme/blur/**` 为死代码；`haze` 为死依赖 | 维护负担 + 误导后续开发 |
| 🟠 P1 | 切实例丢控制台历史；`tryEmit` 静默丢行；清单请求无超时会永久挂起 | 排障体验受损 |

**一句话总结**：底层工程经验明显高于同类个人项目（proot 在 Android 上的适配、FGS 合规、断点续传、proot 卡死坑的注释），但**发布与供应链环节几乎没有设防**，另有两条会**直接损坏用户数据/让宣称功能不可用**的缺陷（备份误删、Forge/NeoForge 起不来），以及两处「整包贴进来但从未接线」的大体积技术债。

---

## 二、🔴 P0 — 建议立即处理

### P0-1 发布包由仓库内公开的 debug 密钥签名

**这是本次审查最严重的发现，且已实测确认。**

证据链（全部由我一手验证）：

1. `app/build.gradle.kts:50-57` — 仓库内提交了 `debug.keystore`，口令硬编码 `storePassword = "android"` / `keyPassword = "android"`。
2. `app/build.gradle.kts:41-44` — **`release` 构建类型没有配置任何 `signingConfig`**（其产物是 unsigned，无法安装）。
3. 实测：下载官方发布的 `Kaze-SLauncher-v0.1.2-arm64-v8a.apk`，用 `debug.keystore`（口令 `android`）导出证书，再在 APK 字节流中搜索该证书 DER：

   ```
   debug.keystore 证书: CN=Android Debug, O=Android, C=US
                        SHA256=d8317c00531ae073bfd92b83ef53327bff56200225eb577796c2ce2940ca4bb0
   比对结果: MATCH at byte offset 51016617  →  发布包由仓库内该密钥签名
   ```
4. 实测（**2026-09-11 更正**）：三个发布包与作者本地 `app/build/outputs/apk/*/debug/` 下的
   `app-*-debug.apk` **字节级完全一致**（SHA-256 与 GitHub 报告的 digest 相同），
   且 `aapt2 dump badging` 报出 **`application-debuggable`** → 发布的就是 **`assembleDebug`
   的产物直接改名**：**debug 构建 + debug 密钥签名**。
   此前本报告写的「不含 debuggable 属性 → 是 release 构建」是**错误判断**——当时的做法是在
   APK 原始字节里搜 `debuggable` 字符串，但 `AndroidManifest.xml` 在 APK 内是 deflate
   **压缩**存储的，明文搜索不可能命中，故"搜不到"不构成任何证据。
   `debuggable=true` 意味着任何能连 adb 的人都可以附加调试器、用 `run-as com.kaze.newage`
   读写应用私有数据并在运行时注入代码——这是比签名问题更直接的一层风险。

**为什么有害**：Android 用签名作为应用身份。签名密钥公开 ⇒ 任何人都能构建一个同包名、同签名、versionCode 更高的 APK，系统安装器会将其视为**合法升级**并覆盖安装。由于本应用持有 `MANAGE_EXTERNAL_STORAGE`（全盘读写）、`REQUEST_INSTALL_PACKAGES`、`INTERNET` 与前台服务，这等于把用户设备完全交出去。目前下载量仅 13 次（用户少）**正是轮换密钥的最佳时机**。

**建议**：
1. 立即生成正式发布密钥（`keytool -genkeypair`，RSA 4096 / 有效期 25 年以上），**绝不入库**（`.gitignore` 目前有 `!release-keystore.jks` 白名单，反而会放行误提交，建议删除该行）。
2. 在 `app/build.gradle.kts` 为 `release` 配置 `signingConfig`，密钥口令从环境变量 / `local.properties` / CI Secret 读取：

```kotlin
signingConfigs {
    create("release") {
        storeFile = file(System.getenv("KAZE_KEYSTORE") ?: "release-keystore.jks")
        storePassword = System.getenv("KAZE_STORE_PASS")
        keyAlias = System.getenv("KAZE_KEY_ALIAS")
        keyPassword = System.getenv("KAZE_KEY_PASS")
    }
}
buildTypes { release { signingConfig = signingConfigs.getByName("release"); ... } }
```
3. 轮换后务必在 Release 说明中告知：**老用户需先卸载再安装**（同包名不同签名无法覆盖安装）。
4. `debug.keystore` 留在仓库本身是常规做法，可保留；但要在 README 明确「正式包绝不用它签名」。

---

### P0-2 更新链路零校验，且经 12 个第三方代理镜像

**与 P0-1 组合成完整攻击链**，这是本报告最需要立刻修的一处。

- `core/update/UpdateInstaller.kt:35,45,55-60` — 校验条件仅两条：**文件长度 > 1 MB** 且 **前 4 字节是 `PK\x03\x04`**。没有 SHA256、没有包名一致性、没有签名比对、没有 versionCode 单调性检查。
- `core/update/UpdateChecker.kt:23-37,109-110` — `sources()` 返回「官方原链 + **12 个第三方 GitHub 代理**」（`github.moeyy.xyz`、`mirror.ghproxy.com`、`hub.gitmirror.com`、`github.boki.moe`、`github.ednovas.xyz`、`github.limoruirui.com`、`github.abskoop.workers.dev`、`github.tbedu.top`、`gh.llkk.cc`、`gh.nxnow.top`、`ghproxy.monkeyray.net`、`gitproxy.mrhjx.cn`、`gh.zwy.one`），交给 `Downloader` **按测速择优**——即正常用户很可能就是从某个不受控的第三方镜像拿到的更新包。
- `AndroidManifest.xml:9` — `REQUEST_INSTALL_PACKAGES` 已声明。

**攻击路径**：任一镜像被投毒/被劫持 → 下发一个用公开 debug 密钥签名、versionCode 更高的 APK → 应用只验 PK 魔数 → 交系统安装器 → 因签名匹配成功覆盖安装 → 任意代码执行。

**好消息**：**GitHub Releases API 已为每个 asset 返回 SHA256**，实测该仓库响应确实包含，且与我下载文件的实测哈希一致：

```
API:  "digest":"sha256:d3457a1f8c0d85c1bfbdd4518a5851a580d0e8f3ff6c91e14a2fa8325294ed38"
实测: d3457a1f8c0d85c1bfbdd4518a5851a580d0e8f3ff6c91e14a2fa8325294ed38   ✅ 一致
```

**建议**：
1. `UpdateChecker` 解析 `assets[].digest`，把期望哈希传进 `download()`；`validate` 里比对 `Get-FileHash` 等价物（`MessageDigest SHA-256`），不符即删包换源。
2. 安装前做**三重校验**（成本极低，收益极高）：

```kotlin
val pi = pm.getPackageArchiveInfo(f.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return false
val cur = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
if (pi.packageName != packageName) return false
if (pi.longVersionCode <= cur.longVersionCode) return false        // 防降级
if (pi.signingInfo?.apkContentsSigners?.toList() != cur.signingInfo?.apkContentsSigners?.toList()) return false
```
3. 镜像降级为「哈希校验通过才可用」，或干脆只保留官方源 + 1–2 个可信镜像。
4. 同一问题也存在于 `ProotEnvironment.kt:136`：下载 `proot.tar.gz` 用默认 `validate = { true }`，零校验即解压并**执行**，应一并加哈希。
5. `UpdateInstaller.kt:63-71` 的 `install()` 吞掉所有异常只返回 `false`，调用方（`AppRoot.kt:147-149`）还忽略返回值；也未检查 `canRequestPackageInstalls()` → 用户点了没反应也无提示。建议 false 时引导 `ACTION_MANAGE_UNKNOWN_APP_SOURCES`。
6. `UpdateInstaller.kt:30` 把远端 `tag` 直接拼进文件名（GitHub 允许 tag 含 `/`）→ 建议净化或改用哈希命名。

---

### P0-3 shell 命令拼接转义不完整

`core/env/ProotEnvironment.kt:598-603`：

```kotlin
val wrapped = buildList {
    add("/bin/sh"); add("-c")
    val cd = if (workDir != null && workDir.exists()) "cd '/mnt' && " else ""
    add(cd + command.joinToString(" ") { if (it.contains(' ')) "'$it'" else it })   // ← 602 行
}
```

**已一手核实**：仅对「含空格」的参数加单引号，`'` `"` `$` `` ` `` `;` `&` `|` `(` `)` `\` `*` 全部裸露，而整串最终交给 `/bin/sh -c` 解释。

**触发面**（比想象中宽）：服务端 jar 名取自「实例目录下第一个 `.jar`」（`ServerInstance.kt:60-63`），而实例名 sanitize（`InstanceStore.kt:189`）不过滤这些字符。因此这些**完全正常的用户操作**都会坏：

- `Paper 1.21.jar` → 加引号后侥幸能跑
- `server(1).jar`、`server&backup.jar`、`我的服务端'正式版'.jar` → sh 语法错误，服务端**秒退且无明确提示**
- `x'; rm -rf /mnt; '.jar` → 逃逸引号，以应用身份在 guest 内执行任意命令

**关于严重性的诚实评估**：单纯从"提权"角度，服务端 jar 本身就是以同一 UID 运行的不可信代码，注入带来的**额外**权限有限；但**功能正确性影响很大**（带括号/引号/`&`/中文引号的文件名会让服务端起不来），且这属于必修的卫生问题。

**建议**（一行修复）：

```kotlin
add(cd + command.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" })
```
更彻底的做法是避免 `sh -c`，改用 `args` 直接传参由 proot 执行。

---

### P0-4 清空备份会删掉**所有实例**的备份

**这是一条可被用户无意触发的数据丢失路径，建议与 P0-1/2/3 一起修。**

- `BackupManager.kt:28-29` — `backupsRoot(instance) = File(instance.dir.parentFile, "backups")`，即备份目录是**所有实例共用的** `<instancesRoot>/backups`，而不是每实例一个。
- `BackupManager.kt:129-130` — `deleteAllBackups(instance) = runCatching { backupsRoot(instance).deleteRecursively() }` → 在某一个实例上点「清空备份」，**会把其它所有实例的备份一起删光**。
- `AppViewModel.kt:342` — 该操作确实接到了 UI（`runCatching { BackupManager.deleteAllBackups(instance) }`），且外面又套了一层 `runCatching` 吞异常 → 删失败也不报。
- `BackupManager.kt:41-44` — `list()` 用 `f.name.startsWith(instance.name)` 过滤同目录文件，因为备份名是 `${instance.name}_$stamp.zip`，所以**前缀相同的兄弟实例会互相串台**：名为 `survival` 的实例会列出 `survival2_2026xxxx.zip`，用户恢复备份时可能把**另一个实例的存档**恢复到当前实例上。

**建议**：
1. 备份目录改为每实例独立：`File(instance.dir.parentFile, "backups/${instance.id}")`（用不可变的 `id` 而非可改名的 `name` 做目录名）。
2. 若要保持现有布局，则 `list()` 改用完整前缀 `"${instance.name}_"`，并**同时**校验 zip 内的实例标识。
3. `deleteAllBackups` 只允许删除 `list(instance)` 返回的那些文件，绝不 `deleteRecursively()` 共享目录；删除前把待删文件列表交给 UI 二次确认。
4. 备份文件名建议加入实例 `id`（或目录名与展示名解耦），避免重名/改名后彻底对不上。

---

## 三、🟠 P1 — 应尽快处理

### P1-4 可执行文件落在共享外部存储，且无完整性绑定

- `InstanceStore.kt:66,87-95,146-152` — 实例目录默认 `/sdcard/Android/data/com.kaze.newage/files/instances`，用户还可改到任意共享目录；启动时取目录内**第一个 `.jar`** 执行。
- `NewAgeApp.kt:33-40` — `envExternal` 开关还会把 **proot 运行时与 rootfs** 一并放到外部存储。
- 配合 `MANAGE_EXTERNAL_STORAGE`（`AndroidManifest.xml:16`），任何同类应用、adb、MTP 都能替换这些文件。

**结论（务实版）**：本应用自身持有全盘权限，风险主要来自「用户从电脑/文件管理器换来一个 jar，启动后即以本应用 UID 执行」——这与 Minecraft 服务端的工作方式天然一致，**不建议为此阉割功能**；但至少应：默认环境与 jar 放 `filesDir`，放外部时记录首次运行时的 SHA256，变更后提示「服务端 jar 已变更，确认继续？」。同时 `MANAGE_EXTERNAL_STORAGE` 是 Google Play 政策红线，若将来要上架需改 SAF。

### P1-5 release 未开 R8 + 整套 Material 图标入库

`app/build.gradle.kts:41-43` → `isMinifyEnabled = false`（`proguard-rules.pro` 只有一行注释，等于没配）。

实测发布包构成（arm64-v8a）：

```
assets (rootfs+proot)  压缩 29.95 MB   ← 必要，属于产品本身
classes*.dex (13 个)   压缩 16.6 MB / 解压 57.1 MB   ← 其中 classes.dex 单文件解压 42.4 MB
lib                     压缩  1.15 MB
res + arsc + 其它       压缩  0.71 MB
```

`classes.dex` 中出现 **56,970 次** `material/icons/` 引用；抽查确认本应用绝不可能使用的图标全部在包内：

```
filled/AbcKt: True    filled/WineBarKt: True    filled/ZoomOutMapKt: True
outlined/EmojiTransportationKt: True    filled/FestivalKt: True
```

而应用实际只用到 **28 个**图标（Add、Archive、ArrowDownward、ArrowDropDown、Build、Check、CheckCircle、CloudDownload、ContentCopy、Delete、Description、Dns、Edit、ErrorOutline、FileOpen、FolderOpen、Grass、Home、KeyboardArrowDown、MoreVert、PlayArrow、Refresh、Save、Search、Settings、Stop、Terminal…）。

**建议**：
1. 打开 R8（`isMinifyEnabled = true` + `isShrinkResources = true`），kotlinx.serialization 等库自带 consumer rules，通常无需额外配置；务必在真机回归后再发版。
2. 更直接的收益：**移除 `material-icons-extended`**，把用到的 28 个图标改为本地 `ImageVector`（或引入 `material-icons-core`，它已含常用图标）。仅此一项预计省下 10–15 MB dex。
3. 顺带清理死依赖：`libs.versions.toml:12-13,31-32` 声明了 `materialkolor` 与 `android-image-cropper`，但 `app/build.gradle.kts` 与全部源码中**零引用**（动态取色实际由 `Theme.kt:262-268` 的 `dynamicXxxColorScheme` + 自研 `seedColorScheme` 完成）——README 里"materialkolor 动态取色"的说法与实际不符。

### P1-6 零测试、零 CI

- `app/src/` 下**没有** `test/` 与 `androidTest/` 目录（无任何测试文件）。
- 仓库**没有** `.github/` 目录，无任何 CI 配置；发布流程为手工本地构建。

**为什么这条排在 P1**：P0-1（发布包签名错）与 P1-5（未开 R8）本质上都是「没有自动化发版流程」的症状。当前最适合做单测的纯逻辑其实很多且极易测：

- `ServerProperties.load/save/findFreePort`（往返、缺键、端口冲突）
- `ConsoleParser`（`list` 响应 / join / leave 解析）
- `UpdateChecker.isNewer`（`0.1.0` vs `v1.2.3-beta.1` vs `26.2`，含预发布段比较——`UpdateChecker.kt:117-164` 逻辑相当精细，最值得锁住）
- MC 版本 → Java 版本映射
- `TarExtractor` 的路径穿越防护（现成攻击用例可直接当测试）

**建议**：先加 5–8 个纯 JVM 单测（无需设备），再加一个 GitHub Actions：`./gradlew assembleRelease` + 真机/模拟器冒烟。CI 里用 Secret 注入签名密钥（同时解决 P0-1）。

### P1-7 `setup()` 的 900 秒超时分支不可达

`core/env/ProotEnvironment.kt:300-323`（已一手核实）：

```kotlin
val deadline = System.currentTimeMillis() + 900_000
var timedOut = true
while (isSetupRunning.get()) {
    if (System.currentTimeMillis() >= deadline) break
    delay(500)
    timedOut = false          // ← 首次迭代后必然置 false
}
if (timedOut && isSetupRunning.get()) { ... }   // ← 因此永远不成立
```

`timedOut` 只要经过一次 `delay(500)` 就永远是 `false`，而 15 分钟的 deadline 不可能在第一次迭代前到达 → **`:309` 的超时分支是死代码**。真卡住时走 `:320-323`，只显示"等待并发部署完成…"然后**静默返回**，既不置 `ERROR` 也不通知调用方 → 用户界面永远停在"部署中"。

**建议**：改用布尔标志或直接把等待改成 `withTimeoutOrNull(900_000) { ... }`；超时必须置 `ERROR` 并给出可操作提示。

### P1-8 4000 行 `ui/theme/blur/**` 是死代码；`haze` 是死依赖

**已一手核实**：

- 全仓库对 `com.kaze.newage.ui.theme.blur.*` 的引用，包外**仅有** `ui/AppRoot.kt:83-87` 的 5 行 import（`Backdrop`、`blur`、`drawBackdrop`、`layerBackdrop`、`rememberLayerBackdrop`）——而这 5 个符号在 `AppRoot.kt` 中**从未被调用**（该文件真正用到的是 `ui/components/BackdropLayer`、`theme/glassBackdropBlur`、`theme/liquidGlassLensSafe`）。
- 该包 22 个文件、约 4000 行，文件头全部是 `// Copyright 2026, compose-miuix-ui contributors`（整包从 compose-miuix-ui 拷贝而来，Apache-2.0）；`ui/theme/shader/*.kt` 同样带该头。
- `haze 1.6.10`（`app/build.gradle.kts:91`）：全仓库**没有任何一处调用 `hazeSource()`**（只有 `components/AppBackground.kt:21` 的 import 与 `AppRoot.kt:162` 的一句注释），而 `components/BackgroundCard.kt:79` 调用了 `hazeEffect(state = hazeState, ...)` → **模糊源从未注册，玻璃卡片模糊静默失效**，实际生效的是 `LiquidGlassEffect.kt` + `util/StackBlur.java` 那条自研路径。

**建议（二选一，不要停在中间态）**：
- **推荐**：删除整个 `ui/theme/blur/**` 与 `AppRoot.kt:83-87` 的 5 行死 import；移除 `haze` 依赖。若将来要恢复玻璃效果，直接引 `compose-miuix-ui` 的 backdrop 模块或 Haze 的上游依赖，而不是继续维护这 4000 行 fork。
- 或：把 `hazeSource` 真正挂到内容层，让 `hazeEffect` 生效。

注意 `blur/sensor/DeviceTilt.kt` 与 `blur/highlight/TiltLight.kt` 互相依赖（前者唯一调用者在后者），要么整体删、要么整体留。

### P1-9 Forge / NeoForge 实例创建后**永远无法启动**

- `CoreSources.kt:227-228`（Forge）与 `:273-274`（NeoForge）下载的都是 `-installer.jar`。
- 而 `ServerInstance.kt:60-63` 的 `jarFile` **明确排除文件名含 "installer" 的 jar**，然后回退到 `File(dir, "server.jar")` —— 这个文件根本不存在。`InstanceStore.kt:151` 用同样的排除条件做实例识别，因此实例会被判定为「没有服务端核心 jar」。
- 全仓库检索 **没有任何 `--installServer` 调用**。

**为什么必须跑 installer**：Forge / NeoForge 的 `-installer.jar` 不是可直接运行的服务端；必须先 `java -jar forge-xxx-installer.jar --installServer` 生成 `libraries/` 与启动入口，再运行产物。所以「下载 installer → 直接当服务端 jar 启动」这条路必然失败。

**后果**：README 与新建实例页都宣称支持 Forge / NeoForge，但按当前代码创建的这两类实例**一次都起不来**。`jarFile` 里那句刻意写的「排除 installer」说明作者本来打算先跑 installer，只是这一步缺失或回归了。

**建议**：下载 installer 后在 proot 内执行一次 `--installServer`，成功后把生成的启动入口（`libraries/net/minecraftforge/.../unix_args.txt` 或 `run.sh`）记录为实例的启动目标；失败要给出明确错误而非「找不到核心 jar」。**需真机跑通一次完整流程验证**。

### P1-10 服务端进程可能停不掉，且旧协程会误杀刚启动的新进程

`DefaultServerManager.kt:437-459`（已一手核实）：

```kotlin
val proc = slot.process
if (proc == null || !proc.isAlive) {   // ← 部署阶段/首次启动时成立
    finalizeStop(slot); return          // ← 直接收尾返回，连下一行的 manualStop 都没设
}
slot.manualStop = true                  // :447
...
scope.launch { delay(10_000)            // :452 未保存 Job
    if (slot.process?.isAlive == true) slot.process?.destroyForcibly() }   // :454 读的是 slot.process，不是 proc
```

两个独立缺陷：

1. **孤儿进程**：在「正在部署 / 首次启动」阶段（`start()` 的协程仍在跑、进程尚未创建）点「停止」，`proc == null` 分支直接 `finalizeStop(slot)` 并返回——**跳过了 `slot.manualStop = true`**，于是 `start()` 的协程收不到任何取消信号，稍后照常拉起进程。此时 slot 已被移除，再次调用 `stop()` 会走 `:438-441` 立刻标记 Stopped 返回 → **UI 显示已停止，实际有 java 进程在跑且无法从 UI 停止**。另外 `:374-380` 的 eula 探测进程从未存入 `slot.process`，同属不可控进程。
2. **误杀新进程**：10 秒强杀协程捕获的是 `slot` 而非当时的 `proc`，触发时读 `slot.process?.isAlive`。若用户在 10 秒内重新启动实例，`slot.process` 已指向**新进程** → 遗留协程把刚启动的服务端杀掉，且该 Job 无处取消。

**建议**：`start()` 全程检查取消标志（或用 `Job` + `ensureActive()`），`stop()` 在进程未创建时应置该标志并等待 `start()` 收尾，而不是直接 `finalizeStop`；强杀协程捕获 `proc` 局部变量，并在启动新进程前取消上一个 Job。

### P1-11 控制台：切换实例丢历史、高负载静默丢行

`ConsoleStream.kt`：

- `:33-36` `replay = 0` —— 与 `:27` 的类注释「MutableSharedFlow 带 replay，界面重建后能补看最近日志」**直接矛盾**（注释是错的，实际没有 replay）。
- `:47` `_lines.tryEmit(line)`：`extraBufferCapacity = 256`，无订阅者或订阅者跟不上时 `tryEmit` 返回 `false`，而返回值**无人检查** → 该行在实时流里静默丢失。
- `:59` `snapshot()` 是死代码（全仓库仅定义处一处）。
- `AppViewModel.kt:134-138`：切换实例时先 `_consoleLines.value = emptyList()`，随后只订阅实时流 → **切到一个已在运行的实例，控制台历史全空**。

**建议**：切实例时用 `snapshot()` 预填 UI 列表；`replay` 设为合理小值（或改用 `MutableStateFlow<List<ConsoleLine>>`）；`tryEmit` 返回 false 时回退 `emit` 或至少计数告警；顺手修正 `:27` 的注释。

### P1-12 服务端核心 jar 下载无任何校验，且丢弃清单里现成的哈希

- `AppViewModel.kt:388-400` 调用 `Downloader.downloadFromSources` 时**未传 `validate`** → 走默认「恒为 true」→ 镜像返回的 HTML 错误页会被当作 jar 重命名入库。README 所称「假 200 / HTML 已堵住」**只在 rootfs、java、APK 三条路径上成立**。
- `CoreSources.kt:101-103`：Vanilla 清单里本来就带 `downloads.server.sha1`，但**被丢弃**，全链路无哈希校验。
- `CoreSources.kt:290-291`：Spigot 走的是硬编码的第三方站点（getbukkit）而非官方源。

**建议**：`CoreSources` 把清单中的 sha1/sha256 一并返回，下载后比对、不符即删包换源；把 `downloadFromSources` 的 `validate` 默认值改成**必须显式提供**（默认放行是这类漏洞的温床）；Spigot 至少在 UI 上标明来源为第三方镜像。

### P1-13 版本清单请求会永久挂起

`CoreSources.kt:50-70` 的 `httpGet` **没有设置 `connectTimeout` / `readTimeout`**（对比 `Downloader` 是设了的）→ 网络卡住时 `conn.responseCode` 可无限阻塞。由于这是 IO 线程上的同步调用，`versionsJob.cancel()` 也无法中断，用户只能杀掉应用。

**建议**：统一设 `connectTimeout = 15_000` / `readTimeout = 30_000`；更彻底的做法是把重定向跟随与超时逻辑收敛到一处——目前 `CoreSources.httpGet` 与 `Downloader` 各自实现了一遍重定向处理。

---

## 四、🟡 P2 — 体验与健壮性

### 数据安全

- **非原子写 + 静默吞异常 → 配置可能全丢**（`InstanceStore.kt:177-187`）：`storeFile.writeText` 直写目标文件（而 `ServerProperties.save` 反而做了 tmp+rename，标准不统一）；`load()` 的 `catch (_: Exception) { emptyList() }`（`:127`）在文件损坏时把整表判空，仅靠 `:146-152` 的目录扫描恢复 id/name/mcVersion，**memoryMb / autoRestart / javaMajor 全部丢失**。建议 `AtomicFile` 或 tmp+rename，失败保留旧文件并 `Log.w`。
- **反序列化对缺字段不健壮**（`InstanceStore.kt:14-26`）：`StoredInstance` 字段无默认值，`ignoreUnknownKeys` 只解决"多字段"；旧版本存档少任一字段即 `MissingFieldException` → 走进上面的丢数据路径。建议全字段给默认值 + 加 `schemaVersion` 显式迁移。
- **`eula.txt` 处理器会覆盖原文件、丢注释**（`EulaHandler.kt:26-35`）：`accept()` 直接 `writeText` 重写，用户原有的注释与格式丢失。`flipToTrue()`（`:38-48`）保留了格式，建议统一走它。
- **`server.properties` 保存会丢弃全部注释**（`ServerProperties.kt:34-64`）：`load()` 跳过注释、`save()` 重新生成两行表头 → 用户手写的注释每次保存都被抹掉。文件头注释已声明"手动编辑会被覆盖"，属于半有意设计，但与 `:8` 的文档承诺"保留注释与未知键"不符，建议修正文档或真正保留注释行。

### 并发与生命周期

- **`isReady` 是带副作用的 getter**（`ProotEnvironment.kt:255-270`）：内部调用 `ensureMultiarchLinks()` / `ensureAptCpuTable()`（建软链、写 cpu-table），却被 `launch()` 每次调用；而 `NewAgeApp.kt:33` 的容器初始化在 `Application.onCreate`（**主线程**）上就会触达它 → 冷启动主线程做磁盘遍历，有 ANR 风险。建议把自愈移出 getter，改为显式的 `suspend fun repair()`。
- **`ensureMultiarchLinks` 硬编码 `arm-linux-gnueabihf`**（`ProotEnvironment.kt:222`）：arm64 rootfs 用的是 `aarch64-linux-gnu`，该"自愈"在最主流架构上永远提前 return，属死代码。
- **`InstanceStore` 初始化阻塞主线程**（`InstanceStore.kt:71-81` + `NewAgeApp.kt:46`）：`onCreate` 内同步读 JSON、扫描外部目录并回写；SD 卡或大目录下会拖慢启动。建议移到 IO 协程，StateFlow 先空后填。
- **`START_STICKY` 可能造成僵尸前台服务**（`ServerGuardService.kt:52-61`）：被系统杀死后以 null intent 重启，`onCreate` 无条件前台化并显示"服务端运行中"，但没有任何实例状态重建、也不 `stopSelf()` → 通知长期与事实不符。建议 intent 为 null 时校验实例是否真在跑，否则 `stopSelf()`。
- **后台启动 FGS 的异常被静默吞掉**（`ServerGuardService.kt:86-93`、`DefaultServerManager.kt:516-550`）：Android 12+ 在后台（自动重启路径）会抛 `ForegroundServiceStartNotAllowedException`，被 `catch (_: Exception) {}` 吃掉 → 服务端在**无守护**状态下裸跑。建议分类处理并至少提示用户。
- **`WAKE_LOCK` 声明但从未获取**（`AndroidManifest.xml:10`，实测全仓库无 `newWakeLock`/`acquire`）：FGS 不保证 CPU 保持唤醒，熄屏后服务端子进程可能被挂起。要么在实例运行期 `acquire(PARTIAL_WAKE_LOCK)` 并在停止时 `try/finally` 释放，要么删掉该权限。
- **`removeInstance` 有 20 秒静默轮询**（`AppViewModel.kt:332-338`）：`while (now < deadline) delay(500)` 期间 UI 无任何反馈（`ServerScreen.kt:419` 的删除按钮无 loading），超时后仍执行 `deleteRecursively`，可能留下被占用的残留目录。建议 `withTimeoutOrNull` + 暴露 `deletingIds: StateFlow`，超时则不删并提示。

### 性能

- **控制台每行重建整个列表**（`AppViewModel.kt:138`，已核实原文）：`_consoleLines.value = (_consoleLines.value + line).takeLast(2000)` —— 每来一行就复制一份最多 2000 元素的 List 并替换 StateFlow 值。单次复制的绝对开销不大（2000 个引用），真正的代价是**每行都产生新值使整个控制台订阅者失效**；Paper 启动期可达数十至上百行/秒。`ConsoleStream` 本身已用 `maxLines = 2000` + `removeFirst()` 限界（`:31,46`），所以是"双份记账 + 高频失效"。建议用 `SnapshotStateList` / persistent list，或对 UI 更新做 `sample(100ms)` 合批。
- **每行日志一次 open/write/close**（`DefaultServerManager.kt:115`）：`f.appendText(text + "\n")` 在 `synchronized` 内对每行做一次完整文件打开关闭。建议每实例持有一个 buffered writer。
- **日志轮转失败时静默无上限增长**（`DefaultServerManager.kt:110-114`）：`f.renameTo(old)` 的返回值被忽略，rename 失败（占用/权限）后 `appendText` 继续往超限文件里写，8 MB 上限形同虚设；`catch (_: Exception) {}`（`:117`）还会掩盖所有写入失败。建议检查 rename 结果并加计数上限。
- **日志页在 composition 期同步读 300 KB 文件**（`LogsScreen.kt:83` → `readTail` `:215-224`）：在主线程组合期读文件 + `String(bytes)` 解码，且整份日志塞进**单个 `Text`** 排版（`:96-101`）。建议 `produceState` + `Dispatchers.IO`，并改 `LazyColumn` 按行渲染。
- **1000+ 行单文件的 `SettingsScreen.kt`**：主 `SettingsScreen` 函数约 575 行，塞了 7 个 Composable、6 类职责（外观 / 存储 / 背景图 / Java / 守护电池 / 更新关于）。建议按 `settings/sections/*.kt` 拆分（`AccordionRow`、`ThemeTile`、`ColorPickerDialog` 抽为 components）。`AppViewModel.kt`（497 行）同理，承担了环境部署、Java 装卸、实例多开启停、控制台订阅、SAF 导出、Modrinth 搜索等，建议按用例拆分或引入 UseCase。

### UI / 无障碍 / 适配

- **`collectAsState` 全站无生命周期感知**（`HomeScreen.kt:74-81`、`ConsoleScreen.kt:65/66/109-112`、`ServerScreen.kt:91-93`、`InstanceDetailScreen.kt:76-78/476`、`SettingsScreen.kt:102-103`、`LogsScreen.kt:52`、`AddonsScreen.kt:65-78`、`NewServerScreen.kt:233-235` 等 30+ 处）。实测 `collectAsStateWithLifecycle` **零使用**，且 `app/build.gradle.kts:77-92` **没有引入 `lifecycle-runtime-compose`**（该 API 当前根本不可用）。服务端运行时常驻前台服务，应用退到后台仍在推日志流 → 持续重组耗电。建议加依赖并全局替换。
- **`adjustNothing` 下只有控制台处理了键盘**（`AndroidManifest.xml:31`；全仓库 `imePadding` 仅 `ConsoleScreen.kt:118` 一处）：`InstanceDetailScreen.kt:505`（玩家名）、`AddonsScreen.kt:112`（搜索）、`SettingsScreen.kt:1002`（HEX）、`NewServerScreen.kt:494`（实例名）等输入框在软键盘弹出时会被完全遮挡。建议这些页面根节点补 `.imePadding()`。
- **触控目标小于 48 dp**：`ConsoleScreen.kt:137`（28 dp）、`ServerScreen.kt:363`（32 dp）、`InstanceDetailScreen.kt:345-373`（"恢复/导出"是裸 `Text` + `clickable` + 4 dp padding，约 24–30 dp 高）。建议改 `TextButton` 或补 `minimumInteractiveComponentSize()`。
- **单选语义缺失**：`ServerScreen.kt:285-307` 的服务器卡片用 `Surface(onClick=)` + `RadioButton(onClick=)`，缺 `Modifier.selectable(role = Role.RadioButton)`，TalkBack 读不出"已选中"；`StatusOrb`、状态点等纯 Canvas 绘制无 `contentDescription`。
- **版本号硬编码且与真实值不符**：`SettingsScreen.kt:145` 与 `:654` 都写死 `"v0.1.0"`，而 `app/build.gradle.kts:17` 是 `0.1.2`；同页 `:683` 又用 `PackageManager` 取真实值 → 同页两处自相矛盾。建议统一 `BuildConfig.VERSION_NAME`。
- **全量硬编码中文**：`res/values/strings.xml` 仅 `app_name` 一个字符串；69 个 Kotlin 文件中 **28 个含中文字面量、共 534 行**，Kotlin 代码中 `R.string.` 引用数为 **0**。目前完全无法国际化（英文用户不可用）。建议至少先抽 `AppRoot.kt:95-98`（页签名）、各页标题、`AppViewModel` 的 Toast/错误文案（VM 内应保留 `@StringRes Int`）。
- **背景动画在后台仍消耗**：`StatusOrb.kt:56/87` 无条件 `rememberInfiniteTransition`，`reducedMotion` 只把数值钉住、动画时钟照跑；`Background.kt:75-81` 无限漂移；`HomeScreen.kt:144/151`、`ServerScreen.kt:320/327` 的 `basicMarquee(iterations = Int.MAX_VALUE)` 常驻帧循环。建议静止分支直接跳过动画创建。
- **`rememberSaveable` 缺口**：`NewServerScreen.kt:90`（`coreType`）、`:237-239`（`query/selected`）用 `remember`，转屏后回到阶段①；`SettingsScreen.kt:108`（`openSection`）同理。
- **`selectInstance` 被 `LaunchedEffect` 擅自改写**（`InstanceDetailScreen.kt:86-88`）：仅打开详情页就会改写全局 `currentInstanceId`，静默影响首页/控制台的操作对象。建议删掉该副作用，只由显式点击触发。

### 控制台解析

- **join/leave 正则会误判聊天内容**（`ConsoleParser.kt:14-15`）：`JOIN_PATTERN = (\S+) joined the game` 作用于**每一行日志**，而聊天内容同样会进日志。玩家在游戏里打一句 "Steve joined the game"，在线玩家列表就会凭空多出一个 Steve（`AppViewModel.kt:140-142` 据此增删列表）；LEAVE 同理会误删。`LIST_PATTERN`（`:12`）依赖服务端英文原文 "There are N of a max of M players online:"，若将来版本改文案则静默失效。建议把匹配锚定在服务端自身消息格式上（要求行首是 `[HH:MM:SS] [Server thread/INFO]: ` 且不是 `<玩家名>` 开头的聊天行），或直接以 `list` 命令的响应为唯一数据源。
- **行着色同样是子串匹配**（`DefaultServerManager.kt:582-587`）：只要一行里出现 `ERROR` / `WARN` 就标红标黄，玩家聊天「there is an error in my farm」会被整行染红；且 `line.startsWith("> ")` 的判断排在后面，`> say error` 这类命令会被判成 Error 而非 Command。建议先剥离日志前缀（时间戳 + 线程 + 级别）再判定级别，命令回显优先判断。

### 其它安全性

- **`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`**（`AndroidManifest.xml:11` + `AppViewModel.kt:260-266`、`SettingsScreen.kt:619`）属 Play 受限权限，非豁免类别易被拒审。建议改跳 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` 让用户手动加白（不上架则可暂缓）。
- **重定向处理过宽**（`Downloader.kt:52-64`）：`loc.startsWith("http")` 也会放行明文 `http://`（仅靠 targetSdk 35 默认禁明文侥幸拦住）；且 `url` 只在首跳赋值，多跳后的相对 `Location` 会用错 base；`Location` 缺失时未 `disconnect()` 即抛异常（连接泄漏）。建议限定 https + 域名白名单，base 始终取当前 URL。
- **tar 解压**：`TarExtractor.kt:86-92` 已有路径穿越防护（做得好），但 `:145-149,205-210` 的**符号链接**目标未做同样的 canonical 校验（`:216` 的校验只在"复制兜底"分支），且无累计写出上限/剩余空间检查（gzip 可放大写满磁盘），`extract` 也无取消回调。
- **SAF 目录校验过松**（`StorageDirUtil.kt:32-36` + `InstanceStore.kt:146-152`）：选到卷根时 `rel=""` → `/storage/emulated/0`，此后每次启动都 `listFiles()` 顶层全量目录，任意含 jar 的子目录都会被当成实例。建议拒绝卷根与系统目录。
- **`SettingsScreen.kt:391`** 硬编码 `package:com.kaze.newage`，应使用 `context.packageName`。
- **`SettingsPrefs.kt:118-134`** `BitmapFactory.decodeStream` 无 `inSampleSize`/像素上限，超大背景图有 OOM 风险。
- **SAF 持久授权泄漏**：`SettingsScreen.kt:400-403` 调用 `setInstanceDir("")` 时未先 `releasePersistableUriPermission`（释放逻辑只在"切换到新目录"分支 `:354-361`），旧授权会一直保留到卸载。

---

## 五、值得保留的优点（不要在重构中弄丢）

1. **控制台的 IME 避让是少见的高质量实现**（`ConsoleScreen.kt:84-106`）：用 `(96.dp - imeBottom).coerceAtLeast(0.dp)` 做连续补偿而非布尔切换，并用 `wasImeVisible` 边沿触发只滚一次，注释还写清了"收起动画期间 inset 仍 >0"的坑。
2. **proot 适配的工程经验很扎实**：`ProotEnvironment.kt:585-591` 用绑定覆盖 `/proc/cpuinfo` 绕过 Ubuntu 24.04 apt 的 "Error reading the CPU table"（并注明 v7a 真机实锤）；`:66-90` 用 `nativeLibraryDir` 规避 W^X；`:614-632` 的 linker64 回退；`:510-528` 先 `waitFor(timeout)` 再取输出、输出走独立协程，避免管道写满死锁。
3. **流式与完整性处理到位**：`TarExtractor.kt` 64 KB 缓冲流式解压 + 路径穿越防护 + 两遍符号链接 + 收尾全局 `sync()`；`Downloader.kt:103-117` 的断点续传 + 完成哨兵 + 短包对账；`Downloader.kt:243-254` 换源即弃断点（防"A 源半包拼 B 源半包"）。
4. **FGS 完全合规**（`ServerGuardService.kt:34-50` + `AndroidManifest.xml:40-47`）：`onCreate` 内第一时间 `startForeground` 且显式传 `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`，`specialUse` subtype 属性齐备 —— 规避了 5 秒窗口与 Android 14 的 SecurityException。
5. **FileProvider 授权面最小**：`res/xml/file_paths.xml` 只暴露 `cacheDir/updates`，provider `exported=false`。
6. **破坏性操作有敬畏心**：删除实例二次确认且文案说明不可恢复（`ServerScreen.kt:408-431`）；备份恢复前先 `save-off` / `save-all flush`（`InstanceDetailScreen.kt:295-308`）；`ServerProperties.save` 用 tmp+rename 原子写。
7. **`BackupManager.restore()` 的三步换入写得很稳**（`:76-118`）：解压前对每个 entry 做 `canonicalPath.startsWith(tmp.canonicalPath + separator)` 校验（**有效防 zip-slip**），且采用「解压到 tmp → 旧目录 rename 为 keepOld → tmp rename 到位」的三步走，失败时把 keepOld 改回来——`:73` 的注释还记录了「旧实现 deleteRecursively→renameTo 两步间失败 = 数据清零」这个已被修掉的真实事故。（**但同文件的 `backupsRoot`/`list`/`deleteAllBackups` 有严重缺陷，见 P0-4**——评价仅限 `restore()` 本身。）
8. **`UpdateChecker.isNewer`（`:117-164`）的版本比较逻辑相当精细**：正确处理预发布段（"同主版本下正式版 > 预发布"，避免 beta 用户收不到转正提示），值得补单测锁住。
9. **`ServerStateUi.kt` 把状态→基调/文案/忙碌判定集中一处**，全应用词汇统一，是后续 i18n 改造的好切入点。

---

## 六、建议的落地顺序

| 顺序 | 动作 | 工作量 | 收益 |
|---|---|---|---|
| 1 | 生成正式发布密钥、配置 release signingConfig、轮换密钥 | 0.5 天 | 消除 P0-1 |
| 2 | 更新包加 SHA256（用 Releases API 的 `digest`）+ 安装前签名/包名/versionCode 三重校验 | 0.5 天 | 消除 P0-2 |
| 3 | `joinToString` 转义修复（一行） | 10 分钟 | 消除 P0-3 |
| 4 | 备份目录改为按实例隔离 + `deleteAllBackups` 只删本实例 + `list` 前缀收紧 | 2 小时 | 消除 P0-4（防数据丢失） |
| 5 | `stop()` 补取消标志、强杀协程捕获 `proc` 局部变量 | 半天 | 消除 P1-10 |
| 6 | `setup()` 超时分支修复 | 1 小时 | 消除 P1-7 |
| 7 | Forge / NeoForge 补 `--installServer` 步骤（或明确下线该选项） | 1 天 | 消除 P1-9 |
| 8 | 核心 jar 下载接上清单 sha1 校验；`validate` 默认值改为必须显式提供 | 半天 | 消除 P1-12 |
| 9 | 删 `ui/theme/blur/**` + 5 行死 import + 移除 `haze`、`materialkolor`、`image-cropper` 声明 | 半天 | 减 4000 行维护负担 |
| 10 | 移除 `material-icons-extended` → 本地 28 个图标 | 半天 | APK 减 10–15 MB |
| 11 | 打开 R8 + 真机回归 | 1 天 | 进一步瘦身 + 混淆 |
| 12 | 加 5–8 个纯 JVM 单测 + GitHub Actions（发布即签名） | 1–2 天 | 消除 P1-6，防回归 |
| 13 | `InstanceStore` 原子写 + 字段默认值 + `schemaVersion` | 半天 | 防配置丢失 |
| 14 | `collectAsStateWithLifecycle` + 控制台合批 + `imePadding` 补齐 + 切实例用 `snapshot()` 回填 | 1–2 天 | 体验/耗电 |
| 15 | `SettingsScreen` / `AppViewModel` 拆分、strings.xml 抽取 | 2–3 天 | 可维护性 |

---

## 七、我无法验证的部分（不伪装成结论）

1. **真机行为**：SIGKILL proot 后 guest java 是否存活；`START_STICKY` 重启后通知与事实的偏差程度；`GraphicsLayer` 全屏录制的实际帧率代价（`AppRoot.kt:168-179`，作者注明是 vivo Android 16 上 RenderEffect blur 不渲染的绕行方案）；服务端爆发输出时控制台的实际 jank。
2. **`probeGpuRenderer()` 的 `s.contains("google")`**（`LiquidGlassEffect.kt:191-201`）：可能误判部分设备跳过折射效果。但我倾向认为**实际影响有限**——真机 GPU 的 `GL_RENDERER` 通常是 `Adreno (TM) xxx` / `Mali-Gxx`，不含 "google"；该分支主要与已有的 `emulator`/`swiftshader` 判断重叠。建议在目标机型打印该字符串确认即可，不必急于改动。
3. **`app/src/main/jniLibs/**/libproot.so` 与内置 rootfs** 未做逆向审查；其安全性依赖上游 proot / Ubuntu base 的供应链。
4. **`ConsoleStream` 的 stdout/stderr 编码处理**（UTF-8/GBK 乱码）未逐行核对——`ConsoleParser` 的正则行为在真实 Paper/Vanilla 日志下的误判率需实测。
5. **本次未做构建验证**（本机无 JDK/Android SDK），因此「开启 R8 后能否一次编译通过」需实机确认。
6. **多实例端口冲突的运行时表现**：`ServerProperties.findFreePort` 只比对各实例 `server.properties` 里记录的端口，不检查该端口是否已被设备上**其它应用**占用；真实冲突时的报错体验需实测。

---

## 附录：本次审查的验证方法

| 结论 | 验证手段 | 结果 |
|---|---|---|
| 发布包由仓库 debug 密钥签名 | 下载官方 v0.1.2 APK；用 `debug.keystore`+口令 `android` 导出证书 DER；在 APK 字节流中检索该 DER | **命中** @ offset 51016617 |
| 发布包是 release 而非 debug 构建 | 在 APK 中检索 `debuggable` 属性名（UTF-8 与 UTF-16LE 两种编码） | 均未命中 → 非 debuggable |
| APK 下载完整性 | 实测 SHA256 对比 Releases API 的 `assets[].digest` | 完全一致 |
| 整套 Material 图标被打包 | 解析 APK zip；统计 dex 内 `material/icons/` 引用数；抽查无用图标类名 | 56,970 处引用；`WineBar`/`EmojiTransportation`/`Festival` 均存在 |
| 应用实际用到的图标数 | 全仓正则提取 `Icons.(Filled\|Outlined\|…).X` | 28 个 |
| `blur/**` 是死代码 | 全仓检索 `ui.theme.blur.*` 引用点，逐一确认是否为 import-only | 包外仅 5 行 import，且从未调用 |
| `hazeSource` 从未调用 | 全仓检索 `hazeSource` | 仅 1 处 import + 1 处注释 |
| `collectAsStateWithLifecycle` 不可用 | 全仓检索 + 检查 `app/build.gradle.kts` 依赖 | 0 处使用，且未引 `lifecycle-runtime-compose` |
| `WAKE_LOCK` 未使用 | 全仓检索 `newWakeLock`/`acquire(` | 0 处 |
| `ProotEnvironment:602` 转义不完整 | 阅读源码原文 | 确认仅对空格加引号 |
| `setup()` 超时分支不可达 | 阅读 `:300-323` 数据流 | 确认首次 `delay` 后 `timedOut` 恒为 false |
| 备份恢复是否防 zip-slip | 阅读 `BackupManager.kt:76-118` | **已防护**（canonical 前缀校验 + tmp/rename 三步回滚） |
| 备份是否会误删其它实例 | 阅读 `BackupManager.kt:28-29,41-44,129-130` + 调用点 `AppViewModel.kt:342` | **确认缺陷**：共享 backups 目录 + 前缀匹配 |
| Forge/NeoForge 是否可启动 | 检索 `installServer`/`installer`；阅读 `CoreSources.kt:227-228,273-274`、`ServerInstance.kt:60-63`、`InstanceStore.kt:151` | **确认缺陷**：下载 installer 但排除 installer，且无 `--installServer` |
| 修复后能否编译与通过单测 | `gradlew testArm64DebugUnitTest assembleArm64Debug assembleArm64Release` | **BUILD SUCCESSFUL**，25 单测 0 失败 |
| release 签名配置是否生效 | 生成一次性密钥 → 构建 → `apksigner verify --print-certs` | **生效**：签名者为所提供密钥，非 debug 密钥 |
| `stop()` 是否会留下孤儿进程 | 阅读 `DefaultServerManager.kt:437-459` | **确认缺陷**：`proc == null` 分支跳过 `manualStop`，强杀协程读 `slot.process` |
| 控制台是否丢历史/丢行 | 阅读 `ConsoleStream.kt` 全文并检索 `snapshot()` 调用点 | **确认缺陷**：`replay = 0` 与注释矛盾；`tryEmit` 返回值未查；`snapshot()` 无人调用 |
| `httpGet` 是否有超时 | 阅读 `CoreSources.kt:50-70` | 确认未设 `connectTimeout`/`readTimeout` |
| 日志是否无限膨胀 | 阅读 `DefaultServerManager.kt:104-118` | 有 8 MB 轮转，但 rename 失败即失效 |
| 代码规模 | 逐文件统计 kt/java 行数 | 70 文件 / 15,253 行 |
| 测试与 CI | 检查 `app/src/` 目录结构、是否存在 `.github/` | 无 test/androidTest，无 CI |

审查由 4 个并行子代理分模块执行（core/env+java、core/server+download+console、ui+theme、data+util+service+update），
报告中所有标为「已核实」的关键结论均由我在子代理结论之外**独立复核过源码或产物**；子代理提出的两处不确定性
（发布包签名、GitHub 是否返回 digest）已由上述实测解决。

**第二轮补充**：负责 core/server+download+console 的子代理首轮返回空结果，补跑后带回 8 条结论。我对其中全部条目重新读源码核实，**发现 4 条我首轮遗漏的真实缺陷**（P0-4 备份误删、P1-9 Forge/NeoForge、P1-10 孤儿进程、P1-11 控制台丢历史）并已写入本报告；同时**据此推翻了我首轮对 `BackupManager` 的整体好评**——`restore()` 本身写得很好，但同文件的 `backupsRoot` / `list` / `deleteAllBackups` 存在数据丢失级缺陷。子代理提出的另外 2 条经核实后被我下调：其一是 `probeGpuRenderer` 的 `"google"` 匹配（真机 GPU 字符串通常不含该词，实际影响有限，见"无法验证"第 2 条）。
