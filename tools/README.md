# tools/ — 发布与验证脚本

这些脚本是**仓库的一部分**，不是某台机器上的私货。

> 为什么强调这一点：早先它们放在 `D:\dsh\tools\` 里，路径写死成 `D:\dsh\KAZE-SLAUNCHER`。
> 那台机器是临时借用的 —— 一旦换机，整套发布流程就没有了，而仓库里看不出缺了什么。

## 前置配置

脚本不写死任何路径和 token，按环境变量读取：

| 项 | 环境变量 | 回退 |
|---|---|---|
| token | `KAZE_GH_TOKEN` / `GITHUB_TOKEN` / `GH_TOKEN` | `~/.kaze/token.txt` |
| 仓库 | `KAZE_REPO` | `0Sakura721/Kaze-SLauncher` |
| 本地根 | `KAZE_ROOT` | 本文件的上一级（即仓库根） |

token 需要 `repo` 权限（推代码）与 `workflow` 权限（dispatch CI）。

```bash
# PowerShell
$env:KAZE_GH_TOKEN = "<token>"
# bash
export KAZE_GH_TOKEN=<token>
```

## 脚本清单

| 脚本 | 作用 | 典型用法 |
|---|---|---|
| `gh.py` | GitHub API 公共层（不是 CLI） | 被其它脚本 import |
| `push_all.py` | 全量同步本地→远程分支 | `python tools/push_all.py main "msg"` |
| `verify_sync.py` | 逐文件比对本地 vs 远程 | `python tools/verify_sync.py main` |
| `ci_verify.py` | dispatch workflow 并盯到结论 | `python tools/ci_verify.py tests main` |
| `apk_launcher.py` | 解析 APK 二进制 manifest 找 LAUNCHER | `python tools/apk_launcher.py a.apk` |
| `pre-release-check.py` | 打 tag 前校验 CHANGELOG / 版本号一致 | `python tools/pre-release-check.py --tag v1.2.3` |
| `extract_release_notes.py` | 从 CHANGELOG 抽发布正文（CI 内用） | 由 `release.yml` 调用 |
| `make_apk_patch.py` | 生成增量补丁（CI 内用） | 由 `release.yml` 调用 |

## 为什么 push 走 API

这台机器（以及之前几台）到 `github.com:443` 直连不通，`git push` 一律
`Failed to connect`。而 `api.github.com` 是通的。所以走 Git Data API：
建 blob → 建 tree → 建 commit → 移 ref。

副作用：**不读 `.gitignore`**。所以 `push_all.py` 里有一份硬排除名单，
最关键的是 `local.properties` —— 它存本机绝对路径，推上去 CI 会在签名配置处
抛 `URISyntaxException`。

## 为什么本地不跑 gradle

1. 约 5 分钟且吃满机器资源；
2. **环境 ≠ CI**：JDK/AGP/SDK 组合不同。仓库历史上有「修编译：CI 33 秒抓到」
   这类提交 —— 本地绿证明不了 CI 绿；
3. 仓库里已有现成 workflow 干这件事。

## 发版前必做

```bash
python tools/verify_sync.py main      # 期望：✓ 完全一致
python tools/pre-release-check.py --tag vX.Y.Z
```

`verify_sync` 不过就别打 tag。v0.11.2 的教训是：CI 全绿，但发出去的 APK 里
没有那一轮的修复，因为 CI 只验证「远程仓库能编译」，而远程仓库和本地不一致。

## 常见误判

**CI 里 189/213 个测试失败，报 `MavenArtifactFetcher` 下载 SDK jar 失败** ——
那是 Robolectric 拉依赖失败，不是代码问题。重跑失败 job 即可，别改代码。

**同一个 ref 连推两次会取消前一次的 CI run** —— 这是 `concurrency` 的正常行为，
不是故障。等最新的那个跑完再看结论。
