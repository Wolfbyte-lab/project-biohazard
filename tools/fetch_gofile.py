#!/usr/bin/env python3
"""Fetch a file from a public GoFile link from CI, without a premium account.

GoFile's API answers free/guest clients that send a static website token with
``{"status": "error-notPremium"}``. The real token is generated client-side by
https://gofile.io/js/wt.obf.js from the account token, the user agent and the
browser language, and the server recomputes it from the request headers. So:
mint a guest account, download the generator, run it under node with the same
user agent we then send, and reuse that token for the contents call and for the
download itself.

usage:
  python3 tools/fetch_gofile.py <code-or-https://gofile.io/d/CODE> <out-path> [--probe]

Nothing secret is involved: the guest account is minted at run time and thrown
away. Only the content code is needed.
"""
import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request

UA = ("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) "
      "Chrome/158.0.0.0 Safari/537.36")
LANG = "en-US"
API = "https://api.gofile.io"
WT_SCRIPT_URL = "https://gofile.io/js/wt.obf.js"

NODE_WT = r"""
import fs from 'fs';
Object.defineProperty(globalThis, "navigator", {
  value: { userAgent: process.env.GF_UA, language: process.env.GF_LANG,
           languages: [process.env.GF_LANG], platform: "Linux x86_64" },
  configurable: true, writable: true,
});
globalThis.window = globalThis;
globalThis.document = { cookie: "" };
globalThis.location = { hostname: "gofile.io", href: "https://gofile.io/" };
let src = fs.readFileSync(process.argv[2], "utf8");
src += "\n;try{globalThis.generateWT = generateWT;}catch(e){}";
eval(src);
if (typeof globalThis.generateWT !== "function") {
  console.error("generateWT missing from wt.obf.js");
  process.exit(3);
}
let token = globalThis.generateWT(process.argv[3]);
if (token && typeof token.then === "function") token = await token;
process.stdout.write(String(token));
"""


def request(url, headers=None, data=None, method=None, timeout=120, rng=None):
    hdrs = {"User-Agent": UA}
    hdrs.update(headers or {})
    if rng:
        hdrs["Range"] = rng
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    return urllib.request.urlopen(req, timeout=timeout)


def api_json(path, token, wt, extra_headers=None):
    headers = {
        "Authorization": "Bearer " + token,
        "X-Website-Token": wt,
        "X-BL": LANG,
    }
    headers.update(extra_headers or {})
    with request(API + path, headers=headers) as response:
        return json.loads(response.read().decode("utf-8"))


def mint_guest_token():
    with request(API + "/accounts", headers={"Content-Type": "application/json"},
                 data=b"", method="POST") as response:
        payload = json.loads(response.read().decode("utf-8"))
    if payload.get("status") != "ok":
        raise SystemExit("guest account failed: " + json.dumps(payload)[:300])
    return payload["data"]["token"]


def website_token(token):
    with tempfile.TemporaryDirectory() as tmp:
        generator = os.path.join(tmp, "wt.obf.js")
        with request(WT_SCRIPT_URL) as response:
            with open(generator, "wb") as handle:
                handle.write(response.read())
        script = os.path.join(tmp, "wt.mjs")
        with open(script, "w", encoding="utf-8") as handle:
            handle.write(NODE_WT)
        env = dict(os.environ, GF_UA=UA, GF_LANG=LANG)
        done = subprocess.run(["node", script, generator, token],
                              capture_output=True, text=True, env=env, timeout=120)
    if done.returncode != 0:
        raise SystemExit("website token failed: " + (done.stderr or "").strip()[:400])
    wt = done.stdout.strip()
    if len(wt) < 32:
        raise SystemExit("website token looks wrong: " + wt[:80])
    return wt


def pick_file(payload):
    data = payload.get("data") or {}
    if data.get("type") == "file":
        return data
    children = data.get("children") or {}
    files = [child for child in children.values() if child.get("type") == "file"]
    if not files:
        raise SystemExit("no file inside content: " + json.dumps(data)[:300])
    files.sort(key=lambda child: child.get("size") or 0, reverse=True)
    return files[0]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("code")
    parser.add_argument("out")
    parser.add_argument("--probe", action="store_true",
                        help="only fetch the first 4 KiB and print its magic bytes")
    args = parser.parse_args()

    code = args.code.rstrip("/").split("/")[-1]
    token = mint_guest_token()
    wt = website_token(token)
    payload = api_json(
        "/contents/%s?page=1&pageSize=100&sortField=name&sortDirection=1" % code,
        token, wt)
    if payload.get("status") != "ok":
        raise SystemExit("contents failed: " + json.dumps(payload)[:300])
    entry = pick_file(payload)
    name = entry.get("name") or "download.bin"
    size = entry.get("size")
    md5 = entry.get("md5")
    servers = entry.get("servers") or []
    if not servers:
        raise SystemExit("no download server listed for " + name)
    url = "https://%s.gofile.io/download/web/%s/%s" % (servers[0], entry["id"], name)
    print("file: %s" % name)
    print("size: %s bytes" % size)
    print("md5 (from GoFile): %s" % md5)
    print("server: %s" % servers[0])

    headers = {"Cookie": "accountToken=" + token, "X-Website-Token": wt, "X-BL": LANG}
    if args.probe:
        with request(url, headers=headers, rng="bytes=0-4095") as response:
            head = response.read()
        print("probe: %d bytes, magic %r" % (len(head), head[:2]))
        return 0 if head[:2] == b"MZ" else 1

    digest = hashlib.md5()
    written = 0
    with request(url, headers=headers, timeout=1800) as response:
        with open(args.out, "wb") as handle:
            while True:
                chunk = response.read(1 << 20)
                if not chunk:
                    break
                handle.write(chunk)
                digest.update(chunk)
                written += len(chunk)
                if written % (32 << 20) < (1 << 20):
                    print("  ... %d/%s bytes" % (written, size), flush=True)
    print("downloaded: %d bytes -> %s" % (written, args.out))
    print("md5 (local): %s" % digest.hexdigest())
    if size and written != size:
        raise SystemExit("size mismatch: got %d, expected %s" % (written, size))
    if md5 and digest.hexdigest() != md5:
        raise SystemExit("md5 mismatch: got %s, expected %s" % (digest.hexdigest(), md5))
    print("md5 verified against GoFile")
    return 0


if __name__ == "__main__":
    sys.exit(main())
