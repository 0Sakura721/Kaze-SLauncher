# -*- coding: utf-8 -*-
"""verify_sync.py：逐文件比对「本地仓库」与「远程分支」，报出三类差异。

## 为什么需要它

`push_all.py` 已经改成全量同步了，但「推成功」不等于「推对了」。
v0.11.2 的教训是：CI 全绿，发出去的 APK 里却没有那一轮的修复 ——
因为 CI 只验证**远程仓库能编译**，而远程仓库和本地不一致。

这个脚本把两边每个文件的 git blob SHA 对一遍，列出：
**只在本地**（远程缺失）、**只在远程**、**内容不同**。
发版前跑一次，全绿才允许打 tag。

## 用法
    python tools/verify_sync.py [ref]      # ref 默认 main
"""
import io
import os
import sys

import gh
from push_all import SKIP_DIRS, SKIP_FILES, SKIP_SUFFIXES, MAX_FILE_BYTES, blob_sha


def main():
    ref = sys.argv[1] if len(sys.argv) > 1 else "main"

    gh.require_token()
    api = gh.api_url()
    root = gh.root()

    r = gh.req(api + "/git/ref/heads/" + ref)
    if "object" not in r:
        print("  !! 取 ref 失败: %s" % str(r)[:200])
        return 1
    commit_sha = r["object"]["sha"]
    c = gh.req(api + "/git/commits/" + commit_sha)
    if "tree" not in c:
        print("  !! 取 commit 失败: %s" % str(c)[:200])
        return 1
    tree = gh.req(api + "/git/trees/" + c["tree"]["sha"] + "?recursive=1")
    remote = {e["path"]: e["sha"] for e in tree.get("tree", []) if e.get("type") == "blob"}
    print("  %s = %s（远程 %d 个 blob）" % (ref, commit_sha[:8], len(remote)))

    local = {}
    for dirpath, dirnames, filenames in os.walk(root):
        rel_dir = os.path.relpath(dirpath, root).replace("\\", "/")
        if rel_dir == ".":
            rel_dir = ""
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for fn in filenames:
            if fn.lower().endswith(SKIP_SUFFIXES) or fn in SKIP_FILES:
                continue
            full = os.path.join(dirpath, fn)
            try:
                if os.path.getsize(full) > MAX_FILE_BYTES:
                    continue
                local[(rel_dir + "/" + fn).lstrip("/")] = blob_sha(
                    io.open(full, "rb").read())
            except OSError:
                pass
    print("  本地 %d 个文件" % len(local))

    only_local = sorted(set(local) - set(remote))
    only_remote = sorted(set(remote) - set(local))
    diff = sorted(p for p in set(local) & set(remote) if local[p] != remote[p])

    print()
    if not only_local and not only_remote and not diff:
        print("  ✓ 完全一致：本地与 %s 逐文件哈希相同" % ref)
        return 0

    if only_local:
        print("  ✗ 只在本地（远程缺失）%d 个：" % len(only_local))
        for p in only_local[:40]:
            print("      %s" % p)
    if only_remote:
        print("  · 只在远程 %d 个（本地没有，可能是已删文件）：" % len(only_remote))
        for p in only_remote[:20]:
            print("      %s" % p)
    if diff:
        print("  ✗ 内容不同 %d 个：" % len(diff))
        for p in diff[:40]:
            print("      %s" % p)
    return 1


if __name__ == "__main__":
    sys.exit(main())
