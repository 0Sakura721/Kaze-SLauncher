# -*- coding: utf-8 -*-
"""gh.py：GitHub API 的最小公共层，供 tools/ 下其它脚本复用。

## 为什么单独抽出来

原来每个脚本（_push_all.py / _verify_sync.py / ci_verify.py …）都自带一份
`req()`、一份 `OPENER`、一份 token 读取逻辑，且把这几行写死：

```python
T = io.open(r"D:\dsh\tools\_kaze_token.txt", ...).read().strip()
ROOT = r"D:\dsh\KAZE-SLAUNCHER"
REPO = "0Sakura721/Kaze-SLauncher"
```

这套脚本一直在**一台临时机器**上跑，路径是硬编码的。换机器就全废，
而它们本身又不在仓库里 —— 等于说仓库的发布流程依赖几个「一丢就没了」
的外部文件。这份文件就是为了消除这个依赖：脚本进仓库，配置走环境变量。

## 配置来源（按优先级）

| 项 | 环境变量 | 回退 |
|---|---|---|
| token | `KAZE_GH_TOKEN` / `GITHUB_TOKEN` / `GH_TOKEN` | `~/.kaze/token.txt` |
| 仓库 | `KAZE_REPO` | `0Sakura721/Kaze-SLauncher` |
| 本地根 | `KAZE_ROOT` | 当前文件的上两级目录 |

token 文件回退路径 `~/.kaze/token.txt` 是「用户目录」而不是绝对盘符，
换机器只要把 token 放进同一个相对位置即可。

## 关于 Authorization 头

`NoRedirect` 的作用：GitHub 的某些响应会 302 到 objects.githubusercontent.com，
标准库在跟随重定向时**会连 Authorization 一起带过去**，把 token 泄露给
第三方域名。这里手工剥掉这两个头再重定向。
"""
import io
import json
import os
import urllib.error
import urllib.request

DEFAULT_REPO = "0Sakura721/Kaze-SLauncher"
_TOKEN_ENVS = ("KAZE_GH_TOKEN", "GITHUB_TOKEN", "GH_TOKEN")
_TOKEN_FALLBACK = os.path.join(os.path.expanduser("~"), ".kaze", "token.txt")


class ConfigError(RuntimeError):
    """配置缺失或不可用。调用方据此给出可操作的提示，而不是甩 traceback。"""


def _read_token() -> str:
    for env in _TOKEN_ENVS:
        v = os.environ.get(env, "").strip()
        if v:
            return v
    if os.path.isfile(_TOKEN_FALLBACK):
        v = io.open(_TOKEN_FALLBACK, encoding="utf-8").read().strip()
        if v:
            return v
    raise ConfigError(
        "找不到 GitHub token。任选一种方式提供：\n"
        "  1) 设置环境变量 KAZE_GH_TOKEN=<token>\n"
        "  2) 把 token 写进 %s" % _TOKEN_FALLBACK
    )


def repo() -> str:
    return os.environ.get("KAZE_REPO", "").strip() or DEFAULT_REPO


def root() -> str:
    """本地仓库根目录。默认取本文件所在 tools/ 的上一级。"""
    env = os.environ.get("KAZE_ROOT", "").strip()
    if env:
        return env
    return os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def api_url() -> str:
    return "https://api.github.com/repos/" + repo()


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """跟随重定向，但不把 Authorization 带到新主机上。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        n = super().redirect_request(req, fp, code, msg, headers, newurl)
        if n is not None:
            for h in ("Authorization", "authorization"):
                n.headers.pop(h, None)
                n.unredirected_hdrs.pop(h, None)
        return n


_OPENER = urllib.request.build_opener(_NoRedirect)

# 延迟到首次请求再读 token：`--help`、纯本地检查等场景不该因为没配 token 就崩。
_TOKEN = None


def req(url, method="GET", payload=None, timeout=180, raw=False):
    """发一个 GitHub API 请求。

    返回解析后的 JSON（dict/list）。出错时**不抛异常**，返回
    `{"_err": ..., "_status": ..., "_body": ...}`，让调用方自己决定要不要继续 ——
    发布脚本里一个 404 不该中断整条流水线。
    """
    global _TOKEN
    if _TOKEN is None:
        _TOKEN = _read_token()

    data = None
    if payload is not None:
        data = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
    r = urllib.request.Request(url, data=data, method=method)
    r.add_header("Authorization", "Bearer " + _TOKEN)
    r.add_header("Accept", "application/vnd.github+json")
    r.add_header("User-Agent", "kaze-tools")
    if data:
        r.add_header("Content-Type", "application/json")

    try:
        with _OPENER.open(r, timeout=timeout) as x:
            body = x.read()
            if raw:
                return body
            text = body.decode("utf-8", "replace")
            return json.loads(text) if text.strip() else {}
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")
        return {"_err": "HTTP %d" % e.code, "_status": e.code, "_body": detail[:400]}
    except Exception as e:  # 网络层异常（DNS、超时、TLS）
        return {"_err": str(e), "_status": 0, "_body": ""}


def require_token():
    """在真正需要之前显式校验 token 可用性，给出干净的错误信息。"""
    try:
        _read_token()
    except ConfigError as e:
        raise SystemExit("  !! " + str(e))
