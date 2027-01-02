#!/usr/bin/env python
"""发版后一致性闸门：清单(update.json) 与四个下载源必须字节级一致，否则发版不算完成。

背景（2027-01-02 事故）：v2.3 发布时，本机编的包和 CI 编的包先后占用了同一个
`/download/taicang-english-player-2.3.apk`，而清单里的 sha256 更新有先后，
中间出现一段时间「清单 sha ≠ APK 实际 sha」。2.2 客户端下载到 100% 后按清单
校验 SHA-256，对不上就换下一个源，三个源全军覆没后只弹「请检查网络」。
这个脚本就是防止再带着这种状态对外宣布发版成功。

用法：
  python scripts/verify_release.py --version 2.3 \
      --sha256 93eb8893... --size 7280546
不传参数时从仓库根 update.json 读取期望值。
"""
import argparse
import hashlib
import json
import sys
import urllib.error
import urllib.request

UA = "TaicangEnglishPlayer"
MANIFESTS = [
    "https://blog.artex.work/download/update.json",
    "https://artex.work/download/update.json",
    "https://gitee.com/artexlai/Taicang-English-Player/raw/main/update.json",
    "https://raw.githubusercontent.com/Artexlai/Taicang-English-Player/main/update.json",
]


def fetch(url, timeout=30, headers=None):
    req = urllib.request.Request(url, headers=dict({"User-Agent": UA}, **(headers or {})))
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.status, r.read()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", help="如 2.3")
    ap.add_argument("--sha256", help="期望的 APK sha256")
    ap.add_argument("--size", type=int, help="期望的 APK 字节数")
    ap.add_argument("--manifest", default="update.json", help="本地清单路径（无参数时取期望值）")
    a = ap.parse_args()
    if not (a.version and a.sha256 and a.size):
        d = json.load(open(a.manifest, encoding="utf-8"))
        a.version, a.sha256, a.size = str(d["version"]), d["sha256"], int(d["size"])

    bad = []
    print(f"期望 v{a.version} size={a.size} sha256={a.sha256[:16]}…")
    for u in MANIFESTS:
        try:
            _, raw = fetch(u, timeout=12, headers={"Cache-Control": "no-cache"})
            j = json.loads(raw.decode("utf-8"))
            ok = (str(j.get("version")) == a.version
                  and j.get("sha256") == a.sha256 and int(j.get("size", -1)) == a.size)
            print(f"  [{'OK' if ok else 'BAD'}] 清单 {u} -> v{j.get('version')} "
                  f"size={j.get('size')} sha={str(j.get('sha256'))[:12]}…")
            if not ok:
                bad.append(u)
        except Exception as e:  # noqa: BLE001
            print(f"  [BAD] 清单 {u} -> {type(e).__name__}: {e}")
            bad.append(u)

    apk = f"taicang-english-player-{a.version}.apk"
    sources = [
        f"https://artex.work/download/{apk}",
        f"https://blog.artex.work/download/{apk}",
        f"https://gitee.com/artexlai/Taicang-English-Player/releases/download/v{a.version}/{apk}",
        f"https://github.com/Artexlai/Taicang-English-Player/releases/download/v{a.version}/{apk}",
    ]
    for u in sources:
        try:
            _, body = fetch(u, timeout=180)
            h = hashlib.sha256(body).hexdigest()
            ok = len(body) == a.size and h == a.sha256
            print(f"  [{'OK' if ok else 'BAD'}] 源   {u} -> {len(body)}B sha={h[:12]}…")
            if not ok:
                bad.append(u)
        except Exception as e:  # noqa: BLE001
            print(f"  [BAD] 源   {u} -> {type(e).__name__}: {e}")
            bad.append(u)

    if bad:
        print(f"\nFAIL：{len(bad)} 个渠道与期望不一致，先修好再对外说已发布：")
        for x in bad:
            print("  -", x)
        return 1
    print("\nPASS：四份清单 + 四个下载源全部与期望字节一致")
    return 0


if __name__ == "__main__":
    sys.exit(main())
