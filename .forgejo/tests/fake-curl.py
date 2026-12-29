#!/usr/bin/env python3
"""Test stub for curl: a fake Forgejo release API kept in files under $FAKE_FORGE.

Understands the curl calls of .forgejo/manager-ci.sh and .forgejo/ddk-pins.sh (-X, -H, -d, -F name=@file, -o, -w,
--fail-with-body, -f, --retry, -L). Every call is appended to $FAKE_FORGE/argv.log (one JSON list per line).
State: releases.json, tags.json, assets/<id>. Fault injection (environment):
  FAKE_FAIL="<METHOD> <path suffix>"        fail that request before it is applied
  FAKE_LOSE_REPLY="<METHOD> <path suffix>"  apply that request, then fail as if the reply was lost
  FAKE_BUSY="<METHOD> <path suffix>"        the first such request that would succeed gets a 502 page instead;
                                            with --retry the next try is answered (what the failed try wrote
                                            stays on stdout, a file named by -o starts again)
  FAKE_CORRUPT_DOWNLOAD=1                   attachment downloads return other bytes
  FAKE_ASSET_URL=<url>                      browser_download_url to report
  FAKE_RUSTUP_INIT=<file>                   bytes served for a static.rust-lang.org download
  FAKE_GHCR=<dir>                           ghcr.io registry: token, manifests and blobs by sha256
  FAKE_GHCR_CORRUPT=<sha256 hex>            that registry blob is served with other bytes
  FAKE_GHCR_TAGS=<dir>                      manifests by tag: <dir>/<tag> holds the sha256 hex of one in $FAKE_GHCR"""
import json
import os
import re
import sys

forge = os.environ["FAKE_FORGE"]
argv = sys.argv[1:]
os.makedirs(forge, exist_ok=True)
with open(os.path.join(forge, "argv.log"), "a") as f:
    f.write(json.dumps(argv) + "\n")


def load(name, default):
    p = os.path.join(forge, name)
    return json.load(open(p)) if os.path.exists(p) else default


def save(name, value):
    json.dump(value, open(os.path.join(forge, name), "w"))


method, headers, data, form, out, wfmt, fail_body, fail, retry = "GET", [], None, None, None, None, False, False, 0
url, i = None, 0
while i < len(argv):
    a = argv[i]
    if a in ("-X", "-H", "-d", "-F", "-o", "-w", "--connect-timeout", "--max-time", "--retry"):
        v = argv[i + 1]
        i += 2
        if a == "-X":
            method = v
        elif a == "-H":
            headers.append(v)
        elif a == "-d":
            data = v
        elif a == "-F":
            form = v
        elif a == "-o":
            out = v
        elif a == "-w":
            wfmt = v
        elif a == "--retry":
            retry = int(v)
        continue
    if a == "--fail-with-body":
        fail_body = True
    elif a == "--fail" or re.fullmatch(r"-[A-Za-z]*f[A-Za-z]*", a):
        fail = True
    elif not a.startswith("-"):
        url = a
    i += 1

server = os.environ["FAKE_SERVER_URL"]
if (url or "").startswith("https://static.rust-lang.org/"):  # rustup-init download: $FAKE_RUSTUP_INIT bytes
    open(out, "wb").write(open(os.environ["FAKE_RUSTUP_INIT"], "rb").read())
    sys.exit(0)
if (url or "").startswith("https://ghcr.io/"):  # fake registry: blobs named by sha256 in $FAKE_GHCR
    if url.startswith("https://ghcr.io/token?"):
        sys.stdout.write(json.dumps({"token": "ghcr-fixture"}))
        sys.exit(0)
    bearer = [line for h in headers if h.startswith("@") for line in open(h[1:])]
    m = re.fullmatch(r"https://ghcr\.io/v2/[^/]+/[^/]+/(manifests|blobs)/sha256:([0-9a-f]{64})", url)
    t = re.fullmatch(r"https://ghcr\.io/v2/[^/]+/[^/]+/manifests/([A-Za-z0-9._-]+)", url)
    if bearer != ["Authorization: Bearer ghcr-fixture\n"] or not (m or t):
        sys.stderr.write("fake-curl: bad ghcr request\n")
        sys.exit(22)
    if m:
        digest = m.group(2)
    else:
        tag = os.path.join(os.environ.get("FAKE_GHCR_TAGS", "/nonexistent"), t.group(1))
        if not os.path.exists(tag):
            sys.exit(22)
        digest = open(tag).read().strip()
    p = os.path.join(os.environ["FAKE_GHCR"], digest)
    if not os.path.exists(p):
        sys.exit(22)
    body = open(p, "rb").read()
    if os.environ.get("FAKE_GHCR_CORRUPT") == digest:
        body = b"other" + body
    open(out, "wb").write(body)
    sys.exit(0)
auth = None
for h in headers:
    if h.startswith("@"):
        for line in open(h[1:]):
            if line.lower().startswith("authorization:"):
                auth = line.split(":", 1)[1].strip()
if auth != "token " + os.environ["FAKE_TOKEN"]:
    sys.stderr.write("fake-curl: missing or wrong authorization header\n")
    sys.exit(22)


def reply(code, body=b""):
    if isinstance(body, (dict, list)):
        body = json.dumps(body).encode()
    if fail and code >= 400:
        body = b""
    if out and out not in ("/dev/null", "-"):
        open(out, "wb").write(body)
    elif out != "/dev/null":
        sys.stdout.buffer.write(body)
    if code == 502 and retry:
        return
    if wfmt:
        sys.stdout.write(wfmt.replace("%{http_code}", str(code)))
    sys.exit(22 if (fail_body or fail) and code >= 400 else 0)


def fault(var):
    spec = os.environ.get(var, "")
    if not spec:
        return False
    m, _, suffix = spec.partition(" ")
    return m == method and path.split("?")[0].endswith(suffix)


releases, tags = load("releases.json", {}), load("tags.json", {})
if url.startswith(server + "/") and "/api/v1/" not in url:  # attachment download: .../<asset id>
    path = url[len(server):]
    aid = url.rsplit("/", 1)[1]
    body = open(os.path.join(forge, "assets", aid), "rb").read()
    reply(200, b"corrupt" + body if os.environ.get("FAKE_CORRUPT_DOWNLOAD") else body)
m = re.match(re.escape(server) + r"/api/v1/repos/[^/]+/[^/]+(/.*)$", url or "")
if not m:
    reply(404)
path = m.group(1)
if fault("FAKE_FAIL"):
    sys.exit(28)
lose = fault("FAKE_LOSE_REPLY")

route = path.split("?")[0].split("/")[1:]
code, body = 404, {"message": "not found"}
if route[:2] == ["releases", "tags"] and method == "GET":
    hit = [r for r in releases.values() if r["tag_name"] == route[2]]
    code, body = (200, hit[0]) if hit else (404, body)
elif route == ["tags", route[-1]] and method == "GET":
    if route[1] in tags:
        code, body = 200, {"name": route[1], "commit": {"sha": tags[route[1]]}}
elif route[:2] == ["releases", "tags"] and method == "DELETE":
    hit = [k for k, r in releases.items() if r["tag_name"] == route[2]]
    if hit:
        del releases[hit[0]]
        code, body = 204, b""
elif route == ["releases"] and method == "GET":  # newest first, 30 a page, at most 50
    query = dict(re.findall(r"[?&]([^=&]+)=([^&]*)", path))
    limit, page = min(int(query.get("limit", 30)), 50), int(query.get("page", 1))
    draft = {"true": True, "false": False}.get(query.get("draft"))
    listed = [r for r in reversed(list(releases.values())) if draft is None or r["draft"] == draft]
    code, body = 200, listed[(page - 1) * limit:page * limit]
elif route == ["releases"] and method == "POST":
    req = json.loads(data)
    rid = str(len(releases) + 7)
    releases[rid] = dict(req, id=int(rid))
    code, body = 201, releases[rid]
elif len(route) == 2 and route[0] == "releases" and route[1] in releases:
    rid = route[1]
    if method == "GET":
        code, body = 200, releases[rid]
    elif method == "PATCH":
        req = json.loads(data)
        releases[rid].update(req)
        if not releases[rid]["draft"]:
            tags[releases[rid]["tag_name"]] = os.environ.get("FAKE_TAG_SHA", req["target_commitish"])
        code, body = 200, releases[rid]
    elif method == "DELETE":
        del releases[rid]
        code, body = 204, b""
elif len(route) == 3 and route[0] == "releases" and route[2] == "assets" and method == "POST":
    name, _, src = form.partition("=@")
    aid = "a" + route[1]
    os.makedirs(os.path.join(forge, "assets"), exist_ok=True)
    open(os.path.join(forge, "assets", aid), "wb").write(open(src, "rb").read())
    releases[route[1]]["asset"] = re.sub(r".*[?&]name=", "", path)
    code, body = 201, {"id": 3}
elif route[:2] == ["releases", route[1]] and route[2:4] == ["assets", "3"] and method == "GET":
    url_ = os.environ.get("FAKE_ASSET_URL", server + "/attachments/a" + route[1])
    code, body = 200, {"id": 3, "browser_download_url": url_}
if code < 400 and fault("FAKE_BUSY") and not os.path.exists(os.path.join(forge, "was-busy")):
    save("was-busy", True)
    reply(502, b"<html><h1>502 Bad Gateway</h1></html>\n")  # nothing is saved; comes back only with --retry
save("releases.json", releases)
save("tags.json", tags)
if lose:
    sys.exit(52)
reply(code, body)
