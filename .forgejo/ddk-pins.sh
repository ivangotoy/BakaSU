#!/usr/bin/env bash
# ddk-pins.sh <ddk_release> [tree]: prints the DDK_RELEASE, DDK_REPO and DDK_IMAGES lines of
# .forgejo/manager-ci.sh for upstream's DDK images ghcr.io/ylarod/ddk-min:<kmi>-<ddk_release>,
# one per KMI of the tree's .github/workflows/build-lkm.yml, each pinned by the sha256 of its
# image manifest. A maintainer tool (the build never runs it): when upstream changes the
# ddk_release default of ddk-lkm.yml or the KMI list, prepare-user refuses the tree until these
# lines are replaced with its output.
set -euo pipefail
REPO=ylarod/ddk-min
die() { printf 'ddk-pins.sh: %s\n' "$*" >&2; exit 1; }
REL="${1:-}"
[[ "$REL" =~ ^[0-9]{8}$ ]] || die "usage: ddk-pins.sh <ddk_release (8 digits)> [tree]"
TREE="${2:-$(dirname "${BASH_SOURCE[0]}")/..}"
KMIS="$(python3 -I - "$TREE/.github/workflows/build-lkm.yml" <<'PY'
import re, sys
lines = open(sys.argv[1]).read().splitlines()
for i, line in enumerate(lines):
    m = re.fullmatch(r"(\s*)kmi:\s*", line)
    if not m:
        continue
    for sub in lines[i + 1:]:
        if sub.strip() and len(sub) - len(sub.lstrip()) <= len(m.group(1)):
            break
        k = re.fullmatch(r"\s*-\s*['\"]?([^'\"\s]+)['\"]?(?:\s+#.*)?\s*", sub)
        if k:
            if not re.fullmatch(r"[a-z0-9][a-z0-9.-]*", k.group(1)):
                sys.exit(f"bad kmi name {k.group(1)!r}")
            print(k.group(1))
    sys.exit(0)
sys.exit(f"{sys.argv[1]}: no kmi: block")
PY
)" || die "cannot read the KMI list of $TREE/.github/workflows/build-lkm.yml"
[ -n "$KMIS" ] || die "no KMI in $TREE/.github/workflows/build-lkm.yml"
D="$(mktemp -d)"
trap 'rm -rf "$D"' EXIT
TOKEN="$(curl -fsS --connect-timeout 30 --max-time 120 --retry 3 "https://ghcr.io/token?scope=repository:$REPO:pull" \
    | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["token"])')" || die "no ghcr.io pull token"
(umask 077; printf 'Authorization: Bearer %s\n' "$TOKEN" > "$D/auth")
IMAGES=""
MANIFEST='application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.manifest.v1+json'
INDEX='application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json'
for kmi in $KMIS; do
    curl -fsS --connect-timeout 30 --max-time 120 --retry 3 -H "@$D/auth" -H "Accept: $MANIFEST, $INDEX" \
        -o "$D/manifest" "https://ghcr.io/v2/$REPO/manifests/$kmi-$REL" || die "no image $REPO:$kmi-$REL"
    # manager-ci.sh unpacks one image manifest (config + layers): a tag that names an index of
    # platforms is pinned by the digest of its linux/amd64 image manifest, fetched by that digest
    inner="$(python3 -I -c 'import json,re,sys
m = json.load(open(sys.argv[1]))
if isinstance(m.get("config"), dict) and isinstance(m.get("layers"), list): sys.exit(0)
amd64 = [e for e in m.get("manifests") or [] if (e.get("platform") or {}).get("os") == "linux"
         and (e.get("platform") or {}).get("architecture") == "amd64"
         and e.get("mediaType") in ("application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json")]
if len(amd64) != 1 or not re.fullmatch(r"sha256:[0-9a-f]{64}", amd64[0].get("digest", "")): sys.exit(1)
print(amd64[0]["digest"])' "$D/manifest")" || die "$REPO:$kmi-$REL is neither an image manifest nor an index with one linux/amd64 image"
    if [ -n "$inner" ]; then
        curl -fsS --connect-timeout 30 --max-time 120 --retry 3 -H "@$D/auth" -H "Accept: $MANIFEST" \
            -o "$D/manifest" "https://ghcr.io/v2/$REPO/manifests/$inner" || die "no image $REPO@$inner ($kmi-$REL)"
        [ "sha256:$(sha256sum < "$D/manifest" | cut -d' ' -f1)" = "$inner" ] || die "$REPO@$inner: sha256 differs"
        python3 -I -c 'import json,sys; m=json.load(open(sys.argv[1])); sys.exit(not (isinstance(m.get("config"), dict) and isinstance(m.get("layers"), list)))' \
            "$D/manifest" || die "$REPO@$inner ($kmi-$REL) is not an image manifest"
    fi
    IMAGES+="$kmi@sha256:$(sha256sum < "$D/manifest" | cut -d' ' -f1)"$'\n'
done
printf 'DDK_RELEASE=%s\nDDK_REPO=%s\nDDK_IMAGES="\n%s"\n' "$REL" "$REPO" "$IMAGES"
