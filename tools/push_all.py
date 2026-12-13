# -*- coding: utf-8 -*-
r"""push_all.py：把本地仓库整棵树全量同步到 GitHub 的某个分支。

## 为什么是全量，不是增量

早先用的是「每次推一个手写的 FILES 列表」的增量脚本。那个列表改来改去经常漏：

- 推了 `ProotEnvironment.kt`，漏了 `LinuxEnvironment.kt` → 编译报 `overrides nothing`；
- 推了测试，漏了被测的主代码；
- 最严重的一次是 **v0.11.2 发出去的 APK 里根本没有那一轮的修复**
  （`AppViewModel` 的队列、`reportStartFailure`、`AppState.PendingPreflight`
  全都不在），而 CI 是绿的 —— 因为它只验证「远程仓库能编译」，
  而远程仓库里一半文件还是几天前的版本。

教训：**增量推送 + 手写清单 = 静默漏文件**。所以这里每次全量扫树，
本地有什么就推什么，不再依赖人记。

## 为什么直接打 API，不用 git push

这台机器（以及之前几台）到 github.com:443 的直连不通，`git push` 一律
`Failed to connect`。而 443 到 api.github.com 是通的。所以走 Git Data API：
建 blob → 建 tree → 建 commit → 移 ref。副作用是需要自己算 base。

## base 的选择

`BASE_REF=auto`（默认）：目标分支存在就用它自己的 tip，否则退回 main。
这样在同一个分支上反复推是**线性叠加**，不会把分支历史丢掉。

## 硬排除

`SKIP_FILES` 里的东西**绝对不许推**。最重要的是 `local.properties`：
它存的是本机绝对路径（如 `D:\dsh\keys\kaze-release.jks`），推上去
CI 会在签名配置处抛 `URISyntaxException: Illegal character in opaque part`。
这个名字靠 .gitignore 保护，但本脚本走 API、**不读 .gitignore**，
所以必须在这里硬排除。
"""
import base64
import hashlib
import io
import os
import sys

import gh

# 同步策略：**黑名单**，不是白名单。
#
# 原来用白名单（只推 .kt/.md/.xml/… 这十来个后缀），结果 `StackBlur.java`、
# `gradle/libs.versions.toml`、`.gitignore`、`gradlew`、`COPYRIGHT`、`LICENSE`
# 全都推不上去 —— 改了这些文件后本地与远程静默不一致，而 verify_sync 会报
# 「只在远程 83 个」，看起来像远程多了东西，实际是本地这些文件被过滤掉了。
# 白名单的失败模式是**沉默**的：不报错，只是不推。
#
# 改成黑名单后，除非明确排除，否则本地有的就同步。
SKIP_SUFFIXES = (
    ".log", ".tmp", ".bak", ".orig", ".rej", ".swp",
    ".apk", ".aab", ".dex",            # 构建产物
    ".jks", ".p12", ".pfx", ".pem", ".key",   # 任何签名/私钥材料，绝不入库
    ".iml", ".hprof", ".pyc", ".pyo",
)
SKIP_DIRS = {".git", ".gradle", "build", ".idea", "node_modules",
             ".kotlin", ".tmp", ".zcode", "captures", "__pycache__",
             ".externalNativeBuild", ".cxx", "videos"}
SKIP_FILES = {
    # local.properties 存本机绝对路径（D:\dsh\keys\kaze-release.jks），
    # 推上去 CI 在签名配置处抛 URISyntaxException。走 API 时不读 .gitignore，必须硬排除。
    "local.properties",
    "gradle.properties.local",
    "keystore.properties",
    "secrets.properties",
    "token.txt",
    "_kaze_token.txt",
    "github-secrets.txt",
    "KEYSTORE-PASSWORD.txt",
    ".zcodeignore",
}

# 单个文件上限。GitHub 建 blob 走 base64，过大的文件会让请求超时；
# 而仓库里那几个 bundle（ubuntu-base 30MB、proot 2.6MB）本来就在远程，不必重推。
# 超限时**打警告并跳过**，不静默忽略。
MAX_FILE_BYTES = 8 * 1024 * 1024


def collect(root, warn=True):
    """返回 [(仓库相对路径, 绝对路径)]，已排序。

    黑名单策略：除 SKIP_SUFFIXES / SKIP_DIRS / SKIP_FILES 之外全部纳入。
    超大的文件会被跳过并**打警告**（静默跳过正是上一版白名单的病）。
    """
    out, skipped = [], []
    for dirpath, dirnames, filenames in os.walk(root):
        rel_dir = os.path.relpath(dirpath, root).replace("\\", "/")
        if rel_dir == ".":
            rel_dir = ""
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for fn in filenames:
            low = fn.lower()
            if low.endswith(SKIP_SUFFIXES) or fn in SKIP_FILES:
                continue
            full = os.path.join(dirpath, fn)
            try:
                size = os.path.getsize(full)
            except OSError:
                continue
            if size > MAX_FILE_BYTES:
                skipped.append(((rel_dir + "/" + fn).lstrip("/"), size))
                continue
            out.append(((rel_dir + "/" + fn).lstrip("/"), full))
    if warn and skipped:
        print("  ! 跳过 %d 个大文件（>%d MB，通常本已在远程）:"
              % (len(skipped), MAX_FILE_BYTES // 1024 // 1024))
        for rel, size in sorted(skipped):
            print("      %-60s %.1f MB" % (rel, size / 1024 / 1024))
    return sorted(out)


def blob_sha(raw):
    """git 的 blob 哈希：sha1("blob <len>\\0" + content)。"""
    return hashlib.sha1(b"blob %d\0" % len(raw) + raw).hexdigest()


def main():
    if len(sys.argv) < 2:
        print("用法: python tools/push_all.py <branch> [commit message]")
        return 2
    branch = sys.argv[1]
    message = sys.argv[2] if len(sys.argv) > 2 else "sync: 全量同步"

    gh.require_token()
    api = gh.api_url()
    root = gh.root()

    files = collect(root)
    print("  本地待同步 %d 个文件（%s）" % (len(files), root))

    # 1) base：目标分支优先，退 main
    base = gh.req(api + "/git/ref/heads/" + branch)
    if "object" not in base:
        print("  分支 %s 不存在，以 main 为父" % branch)
        base = gh.req(api + "/git/ref/heads/main")
        if "object" not in base:
            print("  !! 连 main 都取不到，仓库可能是空的: %s" % str(base)[:200])
            print("      空仓库需要先通过 Contents API 建第一个提交")
            return 1
    base_sha = base["object"]["sha"]
    base_commit = gh.req(api + "/git/commits/" + base_sha)
    if "tree" not in base_commit:
        print("  !! 取 base commit 失败: %s" % str(base_commit)[:200])
        return 1
    base_tree = base_commit["tree"]["sha"]
    print("  base %s=%s" % (branch, base_sha[:8]))

    # 2) 现有 tree 哈希，用来跳过没变的文件
    tree = gh.req(api + "/git/trees/" + base_tree + "?recursive=1")
    existing = {e["path"]: e["sha"] for e in tree.get("tree", []) if e.get("type") == "blob"}

    entries = []
    changed = 0
    for rel, full in files:
        try:
            raw = io.open(full, "rb").read()
        except OSError as e:
            print("  !! 读不到 %s: %s" % (rel, e))
            return 1
        sha = blob_sha(raw)
        if existing.get(rel) == sha:
            continue
        blob = gh.req(api + "/git/blobs", "POST", {
            "content": base64.b64encode(raw).decode(),
            "encoding": "base64",
        })
        if "sha" not in blob:
            print("  !! blob 失败 %s: %s" % (rel, str(blob)[:200]))
            return 1
        entries.append({"path": rel, "mode": "100644", "type": "blob", "sha": blob["sha"]})
        changed += 1
        print("    blob %s (%d B)" % (rel, len(raw)))

    if not entries:
        print("  没有文件变化，无需提交")
        return 0

    # 3) tree → commit → ref
    new_tree = gh.req(api + "/git/trees", "POST", {"base_tree": base_tree, "tree": entries})
    if "sha" not in new_tree:
        print("  !! tree 失败: %s" % str(new_tree)[:300])
        return 1
    commit = gh.req(api + "/git/commits", "POST", {
        "message": message, "tree": new_tree["sha"], "parents": [base_sha],
    })
    if "sha" not in commit:
        print("  !! commit 失败: %s" % str(commit)[:300])
        return 1

    ref = gh.req(api + "/git/refs/heads/" + branch)
    if "ref" in ref:
        r = gh.req(api + "/git/refs/heads/" + branch, "PATCH",
                   {"sha": commit["sha"], "force": True})
    else:
        r = gh.req(api + "/git/refs", "POST",
                   {"ref": "refs/heads/" + branch, "sha": commit["sha"]})
    if "ref" not in r:
        print("  !! ref 失败: %s" % str(r)[:300])
        return 1

    print("  更新 %d 个文件" % changed)
    print("  commit=%s" % commit["sha"][:8])
    print("  OK 分支已同步: %s" % branch)
    return 0


if __name__ == "__main__":
    sys.exit(main())
