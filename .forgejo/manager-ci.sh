#!/usr/bin/env bash
# BakaSU fork: manager APK release pipeline (workflow: .forgejo/workflows/manager-release.yml).
#
#   manager-ci.sh build <workdir>       root in the job container: hands the tree to an
#                                       unprivileged user with a scrubbed environment and runs
#                                       build-user as that user, kills that user's processes, then
#                                       signs the APK with the fork key -> ./signed/manager.apk
#   manager-ci.sh build-user <workdir>  unprivileged: refuse when upstream main has commits that are
#                                       not in the built commit, build ksud (arm64), build the
#                                       release APK with Gradle, repack it with ksud and zipalign
#                                       it, unsigned -> $OUT/manager-unsigned.apk
#   manager-ci.sh sign <workdir>        $OUT/manager-unsigned.apk -> $OUT/manager.apk with the fork
#                                       key (checks without root; a release signs in build mode)
#   manager-ci.sh release <workdir>     forge token: draft release -> upload -> download back and
#                                       compare sha256 -> publish
#
# Only arm64-v8a is built and released (ksud for one target, no LKM, no ksuinit: for kernels
# with KernelSU built in). Upstream is merged and reviewed in main before a release, never by
# the release itself. The release step runs this script as fetched from the dispatched
# commit, never the copy in the build workspace. A failure before publish deletes the draft.
set -euo pipefail
export GIT_HTTP_LOW_SPEED_LIMIT="${GIT_HTTP_LOW_SPEED_LIMIT:-1024}" GIT_HTTP_LOW_SPEED_TIME="${GIT_HTTP_LOW_SPEED_TIME:-60}"

MODE="${1:?mode}"; WORK="$(cd "${2:?workdir}" && pwd)"
UPSTREAM_URL=https://github.com/Baka-SU/BakaSU.git
UPSTREAM_BRANCH=main
RUSTUP_VERSION=1.29.3
# sha256 of rustup-init $RUSTUP_VERSION x86_64-unknown-linux-gnu (static.rust-lang.org/.../rustup-init.sha256)
RUSTUP_INIT_SHA256=b1c8cb14e30889e7e2999e6b69e62d9e9b9ffc0f4df8180564d306d9680e6c55
RUST_TOOLCHAIN=nightly-2026-11-15
KSUD_TARGET=aarch64-linux-android
ABI=arm64-v8a
NDK_VERSION=29.0.14206865
BUILD_UID=1000
OUT="$WORK/.ci-out"

log() { printf '==> %s\n' "$*" >&2; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
sha() { sha256sum "$1" | cut -d' ' -f1; }
jget() { python3 -I -c 'import json,sys;d=json.load(sys.stdin)
for k in sys.argv[1].split("."): d=d[int(k)] if k.isdigit() else d[k]
print(d)' "$1"; }
build_tool() { printf '%s\n' "${ANDROID_HOME:-/opt/android-sdk}"/build-tools/*/"$1" | sort -V | tail -n1; }
# build results are data owned by the build user: regular files only, checked before use
regular() { [ -f "$1" ] && [ ! -L "$1" ] || die "$1 is not a regular file"; }
# as_build <command>: run as the build user with only PATH in the environment (as root), else as
# the caller (sign mode without root); used for read-only probes only
as_build() {
    if [ "$(id -u)" = 0 ]; then env -i PATH="$PATH" setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups "$@"
    else env -i PATH="$PATH" "$@"; fi
}
# snapshot_signer <dir>: copy the SDK's apksigner.jar into <dir> (a directory the build user
# cannot write) and print the copy's path. Refuses an SDK whose apksigner the build user can
# write (the runner mounts the SDK read-only); a probe that fails also refuses.
snapshot_signer() {
    local signer dir jar out
    signer="$(build_tool apksigner)"
    [ -e "$signer" ] || die "apksigner not found in ${ANDROID_HOME:-/opt/android-sdk}/build-tools"
    dir="$(dirname "$(readlink -f "$signer")")"
    jar="$dir/lib/apksigner.jar"
    [ -f "$jar" ] || die "$jar not found"
    out="$(as_build find "$dir/" -maxdepth 2 -writable -print -quit)" || die "cannot check who can write $dir"
    [ -z "$out" ] || die "the build user can write $dir: no signing with that apksigner"
    cp "$jar" "$1/apksigner.jar"
    log "apksigner.jar from $dir sha256 $(sha "$1/apksigner.jar")"
    printf '%s\n' "$1/apksigner.jar"
}
# sign_apk <apksigner.jar> <unsigned apk> <signed apk>: APK signature scheme v2 only (as upstream
# signs) with the fork key from SIGN_* shell variables; the passwords reach apksigner by
# environment (env: references), never argv. Runs no file of the build tree.
sign_apk() {
    local jar="$1" in="$2" out="$3" key rc=0
    key="$(umask 077; mktemp -d)"
    (umask 077; printf '%s' "$SIGN_KEYSTORE_B64" | base64 -d > "$key/key.p12") || rc=1
    [ "$rc" = 0 ] && { SIGN_STORE_PASSWORD="$SIGN_STORE_PASSWORD" SIGN_KEY_PASSWORD="$SIGN_KEY_PASSWORD" \
        java -jar "$jar" sign --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false \
        --v4-signing-enabled false --ks "$key/key.p12" --ks-key-alias "$SIGN_KEY_ALIAS" \
        --ks-pass env:SIGN_STORE_PASSWORD --key-pass env:SIGN_KEY_PASSWORD --out "$out" "$in" >&2 || rc=1; }
    rm -rf "$key"
    [ "$rc" = 0 ] || die "apksigner sign failed"
    java -jar "$jar" verify "$out" || die "apksigner verify failed"
}
need_sign_settings() {
    local v
    for v in SIGN_KEYSTORE_B64 SIGN_KEY_ALIAS SIGN_STORE_PASSWORD SIGN_KEY_PASSWORD; do
        [ -n "${!v:-}" ] || die "$v is not set"
    done
}

if [ "$MODE" = build-user ]; then
    cd "$WORK"
    BASE_SHA="${BASE_SHA:-$(git rev-parse HEAD)}"
    rm -rf "$OUT"; mkdir -p "$OUT"
    printf '.ci-out/\n.ci-home/\n/target/\n/dist/\n' >> .git/info/exclude
    git checkout -q -B main "$BASE_SHA"

    # upstream main and upstream's tags (versionName is `git describe --tags`; the clone has no
    # fork tags, so a fork release tag never becomes the next versionName)
    log "checking $UPSTREAM_URL $UPSTREAM_BRANCH"
    git fetch -q --no-tags "$UPSTREAM_URL" "+refs/heads/$UPSTREAM_BRANCH:refs/ci/upstream" "+refs/tags/*:refs/tags/*"
    UP_SHA="$(git rev-parse refs/ci/upstream)"
    # fork release tags (<version>-ciN) must never become the next versionName
    git tag -l '*-ci[0-9]*' | xargs -r git tag -d >/dev/null
    # upstream code is shipped only after it was merged and reviewed in main: no merge here
    git merge-base --is-ancestor "$UP_SHA" HEAD \
        || die "upstream has new commits: merge and review them in main first (upstream $UPSTREAM_BRANCH $UP_SHA)"
    SRC_SHA="$BASE_SHA"
    printf '%s\n%s\n' "$SRC_SHA" "$UP_SHA" > "$OUT/src"

    # Rust: pinned rustup + nightly in a mounted cache dir, never in the image
    RUST_HOME="${CI_RUST_HOME:-/ci/gradle/rust}"
    export RUSTUP_HOME="$RUST_HOME/rustup" CARGO_HOME="$RUST_HOME/cargo"
    export PATH="$CARGO_HOME/bin:$PATH"
    if ! "$CARGO_HOME/bin/rustup" --version >/dev/null 2>&1; then
        log "installing rustup $RUSTUP_VERSION into $RUST_HOME"
        mkdir -p "$RUST_HOME"
        curl -fsSL --proto '=https' --tlsv1.2 --connect-timeout 30 --max-time 600 -o "$RUST_HOME/rustup-init" \
            "https://static.rust-lang.org/rustup/archive/$RUSTUP_VERSION/x86_64-unknown-linux-gnu/rustup-init"
        # the toolchain it installs stays in the shared cache for later builds: run only the pinned bytes
        [ "$(sha "$RUST_HOME/rustup-init")" = "$RUSTUP_INIT_SHA256" ] \
            || { rm -f "$RUST_HOME/rustup-init"; die "rustup-init $RUSTUP_VERSION sha256 differs from the pinned one"; }
        chmod +x "$RUST_HOME/rustup-init"
        "$RUST_HOME/rustup-init" -y -q --no-modify-path --profile minimal --default-toolchain none
        rm -f "$RUST_HOME/rustup-init"
    fi
    rustup toolchain install "$RUST_TOOLCHAIN" --profile minimal >&2
    rustup target add --toolchain "$RUST_TOOLCHAIN" "$KSUD_TARGET" >&2

    # ksud (upstream .github/workflows/ksud.yml, without cargo-ndk: same NDK clang env)
    export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION"
    [ -d "$ANDROID_NDK_HOME" ] || die "NDK $NDK_VERSION not in $ANDROID_HOME/ndk"
    export LIBCLANG_PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/lib"
    # shellcheck source=/dev/null
    . .github/scripts/setup-rust-build.sh "$KSUD_TARGET" 26
    log "building ksud for $KSUD_TARGET with $RUST_TOOLCHAIN"
    (cd userspace/ksud && cargo "+$RUST_TOOLCHAIN" build --locked --release --target "$KSUD_TARGET" -Z trim-paths >&2)
    mkdir -p "target/$KSUD_TARGET/release"
    cp -f "userspace/ksud/target/$KSUD_TARGET/release/ksud" "target/$KSUD_TARGET/release/ksud"

    # manager APK (upstream build-manager.yml build-manager job)
    export GRADLE_USER_HOME="${GRADLE_USER_HOME:-/ci/gradle}"
    log "building the manager APK"
    (cd manager && chmod +x gradlew && ./gradlew --no-daemon assembleRelease -Pcommit="$SRC_SHA" >&2)
    d=manager/app/build/outputs/apk/release
    mapfile -t apks < <(find "$d" -maxdepth 1 -name "*-$ABI-release*.apk")
    [ "${#apks[@]}" = 1 ] || die "expected one $ABI release APK in $d, found ${#apks[@]}"
    find "$d" -maxdepth 1 -name '*.apk' ! -path "${apks[0]}" -delete

    # repack with ksud and zipalign (upstream build-manager.yml repack-manager job, without the
    # signing: root signs after this user's processes are gone)
    python3 -I .forgejo/repack.py "$WORK" "$ABI" "$OUT/manager-unsigned.apk" >&2
    log "built $OUT/manager-unsigned.apk sha256 $(sha "$OUT/manager-unsigned.apk")"
    exit 0
fi

if [ "$MODE" = sign ]; then
    need_sign_settings
    regular "$OUT/manager-unsigned.apk"
    SIGNER_DIR="$(umask 077; mktemp -d)"
    trap 'rm -rf "$SIGNER_DIR"' EXIT
    JAR="$(snapshot_signer "$SIGNER_DIR")"
    sign_apk "$JAR" "$OUT/manager-unsigned.apk" "$OUT/manager.apk"
    exit 0
fi

if [ "$MODE" = build ]; then
    : "${BASE_SHA:?}"
    need_sign_settings
    # the signing secrets stay shell variables of this root shell: no child inherits them
    export -n SIGN_KEYSTORE_B64 SIGN_KEY_ALIAS SIGN_STORE_PASSWORD SIGN_KEY_PASSWORD
    # the signed APK goes next to the workdir, in a directory the build user does not own
    JOB="$(pwd)" SIGNED="$(pwd)/signed"
    case "$SIGNED/" in "$WORK"/*) die "run build mode from outside $WORK" ;; esac
    # the signer is copied before the build: nothing the build runs can replace the copy
    SIGNER_DIR="$(umask 077; mktemp -d)"
    trap 'rm -rf "$SIGNER_DIR"' EXIT
    JAR="$(snapshot_signer "$SIGNER_DIR")"
    cd "$WORK"
    mkdir -p "$WORK/.ci-home"
    chown -R "$BUILD_UID:$BUILD_UID" "$WORK"
    log "building $BASE_SHA as uid $BUILD_UID"
    # The build user gets exactly the variables below (never the signing secrets): un-export
    # everything else, and let env(1) drop what bash cannot.
    (   keep=" PATH JAVA_HOME BASE_SHA GIT_HTTP_LOW_SPEED_LIMIT GIT_HTTP_LOW_SPEED_TIME "
        drop=()
        for v in $(compgen -e); do
            case "$keep" in *" $v "*) ;; *) export -n "${v?}" 2>/dev/null || drop+=(-u "$v") ;; esac
        done
        while IFS= read -r -d '' e; do
            [[ "${e%%=*}" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || drop+=(-u "${e%%=*}")
        done < "/proc/$BASHPID/environ"
        export PATH HOME="$WORK/.ci-home" LANG=C.UTF-8 GRADLE_USER_HOME=/ci/gradle \
            JAVA_HOME="${JAVA_HOME:-}" ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk
        exec env ${drop[@]+"${drop[@]}"} setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups \
            bash "$WORK/.forgejo/manager-ci.sh" build-user "$WORK"
    ) || die "build failed"
    # always through setpriv (never a bare kill): only the build uid's processes, empty environment
    env -i PATH="$PATH" setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups kill -9 -1 2>/dev/null || true
    log "build done, signing as $(id -un)"
    # from here on nothing in $WORK is run: its unsigned APK is copied out as data and signed
    cd "$JOB"
    [ -d "$OUT" ] && [ ! -L "$OUT" ] || die "$OUT is not a directory"
    regular "$OUT/manager-unsigned.apk"
    rm -rf "$SIGNED"; mkdir -m 0755 "$SIGNED"
    cp "$OUT/manager-unsigned.apk" "$SIGNED/unsigned.apk"
    sign_apk "$JAR" "$SIGNED/unsigned.apk" "$SIGNED/manager.apk"
    rm -f "$SIGNED/unsigned.apk"
    log "signed $SIGNED/manager.apk sha256 $(sha "$SIGNED/manager.apk")"
    exit 0
fi

[ "$MODE" = release ] || die "unknown mode $MODE"
: "${RELEASE_TOKEN:?}" "${RUN_NUMBER:?}" "${SERVER_URL:?}" "${REPOSITORY:?}" "${BASE_SHA:?}"
API="$SERVER_URL/api/v1/repos/$REPOSITORY"
# the token never goes into argv: curl reads the header from a 0600 file, git gets it through
# GIT_CONFIG_* environment variables
AUTH_DIR="$(mktemp -d)"
trap 'rm -rf "$AUTH_DIR"' EXIT
AUTH_H="$AUTH_DIR/header"
(umask 077; printf 'Authorization: token %s\n' "$RELEASE_TOKEN" > "$AUTH_H")
# only reads are retried: a retried POST/PATCH/DELETE can repeat a change the forge made
api() {
    local m="$1" p="$2" r=(); shift 2
    case "$m" in GET|HEAD) r=(--retry 3) ;; esac
    curl -sS --connect-timeout 30 --max-time 600 --fail-with-body ${r[@]+"${r[@]}"} -X "$m" -H "@$AUTH_H" "$@" "$API$p"
}
http_code() { curl -sS --connect-timeout 30 --max-time 600 -o /dev/null -w '%{http_code}' -H "@$AUTH_H" "$API$1"; }
git_auth() {
    (n="${GIT_CONFIG_COUNT:-0}"
     export GIT_CONFIG_COUNT=$((n + 1)) "GIT_CONFIG_KEY_$n=http.extraHeader" "GIT_CONFIG_VALUE_$n=Authorization: token $RELEASE_TOKEN"
     git "$@")
}

REL="$(pwd)/rel"
rm -rf "$REL"; mkdir -p "$REL"
git_auth clone -q --no-tags --branch main "$SERVER_URL/$REPOSITORY.git" "$REL/repo"
cd "$REL/repo"
git cat-file -e "$BASE_SHA^{commit}" || die "base $BASE_SHA not in main"
git merge-base --is-ancestor "$BASE_SHA" HEAD || die "base $BASE_SHA not in main"

# build results: src from the build user's $OUT (data, checked), the APK as root signed it
SIGNED="$(dirname "$REL")/signed"
[ -d "$OUT" ] && [ ! -L "$OUT" ] || die "$OUT is not a directory"
[ -d "$SIGNED" ] && [ ! -L "$SIGNED" ] || die "$SIGNED is not a directory"
regular "$OUT/src"; regular "$SIGNED/manager.apk"
{ read -r SRC_SHA; read -r UP_SHA; } < "$OUT/src"
[[ "$SRC_SHA" =~ ^[0-9a-f]{40}$ ]] || die "bad source sha"
[[ "$UP_SHA" =~ ^[0-9a-f]{40}$ ]] || die "bad upstream sha"
[ "$SRC_SHA" = "$BASE_SHA" ] || die "built sha $SRC_SHA is not the dispatched $BASE_SHA"
git fetch -q --no-tags "$UPSTREAM_URL" "$UPSTREAM_BRANCH"
git merge-base --is-ancestor "$UP_SHA" FETCH_HEAD || die "$UP_SHA is not on upstream $UPSTREAM_BRANCH"
git merge-base --is-ancestor "$UP_SHA" "$BASE_SHA" || die "upstream $UP_SHA is not in the dispatched commit"
APK_SRC="$REL/manager.apk"
cp "$SIGNED/manager.apk" "$APK_SRC"
chmod 0644 "$APK_SRC"

# version from the APK; signing certificate as the kernel reads it (first certificate of the
# first APK signature scheme v2 signer, kernel/manager/apk_sign.c): DER size and sha256
# the build user can write the SDK, so its aapt2 is build output too: it runs as the build user,
# with an empty environment (no release token), and reads the APK through its stdin
BADGING="$(setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups \
    env -i "$(build_tool aapt2)" dump badging /dev/stdin < "$APK_SRC" | sed -n 1p)"
VERSION_NAME="$(printf '%s' "$BADGING" | sed -n "s/.* versionName='\([^']*\)'.*/\1/p")"
VC="$(printf '%s' "$BADGING" | sed -n "s/.* versionCode='\([0-9]*\)'.*/\1/p")"
PKG="$(printf '%s' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
[ -n "$VERSION_NAME" ] && [ -n "$VC" ] && [ -n "$PKG" ] || die "cannot read package/version from the APK"
git show "$BASE_SHA:.forgejo/apk-cert.py" > "$AUTH_DIR/apk-cert.py"
read -r CERT_SIZE CERT_SHA < <(python3 -I "$AUTH_DIR/apk-cert.py" "$APK_SRC")
[[ "$CERT_SHA" =~ ^[0-9a-f]{64}$ ]] || die "cannot read the APK signing certificate"
# kernel/manager/apk_sign.c rejects a signing certificate larger than CERT_MAX_LENGTH (1024)
[ "$CERT_SIZE" -le 1024 ] || die "signing certificate is $CERT_SIZE bytes; the kernel accepts at most 1024"
APK_SHA="$(sha "$APK_SRC")"
TAG="$(printf '%s-ci%s' "${VERSION_NAME%%-ci[0-9]*}" "$RUN_NUMBER" | sed -E 's/[^A-Za-z0-9._-]+/-/g')"
APK_NAME="BakaSU-$TAG-$ABI.apk"
mv "$APK_SRC" "$REL/$APK_NAME"; APK="$REL/$APK_NAME"
log "version $VERSION_NAME versionCode $VC tag $TAG cert size $CERT_SIZE sha256 $CERT_SHA"

RELEASE_ID="" PUBLISHED=0
cleanup() {
    rc=$?
    if [ "$rc" -ne 0 ] && [ -n "$RELEASE_ID" ] && [ "$PUBLISHED" != 1 ]; then
        # a publish PATCH whose reply was lost may still have been applied: delete only a confirmed draft
        draft="$(api GET "/releases/$RELEASE_ID" | jget draft || true)"
        if [ "$draft" = True ]; then
            log "failure before publish: deleting draft release $RELEASE_ID"
            api DELETE "/releases/$RELEASE_ID" >/dev/null || true
        else
            log "failure: release $RELEASE_ID not deleted (draft state '${draft:-unreadable}'): check it by hand"
        fi
    fi
    rm -rf "$AUTH_DIR"
    exit "$rc"
}
trap cleanup EXIT

[ "$(http_code "/releases/tags/$TAG")" = 404 ] || die "release $TAG exists (or the check failed)"
[ "$(http_code "/tags/$TAG")" = 404 ] || die "tag $TAG exists (or the check failed)"
BODY="$(printf 'BakaSU manager %s (versionCode %s, package %s, %s only)\nBuilt by manager-release #%s from %s\nUpstream merged: Baka-SU/BakaSU@%s %s\n\nAPK sha256: %s  %s\nSigning certificate sha256: %s\nKernelSU dynamic manager signature: size %s (0x%x) hash %s' \
    "$VERSION_NAME" "$VC" "$PKG" "$ABI" "$RUN_NUMBER" "$SRC_SHA" "$UPSTREAM_BRANCH" "$UP_SHA" \
    "$APK_SHA" "$APK_NAME" "$CERT_SHA" "$CERT_SIZE" "$CERT_SIZE" "$CERT_SHA")"
REQ="$(python3 -I -c 'import json,sys;print(json.dumps({"tag_name":sys.argv[1],"target_commitish":"main","name":sys.argv[2],"body":sys.argv[3],"draft":True}))' "$TAG" "BakaSU $TAG" "$BODY")"
RELEASE_ID="$(api POST /releases -H 'Content-Type: application/json' -d "$REQ" | jget id)"
log "draft release $RELEASE_ID, uploading $APK_NAME"
ASSET_ID="$(api POST "/releases/$RELEASE_ID/assets?name=$APK_NAME" -F "attachment=@$APK" | jget id)"
ASSET_URL="$(api GET "/releases/$RELEASE_ID/assets/$ASSET_ID" | jget browser_download_url)"
# the token header goes to this forge only
case "$ASSET_URL" in "${SERVER_URL%/}"/*) ;; *) die "asset download URL is not on $SERVER_URL" ;; esac
log "downloading back $ASSET_URL"
curl -sSL --connect-timeout 30 --max-time 600 --fail-with-body -H "@$AUTH_H" -o "$REL/back.apk" "$ASSET_URL"
[ "$(sha "$REL/back.apk")" = "$APK_SHA" ] || die "downloaded asset sha256 differs"

# publish at the built commit
REQ="$(python3 -I -c 'import json,sys;print(json.dumps({"draft":False,"target_commitish":sys.argv[1]}))' "$SRC_SHA")"
api PATCH "/releases/$RELEASE_ID" -H 'Content-Type: application/json' -d "$REQ" >/dev/null
PUBLISHED=1
TAG_SHA="$(api GET "/tags/$TAG" | jget commit.sha)"
[ "$TAG_SHA" = "$SRC_SHA" ] || die "published tag $TAG points at $TAG_SHA, expected $SRC_SHA"
log "published $TAG: $APK_NAME sha256 $APK_SHA"
