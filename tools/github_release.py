#!/usr/bin/env python3
"""Create (or update) a GitHub release and upload files to it. Standard library only.

    GITHUB_TOKEN=... tools/github_release.py --repo WhirlingBits/openhab-binding-wbsmarthome \
        --tag v1.1.0 --notes "..." target/org.openhab.binding.wbsmarthome-1.1.0.jar addons.json

The tag must exist on GitHub (pushed before). Files of the same name in an existing release are replaced.
GITHUB_API (default https://api.github.com) is only changed for tests.
"""

from __future__ import annotations

import argparse
import json
import mimetypes
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


def request(method: str, url: str, token: str, body: bytes | None = None, content_type: str = "application/json"):
    req = urllib.request.Request(url, data=body, method=method)
    req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    if body is not None:
        req.add_header("Content-Type", content_type)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            data = resp.read()
            return resp.status, json.loads(data) if data else None
    except urllib.error.HTTPError as err:
        data = err.read()
        try:
            return err.code, json.loads(data) if data else None
        except ValueError:
            return err.code, None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--repo", required=True, help="owner/name")
    parser.add_argument("--tag", required=True)
    parser.add_argument("--name", help="release title (default: the tag)")
    parser.add_argument("--notes", default="", help="release notes (markdown)")
    parser.add_argument("files", nargs="+", type=Path)
    args = parser.parse_args()

    token = os.environ.get("GITHUB_TOKEN")
    if not token:
        raise SystemExit("GITHUB_TOKEN is not set")
    api = os.environ.get("GITHUB_API", "https://api.github.com").rstrip("/")
    repo = args.repo

    status, release = request("GET", f"{api}/repos/{repo}/releases/tags/{urllib.parse.quote(args.tag)}", token)
    if status == 404:
        body = json.dumps({"tag_name": args.tag, "name": args.name or args.tag, "body": args.notes,
                           "make_latest": "true"}).encode()
        status, release = request("POST", f"{api}/repos/{repo}/releases", token, body)
        if status != 201:
            raise SystemExit(f"creating the release failed: HTTP {status} {release}")
        print(f"created release {args.tag}")
    elif status != 200:
        raise SystemExit(f"reading the release failed: HTTP {status} {release}")
    else:
        print(f"release {args.tag} exists, updating its files")

    existing = {a["name"]: a["id"] for a in release.get("assets", [])}
    upload = release["upload_url"].split("{", 1)[0]
    for path in args.files:
        name = path.name
        if name in existing:
            status, _ = request("DELETE", f"{api}/repos/{repo}/releases/assets/{existing[name]}", token)
            if status != 204:
                raise SystemExit(f"replacing {name} failed: HTTP {status}")
        ctype = "application/json" if name.endswith(".json") else (
            mimetypes.guess_type(name)[0] or "application/octet-stream")
        status, asset = request("POST", f"{upload}?name={urllib.parse.quote(name)}", token, path.read_bytes(), ctype)
        if status != 201:
            raise SystemExit(f"uploading {name} failed: HTTP {status} {asset}")
        print(f"uploaded {name}: {asset.get('browser_download_url')}")


if __name__ == "__main__":
    sys.exit(main())
