#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Upload an APK to a Gitee Release as an attachment, from a mainland-China network.

GitHub-hosted runners frequently fail to reach gitee.com's attach_files endpoint
(connection reset / timeout), so this script is meant to be run from the release
machine after the GitHub release is published:

    python scripts/gitee_attach.py --apk dist/taicang-english-player-2.0.apk \
        --tag v2.0 --repo artexlai/Taicang-English-Player \
        --token-file gitee_token.txt

Token resolution order: --token, env GITEE_TOKEN, --token-file (default
gitee_token.txt next to this script's parent directory). The token needs the
`projects` scope (gitee.com/profile/personal_access_tokens).
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

USER_AGENT = "taicang-gitee-attach/1.0"


def api_call(url, method="GET", data=None, headers=None, timeout=30):
    hdrs = {"User-Agent": USER_AGENT}
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read()
    except Exception as exc:  # noqa: BLE001
        return 0, str(exc).encode("utf-8", "replace")


def as_json(raw):
    try:
        return json.loads(raw.decode("utf-8", "replace"))
    except Exception:  # noqa: BLE001
        return None


def build_multipart(field_name, file_path):
    boundary = "----taicang" + uuid.uuid4().hex
    name = os.path.basename(file_path)
    with open(file_path, "rb") as fh:
        content = fh.read()
    chunks = [
        ("--%s\r\n" % boundary).encode(),
        ('Content-Disposition: form-data; name="%s"; filename="%s"\r\n' % (field_name, name)).encode(),
        b"Content-Type: application/vnd.android.package-archive\r\n\r\n",
        content,
        b"\r\n",
        ("--%s--\r\n" % boundary).encode(),
    ]
    return b"".join(chunks), "multipart/form-data; boundary=%s" % boundary


def resolve_token(args):
    if args.token:
        return args.token.strip()
    env = os.environ.get("GITEE_TOKEN", "").strip()
    if env:
        return env
    path = args.token_file
    if path and os.path.isfile(path):
        with open(path, "r", encoding="utf-8") as fh:
            return fh.read().strip()
    return ""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True)
    ap.add_argument("--tag", required=True, help="e.g. v2.0")
    ap.add_argument("--repo", default="artexlai/Taicang-English-Player")
    ap.add_argument("--name", default="", help="release title when creating (default: tag)")
    ap.add_argument("--body", default="自动同步自 GitHub Release")
    ap.add_argument("--token", default="")
    ap.add_argument("--token-file", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "gitee_token.txt"))
    ap.add_argument("--attempts", type=int, default=5)
    args = ap.parse_args()

    token = resolve_token(args)
    if not token:
        print("ERROR: no Gitee token (use --token / GITEE_TOKEN / --token-file)", file=sys.stderr)
        return 2
    if not os.path.isfile(args.apk):
        print("ERROR: apk not found: %s" % args.apk, file=sys.stderr)
        return 2
    asset_name = os.path.basename(args.apk)
    asset_size = os.path.getsize(args.apk)
    base = "https://gitee.com/api/v5/repos/" + args.repo

    code, raw = api_call("https://gitee.com/api/v5/user?access_token=" + urllib.parse.quote(token))
    user = (as_json(raw) or {}).get("login", "") if code == 200 else ""
    print("token owner: %s | repo: %s | tag: %s | asset: %s (%d bytes)" % (user or "?", args.repo, args.tag, asset_name, asset_size))
    if not user:
        print("ERROR: token invalid or gitee unreachable (HTTP %s)" % code, file=sys.stderr)
        return 1

    query = urllib.parse.urlencode({"access_token": token})
    code, raw = api_call("%s/releases/tags/%s?%s" % (base, urllib.parse.quote(args.tag), query))
    rel = as_json(raw) if code == 200 else None
    if not rel:
        print("release %s not found on Gitee (HTTP %s), creating..." % (args.tag, code))
        form = urllib.parse.urlencode({
            "access_token": token,
            "tag_name": args.tag,
            "name": args.name or args.tag,
            "body": args.body,
            "target_commitish": "main",
        }).encode()
        code, raw = api_call("%s/releases" % base, method="POST", data=form,
                             headers={"Content-Type": "application/x-www-form-urlencoded"})
        rel = as_json(raw) if code in (200, 201) else None
        if not rel:
            print("ERROR: create release failed (HTTP %s): %s" % (code, raw[:300].decode("utf-8", "replace")), file=sys.stderr)
            return 1
    rel_id = rel.get("id")
    print("gitee release id: %s" % rel_id)

    def list_assets():
        c, r = api_call("%s/releases/%s/attach_files?%s&per_page=100" % (base, rel_id, query))
        data = as_json(r) if c == 200 else None
        return data if isinstance(data, list) else []

    assets = list_assets()
    for a in assets:
        if a.get("name") == asset_name:
            print("asset already present on Gitee: %s (size %s)" % (asset_name, a.get("size")))
            return 0

    payload, ctype = build_multipart("file", args.apk)
    for attempt in range(1, args.attempts + 1):
        print("upload attempt %d/%d ..." % (attempt, args.attempts), flush=True)
        code, raw = api_call("%s/releases/%s/attach_files?%s" % (base, rel_id, query),
                             method="POST", data=payload, headers={"Content-Type": ctype}, timeout=180)
        text = raw[:200].decode("utf-8", "replace").replace("\n", " ")
        print("  -> HTTP %s %s" % (code, text), flush=True)
        if code in (200, 201):
            time.sleep(2)
            if any(a.get("name") == asset_name for a in list_assets()):
                print("OK: %s uploaded to Gitee release %s" % (asset_name, args.tag))
                return 0
            print("  upload returned %s but asset not listed yet, retrying..." % code)
        time.sleep(3)
    print("ERROR: failed to upload %s after %d attempts" % (asset_name, args.attempts), file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
