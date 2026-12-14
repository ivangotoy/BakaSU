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
        k = re.fullmatch(r"\s*-\s*['\"]?([^'\"\s]+)['\"]?\s*", sub)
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
for kmi in $KMIS; do
    curl -fsS --connect-timeout 30 --max-time 120 --retry 3 -H "@$D/auth" \
        -H 'Accept: application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.manifest.v1+json' \
        -o "$D/manifest" "https://ghcr.io/v2/$REPO/manifests/$kmi-$REL" || die "no image $REPO:$kmi-$REL"
    # manager-ci.sh unpacks one image manifest (config + layers), not an index of platforms
    python3 -I -c 'import json,sys; m=json.load(open(sys.argv[1])); sys.exit(not (isinstance(m.get("config"), dict) and isinstance(m.get("layers"), list)))' \
        "$D/manifest" || die "$REPO:$kmi-$REL is not an image manifest"
    IMAGES+="$kmi@sha256:$(sha256sum < "$D/manifest" | cut -d' ' -f1)"$'\n'
done
printf 'DDK_RELEASE=%s\nDDK_REPO=%s\nDDK_IMAGES="\n%s"\n' "$REL" "$REPO" "$IMAGES"
