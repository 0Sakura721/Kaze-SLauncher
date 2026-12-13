# -*- coding: utf-8 -*-
"""ci_verify.py：用仓库自己的 workflow 做验证，替代本地 gradle。

## 为什么本地不跑 gradle

1. 约 5 分钟，且吃满机器资源（这台机器还要做别的事）。
2. **环境 ≠ CI**：JDK / AGP / SDK 组合不同。本仓库历史上就有
   「修编译：CI 33 秒抓到」这种提交 —— 本地绿证明不了 CI 绿。
3. 仓库里本来就有现成的 workflow 干这件事，没必要在本地重造。

## 正确的验证链

    改代码 → 提交 → 推工作分支 → dispatch workflow（带 ref）→ 轮询结论

| 目的 | workflow |
|---|---|
| 测试 | `ci.yml` |
| 编译 | `apk-build.yml`（只构建，不发布） |
| 发版 | `release.yml`（**只能靠打 v* tag 触发**，不要 dispatch 去发版） |

## 用法

    python tools/ci_verify.py tests [ref]     # dispatch ci.yml 并盯到结论
    python tools/ci_verify.py apk   [ref]     # dispatch apk-build.yml 并盯到结论
    python tools/ci_verify.py watch [run_id]  # 只盯一个已存在的 run

ref 缺省为当前分支。退出码：0=success，1=失败/超时 —— 可以直接 `&&` 串起来。

## 关于「一大批测试失败」

常见现象：189/213 个测试失败，报 `MavenArtifactFetcher` 下载 SDK jar 失败。
那是 Robolectric 拉依赖失败，**不是代码问题**。重跑失败 job 即可：
`gh.api POST /actions/runs/<id>/rerun-failed-jobs`。别急着改代码。
"""
import json
import subprocess
import sys
import time

import gh

WORKFLOWS = {
    "tests": "ci.yml",        # 单元测试 + 截图
    "apk": "apk-build.yml",   # 只编译 APK + 校验签名，不发版
}


def current_branch():
    try:
        out = subprocess.run(["git", "rev-parse", "--abbrev-ref", "HEAD"],
                             cwd=gh.root(), capture_output=True, text=True,
                             encoding="utf-8")
        return out.stdout.strip() or "main"
    except Exception:
        return "main"


def report(run_id, conclusion):
    print("\n  最终结论: %s" % conclusion)
    jobs = gh.req(gh.api_url() + "/actions/runs/%d/jobs" % run_id)
    if not isinstance(jobs, dict) or "jobs" not in jobs:
        print("  !! 取 job 详情失败: %s" % str(jobs)[:200])
        return conclusion == "success"
    for j in jobs.get("jobs", []):
        print("  job: %s -> %s" % (j.get("name"), j.get("conclusion")))
        for s in j.get("steps", []):
            c = s.get("conclusion")
            mark = "FAIL" if c == "failure" else ("skip" if c == "skipped" else "ok")
            print("     [%-4s] %s" % (mark, s.get("name")))
    return conclusion == "success"


def watch(run_id, deadline_s=1800):
    print("\n=== 盯 run %d ===" % run_id)
    print("  https://github.com/%s/actions/runs/%d" % (gh.repo(), run_id))
    deadline = time.time() + deadline_s
    last = None
    while time.time() < deadline:
        r = gh.req(gh.api_url() + "/actions/runs/%d" % run_id)
        if not isinstance(r, dict) or "status" not in r:
            print("  !! 查询失败: %s" % str(r)[:200])
            return False
        line = "  %s status=%-10s conclusion=%s" % (
            time.strftime("%H:%M:%S"), r.get("status"), r.get("conclusion"))
        if line != last:
            print(line, flush=True)
            last = line
        if r.get("status") == "completed":
            return report(run_id, r.get("conclusion"))
        time.sleep(20)
    print("  超时（run %d 仍在跑）" % run_id)
    return False


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    mode = sys.argv[1]

    gh.require_token()

    if mode == "watch":
        if len(sys.argv) < 3:
            print("  watch 后面要跟 run_id")
            return 2
        return 0 if watch(int(sys.argv[2])) else 1

    if mode not in WORKFLOWS:
        print("  未知模式 %s（可用：tests / apk / watch）" % mode)
        return 2

    ref = sys.argv[2] if len(sys.argv) > 2 else current_branch()
    wf = WORKFLOWS[mode]
    api = gh.api_url()
    print("=== dispatch %s（mode=%s）on ref=%s ===" % (wf, mode, ref))

    res = gh.req(api + "/actions/workflows/%s/dispatches" % wf,
                 "POST", {"ref": ref})
    # 成功时 GitHub 返回 204，body 为空 → gh.req 返回 {}
    if isinstance(res, dict) and res.get("_status"):
        print("  !! dispatch 失败: %s" % str(res)[:400])
        if res.get("_status") == 404:
            print("      404 常见原因：workflow 没有 workflow_dispatch 触发器，"
                  "或该分支上这个文件还不存在")
        return 1
    print("  dispatch 已受理")

    # dispatch 到 run 出现在 API 里有几秒延迟
    run_id = None
    for _ in range(20):
        time.sleep(6)
        runs = gh.req(api + "/actions/workflows/%s/runs?branch=%s&per_page=5" % (wf, ref))
        if not isinstance(runs, dict):
            continue
        for r in runs.get("workflow_runs", []):
            if r.get("status") in ("queued", "in_progress"):
                run_id = r["id"]
                break
        if run_id:
            break
    if not run_id:
        print("  !! 没等到新 run（可能仍在排队；稍后用 watch <run_id> 手动盯）")
        return 1
    print("  新 run: %d" % run_id)
    return 0 if watch(run_id) else 1


if __name__ == "__main__":
    sys.exit(main())
