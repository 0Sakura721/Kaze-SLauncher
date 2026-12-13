# -*- coding: utf-8 -*-
"""apk_launcher.py：解析 APK 的**二进制** AndroidManifest.xml，找出 LAUNCHER 挂在哪个 Activity。

## 为什么需要读二进制 manifest

源码 `app/src/main/AndroidManifest.xml` 里 LAUNCHER 挂在 `.shell.ShellActivity`，
但真机日志里只有 `VRI[MainActivity]`，`ShellActivity` 一次都没出现。要区分：

1. 用户装的是旧包（旧包 manifest 里 `MainActivity` 是 LAUNCHER）；
2. 构建产物与源码不一致（manifest 合并没有生效）。

只有解析**真实 APK 里**的 manifest 才能定论 —— 源码说什么都不算。
这个错配曾导致「点启动没反应」，修了四轮才对症。

## 用法
    python tools/apk_launcher.py <apk 路径>
    python tools/apk_launcher.py <apk1> <apk2>   # 批量比对
"""
import struct
import sys
import zipfile

# 资源 ID → 属性名（只列用得到的）
ATTR_NAMES = {
    0x01010003: "name",
    0x0101000F: "exported",
    0x0101020C: "theme",
}

ANDROID_NS = "http://schemas.android.com/apk/res/android"


def parse_string_pool(d, off):
    """解析 RES_STRING_POOL_TYPE，返回 (strings, 下一个 chunk 偏移)。"""
    ctype, hsize, csize = struct.unpack_from("<HHI", d, off)
    cnt, _styc, flags, sstart = struct.unpack_from("<IIII", d, off + 8)
    utf8 = (flags & 0x100) != 0
    offs = [struct.unpack_from("<I", d, off + 28 + i * 4)[0] for i in range(cnt)]
    base = off + sstart
    out = []
    for o in offs:
        p = base + o
        if utf8:
            n = d[p]           # utf16 长度，跳过
            p += 1
            if n & 0x80:
                p += 1
            ln = d[p]          # utf8 长度
            p += 1
            if ln & 0x80:
                ln = ((ln & 0x7F) << 8) | d[p]
                p += 1
            out.append(d[p:p + ln].decode("utf-8", "replace"))
        else:
            ln = struct.unpack_from("<H", d, p)[0]
            p += 2
            if ln & 0x8000:
                ln = ((ln & 0x7FFF) << 16) | struct.unpack_from("<H", d, p)[0]
                p += 2
            out.append(d[p:p + ln * 2].decode("utf-16-le", "replace"))
    return out, off + csize


def parse_res_map(d, off):
    """解析 RES_XML_RESOURCE_MAP_TYPE，返回 (资源ID列表, 下一个 chunk 偏移)。"""
    ctype, hsize, csize = struct.unpack_from("<HHI", d, off)
    n = struct.unpack_from("<I", d, off + 8)[0]
    # 防御：count 不可能超过 chunk 自身能容纳的个数
    maxn = max(0, (csize - 12) // 4)
    if n > maxn:
        n = maxn
    ids = [struct.unpack_from("<I", d, off + 12 + i * 4)[0] for i in range(n)]
    return ids, off + csize


def attr_name(an, strings, resmap):
    """属性名：优先用资源 ID 查表（编译后 name 常被省略，只剩 ID）。"""
    if an in resmap and resmap[an] in ATTR_NAMES:
        return ATTR_NAMES[resmap[an]]
    if an < len(strings):
        s = strings[an]
        if s:
            return s
    if an in resmap:
        return "0x%08x" % resmap[an]
    return "?"


def attr_value(raw, data, atype, strings):
    """属性值：字符串型读字符串池，其余按原始整型。"""
    if atype == 0x03:      # TYPE_STRING
        return strings[data] if data < len(strings) else ("str#%d" % data)
    if atype == 0x12:      # TYPE_BOOLEAN
        return "true" if data else "false"
    if atype == 0x10:      # TYPE_INT_DEC
        return str(data)
    if raw and raw < len(strings) and strings[raw]:
        return strings[raw]
    return data


def scan(path, verbose=False):
    """返回该 APK 里所有挂了 LAUNCHER 的 Activity 名列表。"""
    with zipfile.ZipFile(path) as z:
        d = z.read("AndroidManifest.xml")
    print("  %s 的 AndroidManifest.xml: %d 字节" % (path, len(d)))

    # 第一遍：收集字符串池与资源映射
    strings, resmap = [], []
    off = 8
    while off + 8 <= len(d):
        ctype, hsize, csize = struct.unpack_from("<HHI", d, off)
        if csize < 8 or off + csize > len(d):
            break
        if ctype == 0x0001:
            strings, _ = parse_string_pool(d, off)
        elif ctype == 0x0180:
            resmap, _ = parse_res_map(d, off)
        off += csize

    # 第二遍：遍历节点，追踪 activity 上下文
    off = 8
    cur_activity = None
    stack = []
    findings = []
    while off + 8 <= len(d):
        ctype, hsize, csize = struct.unpack_from("<HHI", d, off)
        if csize < 8 or off + csize > len(d):
            break
        if ctype == 0x0102:                  # START_ELEMENT
            _ns, name = struct.unpack_from("<II", d, off + 16)
            acount = struct.unpack_from("<H", d, off + 28)[0]
            attr_base = off + 16 + 20
            tag = strings[name] if name < len(strings) else "?"
            attrs = {}
            for i in range(acount):
                a = attr_base + i * 20
                if a + 20 > off + csize:
                    break
                ans = struct.unpack_from("<I", d, a)[0]
                an = struct.unpack_from("<I", d, a + 4)[0]
                raw = struct.unpack_from("<I", d, a + 8)[0]
                atype = d[a + 15]
                data = struct.unpack_from("<I", d, a + 16)[0]
                attrs[attr_name(an, strings, resmap)] = attr_value(raw, data, atype, strings)
            stack.append(tag)
            if tag == "activity":
                cur_activity = attrs.get("name", "?")
                if verbose:
                    print("  activity: %s" % cur_activity)
            elif tag in ("action", "category"):
                if stack[-2:-1] == ["intent-filter"]:
                    val = attrs.get("name", "?")
                    if verbose:
                        print("      %s: %s" % (tag, val))
                    if "LAUNCHER" in str(val) and cur_activity:
                        findings.append(cur_activity)
        elif ctype == 0x0103:                # END_ELEMENT
            if stack:
                tag = stack.pop()
                if tag == "activity":
                    cur_activity = None
        off += csize

    seen = []
    for f in findings:
        if f not in seen:
            seen.append(f)
    return seen


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("-")]
    verbose = "-v" in sys.argv
    if not args:
        print("用法: python tools/apk_launcher.py <apk> [更多 apk] [-v]")
        return 2

    rc = 0
    for path in args:
        try:
            found = scan(path, verbose)
        except (OSError, KeyError, zipfile.BadZipFile) as e:
            print("  !! 读不了 %s: %s" % (path, e))
            rc = 1
            continue
        print()
        if found:
            print("  >>> 桌面入口（LAUNCHER）: %s" % ", ".join(found))
        else:
            print("  !! 没找到 LAUNCHER")
            rc = 1
    return rc


if __name__ == "__main__":
    sys.exit(main())
