#!/usr/bin/env bash
# BakaSU fork: manager APK release pipeline (workflow: .forgejo/workflows/manager-release.yml).
#
#   manager-ci.sh build <workdir>       root in the job container: hands the tree to an
#                                       unprivileged user with a scrubbed environment, runs
#                                       prepare-user as that user, builds kernelsu.ko for every KMI
#                                       in its DDK image (unpacked by root, built by that user in a
#                                       chroot), runs build-user as that user, kills that user's
#                                       processes, then signs the APK with the fork key
#                                       -> ./signed/manager.apk
#   manager-ci.sh prepare-user <workdir> unprivileged: refuse when upstream's DDK workflows no
#                                       longer match the DDK pins or upstream main has commits
#                                       that are not in the built commit (listed), fetch the
#                                       pinned DDK images into the cache
#   manager-ci.sh build-user <workdir>  unprivileged: build ksuinit and ksud (arm64, with ksuinit
#                                       and the kernelsu.ko of every KMI embedded), build the release
#                                       APK with Gradle, repack it with ksud and zipalign it,
#                                       unsigned -> $OUT/manager-unsigned.apk
#   manager-ci.sh sign <workdir>        $OUT/manager-unsigned.apk -> $OUT/manager.apk with the fork
#                                       key (checks without root; a release signs in build mode)
#   manager-ci.sh release <workdir>     forge token: refuse an APK whose certificate is not
#                                       MANAGER_CERT_*, draft release (its body lists the commits
#                                       since the previous fork release) -> upload -> download
#                                       back and compare sha256 -> publish
#
# Only arm64-v8a is built and released: ksud for one target, with ksuinit and an arm64
# kernelsu.ko for every KMI of upstream build-lkm.yml embedded (LKM patching of boot/init_boot
# images, also after an OTA); the modules accept the manager signed with the fork key. Upstream
# is merged and reviewed in main before a release, never by the release itself. The release step
# runs this script as fetched from the dispatched commit, never the copy in the build workspace.
# A failure before publish deletes the draft; a killed run, or one whose request to
# find, read or delete the draft fails, leaves it. docs/FORK.md describes the releases for users.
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
NDK_VERSION=30.0.16248370
BUILD_UID=1000
OUT="$WORK/.ci-out"
# kernelsu.ko: upstream ddk-lkm.yml (arm64, ddk_release $DDK_RELEASE) for every KMI of build-lkm.yml,
# in ghcr.io/ylarod/ddk-min:<kmi>-$DDK_RELEASE pinned by manifest digest; prepare-user refuses a tree
# whose ddk-lkm.yml default or build-lkm.yml KMI list differs from these pins (ddk_check)
DDK_RELEASE=20261202
DDK_REPO=ylarod/ddk-min
DDK_IMAGES="
android12-5.10@sha256:272ada1e61c525116032246df2a790d1ccec1804b7a9e0b09203c5e650dcb78e
android13-5.10@sha256:e5ce038ba38408ad26aae1f2622cfb44dfbf6634b025bf197aa08beac0794f5b
android13-5.15@sha256:9e68cd9fcab748584755d31ba88ef134efc938dbde17f258c2652315f6cd81cd
android14-5.15@sha256:bbf697a8fe995704268eef710921c9d2ea4f146954690d7ea97887f3a4014a6a
android14-6.1@sha256:1dd6ac340b627a90a4031d6d0df6b129d8cc949b139fb56032c898f023d3d5d3
android15-6.6@sha256:51159bc935c75a282fc65bc87e02f16bd098d1cdf55dc558c4fdd0fcf7a132e2
android16-6.12@sha256:fd3ec5cc71d7f2716212e9df8d5674a9afe68fb769282fcac87b83f207f949ee
android17-6.18-kg5@sha256:fb8b66200bf402cf65a751060fc1aa29524b9fa8840feef16c7b196a4f3f0e6e
android17-6.18-kg6@sha256:30c56ca15c394c795128f27facde2f14025382ec87fe071536b14b4660a15d27
"
# image layers are cached here between runs (the runner mounts /ci/gradle)
DDK_CACHE="${CI_DDK_CACHE:-/ci/gradle/ddk}"
# the fork manager's signing certificate as kernel/manager/apk_sign.c checks it (DER size, sha256;
# the release body prints the same values): the modules accept a manager signed with it
MANAGER_CERT_SIZE=725
MANAGER_CERT_SHA256=572983b8a1be2134c6768f6505109ebe45f0796d78004a700c6d321c41e0efc8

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
# the caller (sign mode without root); used for probes and copies root must not make itself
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
# ddk_parts <manifest file> <digest>: the config digest and the layer digests of a cached image
# manifest, after checking that the file has that digest
ddk_parts() {
    python3 -I -c 'import hashlib,json,re,sys
b = open(sys.argv[1], "rb").read()
if "sha256:" + hashlib.sha256(b).hexdigest() != sys.argv[2]: sys.exit(f"manifest {sys.argv[2]} differs")
m = json.loads(b)
for d in [m["config"]["digest"]] + [l["digest"] for l in m["layers"]]:
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", d): sys.exit(f"bad digest in {sys.argv[2]}")
    print(d)' "$1" "$2"
}
# ddk_check: (build user, in the tree) the pins are what upstream's DDK workflows build: the
# ddk_release default of ddk-lkm.yml and the kmi list of build-lkm.yml's matrix
ddk_check() {
    python3 -I - "$DDK_RELEASE" "$DDK_IMAGES" .github/workflows/ddk-lkm.yml .github/workflows/build-lkm.yml <<'PY' \
        || die "the DDK pins (DDK_RELEASE, DDK_IMAGES in .forgejo/manager-ci.sh) do not match upstream's DDK workflows: update them (.forgejo/ddk-pins.sh <ddk_release> prints them)"
import re, sys
rel, images, ddk, lkm = sys.argv[1:5]
def block(path, key):
    lines = open(path).read().splitlines()
    for i, line in enumerate(lines):
        m = re.fullmatch(r"(\s*)" + key + r":\s*", line)
        if m:
            out = []
            for sub in lines[i + 1:]:
                if sub.strip() and len(sub) - len(sub.lstrip()) <= len(m.group(1)):
                    break
                out.append(sub)
            return out
    sys.exit(f"{path}: no {key}: block")
def values(lines, pattern):
    return [m.group(1) for m in (re.fullmatch(pattern, line) for line in lines) if m]
up_rel = values(block(ddk, "ddk_release"), r"\s*default:\s*['\"]?([^'\"\s]+)['\"]?\s*")
up_kmis = sorted(values(block(lkm, "kmi"), r"\s*-\s*['\"]?([^'\"\s]+)['\"]?(?:\s+#.*)?\s*"))
pinned = sorted(e.split("@")[0] for e in images.split())
bad = False
if up_rel != [rel]:
    print(f"{ddk}: ddk_release default {' '.join(up_rel) or '(none)'}, pinned {rel}", file=sys.stderr)
    bad = True
if up_kmis != pinned:
    print(f"{lkm}: kmi {' '.join(up_kmis) or '(none)'}, pinned {' '.join(pinned)}", file=sys.stderr)
    bad = True
sys.exit(bad)
PY
}
# ddk_fetch: (build user) every pinned DDK image (manifest, config, layers) into $DDK_CACHE, each
# file checked against its digest; files already there with the right digest are kept
ddk_fetch() {
    local e digest d parts token hdr
    mkdir -p "$DDK_CACHE"
    token="$(curl -fsS --connect-timeout 30 --max-time 120 --retry 3 \
        "https://ghcr.io/token?scope=repository:$DDK_REPO:pull" | jget token)" || die "no ghcr.io pull token"
    hdr="$(umask 077; mktemp)"
    (umask 077; printf 'Authorization: Bearer %s\n' "$token" > "$hdr")
    for e in $DDK_IMAGES; do
        digest="${e#*@}"
        ddk_blob "$hdr" manifests "$digest"
        parts="$(ddk_parts "$DDK_CACHE/${digest#sha256:}" "$digest")" || die "bad manifest $digest"
        for d in $parts; do ddk_blob "$hdr" blobs "$d"; done
    done
    rm -f "$hdr"
}
ddk_blob() { # ddk_blob <header file> <manifests|blobs> <digest>
    local f="$DDK_CACHE/${3#sha256:}"
    [ -f "$f" ] && [ "$(sha "$f")" = "${3#sha256:}" ] && return 0
    log "fetching $DDK_REPO $2 $3"
    curl -fsSL --connect-timeout 30 --max-time 3600 --retry 3 -H "@$1" -o "$f.part" \
        -H 'Accept: application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json' \
        "https://ghcr.io/v2/$DDK_REPO/$2/$3"
    [ "$(sha "$f.part")" = "${3#sha256:}" ] || { rm -f "$f.part"; die "$DDK_REPO $3: sha256 differs"; }
    mv -f "$f.part" "$f"
}
# ddk_rootfs <manifest digest> <dir> <env file>: (root) unpack the cached image into <dir> (modes
# and owners kept, as docker does) and write its environment (NUL-separated) to <env file>. The
# cache belongs to the build user: every file is hashed in the same read that unpacks it. Refused
# (the pinned images have none): absolute or .. paths, a path or hard link through a symlink,
# device nodes, whiteouts.
ddk_rootfs() {
    python3 -I -c 'import hashlib,json,os,re,sys,tarfile
cache, digest, root, envf = sys.argv[1:5]
def path(d):
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", d): sys.exit(f"bad digest {d}")
    return os.path.join(cache, d[7:])
def verified(d):
    b = open(path(d), "rb").read()
    if hashlib.sha256(b).hexdigest() != d[7:]: sys.exit(f"{d}: sha256 differs")
    return b
def inside(d, name):
    n = os.path.normpath(name)
    if n.startswith(("/", "..")): sys.exit(f"{d}: {name} leaves the image")
    parts = n.split("/")
    for i in range(1, len(parts)):
        if os.path.islink(os.path.join(root, *parts[:i])): sys.exit(f"{d}: {name} goes through a symlink")
    return os.path.join(root, n)
class Hashed:
    def __init__(self, f): self.f, self.h = f, hashlib.sha256()
    def read(self, n=-1):
        b = self.f.read(n); self.h.update(b); return b
m = json.loads(verified(digest))
env = json.loads(verified(m["config"]["digest"]))["config"].get("Env") or []
for layer in m["layers"]:
    d = layer["digest"]
    with open(path(d), "rb") as f:
        r = Hashed(f)
        with tarfile.open(fileobj=r, mode="r|gz") as t:
            for x in t:
                target = inside(d, x.name)
                if x.islnk(): inside(d, x.linkname)
                if os.path.basename(x.name).startswith(".wh.") or x.ischr() or x.isblk() or x.isfifo():
                    sys.exit(f"{d}: {x.name}: whiteouts and device nodes are not supported")
                # a member replaces a file or symlink of a lower layer (never writes through it)
                if os.path.islink(target) or (os.path.lexists(target) and not os.path.isdir(target)): os.unlink(target)
                t.extract(x, root, filter="fully_trusted", numeric_owner=True)
        while r.read(1 << 20): pass
        if r.h.hexdigest() != d[7:]: sys.exit(f"{d}: sha256 differs")
with open(envf, "w") as o:
    for e in env: o.write(e + "\0")' "$DDK_CACHE" "$1" "$2" "$3"
}
# lkm_build <kmi> <manifest digest>: (root) kernelsu.ko for <kmi> as upstream ddk-lkm.yml builds it,
# accepting the fork manager -> $WORK/userspace/ksud/bin/aarch64/<kmi>_kernelsu.ko. Root unpacks
# the image and adds /dev nodes; the tree goes in, the build runs (chroot, image environment) and
# the module comes out as the build user. Root never writes into $WORK.
lkm_build() {
    local kmi="$1" R="$DDK_DIR/rootfs" env=()
    log "building kernelsu.ko for $kmi in $DDK_REPO@$2"
    rm -rf "$R"; mkdir -m 0755 "$R"
    ddk_rootfs "$2" "$R" "$DDK_DIR/env" || die "cannot unpack $DDK_REPO@$2"
    mapfile -d '' -t env < "$DDK_DIR/env"
    [ -d "$R/dev" ] && [ ! -L "$R/dev" ] || mkdir -m 0755 "$R/dev"
    rm -f "$R/dev/null" "$R/dev/zero" "$R/dev/urandom"
    { mknod -m 0666 "$R/dev/null" c 1 3 && mknod -m 0666 "$R/dev/zero" c 1 5 && mknod -m 0666 "$R/dev/urandom" c 1 9; } \
        || die "cannot create /dev nodes in the $kmi image"
    mkdir -m 0755 "$R/build"; chown "$BUILD_UID:$BUILD_UID" "$R/build"
    as_build cp -a "$WORK/." "$R/build/src" || die "cannot copy the tree into the $kmi image"
    # without /proc, $ORIGIN does not resolve: the image's clang finds its libraries by LD_LIBRARY_PATH
    # no_new_privs: the image's setuid programs (su, mount, ...) never give the build user root back
    # shellcheck disable=SC2016
    setpriv --no-new-privs chroot --userspec="+$BUILD_UID:+$BUILD_UID" --groups="+$BUILD_UID" "$R" /usr/bin/env -i HOME=/build/home "${env[@]}" \
        bash -c 'set -e; : "${CLANG_PATH:?}"; export LD_LIBRARY_PATH="$CLANG_PATH/../lib64:$CLANG_PATH/../lib/x86_64-unknown-linux-gnu:$CLANG_PATH/../lib"
            cd /build/src/kernel; git update-index -q --refresh || true
            CONFIG_KSU=m CONFIG_KSU_MULTI_MANAGER_SUPPORT=y CONFIG_KSU_TRACEPOINT_HOOK=y CC=clang make \
                KSU_EXPECTED_SIZE="$1" KSU_EXPECTED_HASH="$2"
            llvm-strip -d kernelsu.ko' lkm "$(printf '0x%x' "$MANAGER_CERT_SIZE")" "$MANAGER_CERT_SHA256" >&2 \
        || die "kernelsu.ko for $kmi failed"
    as_build cp "$R/build/src/kernel/kernelsu.ko" "$WORK/userspace/ksud/bin/aarch64/${kmi}_kernelsu.ko" \
        || die "cannot copy kernelsu.ko for $kmi"
    rm -rf "$R"
}
# run_build_user <mode>: (root) this script of $WORK in <mode> as the build user, which gets
# exactly the variables below (never the signing secrets): everything else is un-exported, and
# env(1) drops what bash cannot.
run_build_user() {
    (   keep=" PATH JAVA_HOME BASE_SHA GIT_HTTP_LOW_SPEED_LIMIT GIT_HTTP_LOW_SPEED_TIME "
        drop=()
        for v in $(compgen -e); do
            case "$keep" in *" $v "*) ;; *) export -n "${v?}" 2>/dev/null || drop+=(-u "$v") ;; esac
        done
        while IFS= read -r -d '' e; do
            [[ "${e%%=*}" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || drop+=(-u "${e%%=*}")
        done < "/proc/$BASHPID/environ"
        exec env ${drop[@]+"${drop[@]}"} PATH="$PATH" HOME="$WORK/.ci-home" LANG=C.UTF-8 GRADLE_USER_HOME=/ci/gradle \
            CI_DDK_CACHE="$DDK_CACHE" JAVA_HOME="${JAVA_HOME:-}" ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk \
            setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups \
            bash "$WORK/.forgejo/manager-ci.sh" "$1" "$WORK"
    )
}
need_sign_settings() {
    local v
    for v in SIGN_KEYSTORE_B64 SIGN_KEY_ALIAS SIGN_STORE_PASSWORD SIGN_KEY_PASSWORD; do
        [ -n "${!v:-}" ] || die "$v is not set"
    done
}

if [ "$MODE" = prepare-user ]; then
    cd "$WORK"
    BASE_SHA="${BASE_SHA:-$(git rev-parse HEAD)}"
    rm -rf "$OUT"; mkdir -p "$OUT"
    printf '.ci-out/\n.ci-home/\n/target/\n/dist/\n' >> .git/info/exclude
    git checkout -q -B main "$BASE_SHA"
    ddk_check

    # upstream main and upstream's tags (versionName is `git describe --tags`; the clone has no
    # fork tags, so a fork release tag never becomes the next versionName)
    log "checking $UPSTREAM_URL $UPSTREAM_BRANCH"
    git fetch -q --no-tags "$UPSTREAM_URL" "+refs/heads/$UPSTREAM_BRANCH:refs/ci/upstream" "+refs/tags/*:refs/tags/*"
    UP_SHA="$(git rev-parse refs/ci/upstream)"
    # the builds put the version into their command lines: no tag with other characters than versions
    # have, neither in its name nor in the one inside an annotated tag (git describe prints that one)
    git for-each-ref --format='%(refname:strip=2) %(tag)' refs/tags | while IFS= read -r t; do
        [[ "$t" =~ ^[A-Za-z0-9._+-]+\ [A-Za-z0-9._+-]*$ ]] && continue
        log "dropping upstream's tag ${t%% *}: its name has other characters than A-Z a-z 0-9 . _ + -"
        git update-ref -d "refs/tags/${t%% *}"
    done
    # fork release tags (<version>-ciN) must never become the next versionName
    git tag -l '*-ci[0-9]*' | xargs -r git tag -d >/dev/null
    # upstream code is shipped only after it was merged and reviewed in main: no merge here
    if ! git merge-base --is-ancestor "$UP_SHA" HEAD; then
        # what to merge and review (upstream subjects: control characters dropped)
        log "upstream $UPSTREAM_BRANCH has $(git rev-list --count HEAD..refs/ci/upstream) commit(s) not in $BASE_SHA (newest first, at most 20):"
        git log -n 20 --format='    %h %s' HEAD..refs/ci/upstream | tr -d '\001-\010\013-\037\177' >&2 || true
        die "upstream has new commits: merge and review them in main first (upstream $UPSTREAM_BRANCH $UP_SHA)"
    fi
    printf '%s\n%s\n' "$BASE_SHA" "$UP_SHA" > "$OUT/src"
    ddk_fetch
    exit 0
fi

if [ "$MODE" = build-user ]; then
    cd "$WORK"
    # written by prepare-user (the tree is at that commit, with upstream's tags)
    SRC_SHA="$(sed -n 1p "$OUT/src" 2>/dev/null)" || SRC_SHA=""
    [[ "$SRC_SHA" =~ ^[0-9a-f]{40}$ ]] || die "run prepare-user first"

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

    export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION"
    [ -d "$ANDROID_NDK_HOME" ] || die "NDK $NDK_VERSION not in $ANDROID_HOME/ndk"
    export LIBCLANG_PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/lib"

    # ksuinit (upstream .github/workflows/ksuinit.yml build-aarch64), embedded by ksud next to the
    # kernelsu.ko files root built from this tree
    log "building ksuinit for $KSUD_TARGET with $RUST_TOOLCHAIN"
    (   # shellcheck source=/dev/null
        . .github/scripts/setup-rust-build.sh "$KSUD_TARGET" 26
        BUILTINS="$("$CLANG_PATH" --print-resource-dir)/lib/linux/libclang_rt.builtins-aarch64-android.a"
        [ -f "$BUILTINS" ] || die "$BUILTINS not found"
        # NDK r30's static libc.a embeds bionic's Rust (ICU4X behind towlower) with its own std, whose
        # rust_eh_personality clashes with ksuinit's: link a copy where only that symbol is weak
        LIBC_DIR="$WORK/userspace/ksuinit/target/ndk-libc"
        mkdir -p "$LIBC_DIR"
        "$LLVM_BIN/llvm-objcopy" --weaken-symbol=rust_eh_personality "$LLVM_PATH/sysroot/usr/lib/$KSUD_TARGET/libc.a" "$LIBC_DIR/libc.a"
        [ "$("$LLVM_BIN/llvm-nm" --defined-only "$LIBC_DIR/libc.a" 2>/dev/null | grep -c ' W rust_eh_personality$')" -ge 1 ] \
            || die "NDK $NDK_VERSION libc.a has no rust_eh_personality to weaken: drop the ndk-libc copy"
        export RUSTFLAGS="-C target-feature=+crt-static -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wno-unused-command-line-argument -L native=$LIBC_DIR -C link-arg=$BUILTINS"
        cd userspace/ksuinit && cargo "+$RUST_TOOLCHAIN" build --locked --package ksuinit --target "$KSUD_TARGET" --release >&2
    )
    cp -f "userspace/ksuinit/target/$KSUD_TARGET/release/ksuinit" userspace/ksud/bin/aarch64/ksuinit

    # ksud (upstream .github/workflows/ksud.yml, without cargo-ndk: same NDK clang env)
    # shellcheck source=/dev/null
    . .github/scripts/setup-rust-build.sh "$KSUD_TARGET" 26
    log "building ksud for $KSUD_TARGET with $RUST_TOOLCHAIN"
    (cd userspace/ksud && cargo "+$RUST_TOOLCHAIN" build --locked --release --target "$KSUD_TARGET" -Z trim-paths >&2)
    mkdir -p "target/$KSUD_TARGET/release"
    cp -f "userspace/ksud/target/$KSUD_TARGET/release/ksud" "target/$KSUD_TARGET/release/ksud"

    # manager APK (upstream build-manager.yml build-manager job, the mobile variant; the wear
    # manager is not released here)
    export GRADLE_USER_HOME="${GRADLE_USER_HOME:-/ci/gradle}"
    log "building the manager APK"
    (cd manager && chmod +x gradlew && ./gradlew --no-daemon :mobile:assembleRelease -Pcommit="$SRC_SHA" >&2)
    d=manager/mobile/build/outputs/apk/release
    mapfile -t apks < <(find "$d" -maxdepth 1 -name "*-$ABI-release*.apk")
    [ "${#apks[@]}" = 1 ] || die "expected one $ABI release APK in $d, found ${#apks[@]}"
    # upstream's repacker reads manager/app/build/outputs/apk/<type>, where upstream's
    # repack-manager job copies the APK: only the $ABI one goes there
    stage=manager/app/build/outputs/apk/release
    rm -rf "$stage"; mkdir -p "$stage"
    cp -f "${apks[0]}" "$stage/"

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
    # the runner makes its command files writable for everybody and gives what they hold to the next
    # step, which has the release token: only root writes them from here on
    for v in GITHUB_ENV GITHUB_PATH GITHUB_OUTPUT GITHUB_STATE GITHUB_STEP_SUMMARY; do
        [ ! -f "${!v:-}" ] || chmod 0600 "${!v}" || die "cannot close $v to the build user"
    done
    # the signed APK goes next to the workdir, in a directory the build user does not own
    JOB="$(pwd)" SIGNED="$(pwd)/signed"
    case "$SIGNED/" in "$WORK"/*) die "run build mode from outside $WORK" ;; esac
    # the signer is copied before the build: nothing the build runs can replace the copy
    SIGNER_DIR="$(umask 077; mktemp -d)" DDK_DIR=""
    trap 'rm -rf "$SIGNER_DIR" ${DDK_DIR:+"$DDK_DIR"}' EXIT
    JAR="$(snapshot_signer "$SIGNER_DIR")"
    cd "$WORK"
    mkdir -p "$WORK/.ci-home"
    chown -R "$BUILD_UID:$BUILD_UID" "$WORK"
    log "building $BASE_SHA as uid $BUILD_UID"
    run_build_user prepare-user || die "build failed"
    # kernelsu.ko of every KMI, built from this tree before ksud embeds them
    DDK_DIR="$(mktemp -d "$JOB/ddk.XXXXXX")"; chmod 0755 "$DDK_DIR"
    for e in $DDK_IMAGES; do lkm_build "${e%%@*}" "${e#*@}"; done
    rm -rf "$DDK_DIR"
    run_build_user build-user || die "build failed"
    # always through setpriv (never a bare kill): only the build uid's processes, empty environment
    # With the "--": the kill of procps-ng 4.0.4 (Ubuntu) refuses "-9 -1"
    kill_rc=0
    env -i PATH="$PATH" setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups kill -9 -- -1 || kill_rc=$?
    [ "$kill_rc" = 0 ] || die "cannot end the processes of the build user (exit $kill_rc): the signing would run beside them"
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
# only reads are retried: a retried POST/PATCH/DELETE can repeat a change the forge made. --fail, not
# --fail-with-body: the error page of a failed try would stay in the pipe in front of the answer
api() {
    local m="$1" p="$2" r=(); shift 2
    case "$m" in GET|HEAD) r=(--retry 3) ;; esac
    curl -sS --connect-timeout 30 --max-time 600 --fail ${r[@]+"${r[@]}"} -X "$m" -H "@$AUTH_H" "$@" "$API$p"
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
git merge-base --is-ancestor "$BASE_SHA" HEAD || die "base $BASE_SHA not in main"

# build results: src from the build user's $OUT (data, checked), the APK as root signed it
SIGNED="$(dirname "$REL")/signed"
[ -d "$OUT" ] && [ ! -L "$OUT" ] || die "$OUT is not a directory"
[ -d "$SIGNED" ] && [ ! -L "$SIGNED" ] || die "$SIGNED is not a directory"
regular "$OUT/src"; regular "$SIGNED/manager.apk"
# a short file reads as empty values and is refused by name below (a read at EOF fails under set -e)
SRC_SHA="" UP_SHA=""
{ read -r SRC_SHA; read -r UP_SHA; } < "$OUT/src" || :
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
# aapt2 parses an APK the build made: it runs as the build user, with an empty environment (no
# release token), and reads the APK through its stdin
BADGING="$(setpriv --reuid="$BUILD_UID" --regid="$BUILD_UID" --clear-groups \
    env -i "$(build_tool aapt2)" dump badging /dev/stdin < "$APK_SRC" | sed -n 1p)" || BADGING=""
VERSION_NAME="$(printf '%s' "$BADGING" | sed -n "s/.* versionName='\([^']*\)'.*/\1/p")"
VC="$(printf '%s' "$BADGING" | sed -n "s/.* versionCode='\([0-9]*\)'.*/\1/p")"
PKG="$(printf '%s' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
[ -n "$VERSION_NAME" ] && [ -n "$VC" ] && [ -n "$PKG" ] || die "cannot read package/version from the APK"
git show "$BASE_SHA:.forgejo/apk-cert.py" > "$AUTH_DIR/apk-cert.py"
CERT_SIZE="" CERT_SHA=""
read -r CERT_SIZE CERT_SHA < <(python3 -I "$AUTH_DIR/apk-cert.py" "$APK_SRC") || :
[[ "$CERT_SHA" =~ ^[0-9a-f]{64}$ ]] || die "cannot read the APK signing certificate"
# modules of earlier releases reject a signing certificate larger than 1024 bytes, and a new
# manager has to work with them
[ "$CERT_SIZE" -le 1024 ] || die "signing certificate is $CERT_SIZE bytes; in earlier releases the kernel accepts at most 1024"
# every embedded kernelsu.ko accepts MANAGER_CERT_* (lkm_build); another fork key would be refused
[ "$CERT_SIZE $CERT_SHA" = "$MANAGER_CERT_SIZE $MANAGER_CERT_SHA256" ] \
    || die "signing certificate (size $CERT_SIZE sha256 $CERT_SHA) is not the one the embedded kernelsu.ko accept (MANAGER_CERT_SIZE $MANAGER_CERT_SIZE, MANAGER_CERT_SHA256 $MANAGER_CERT_SHA256)"
APK_SHA="$(sha "$APK_SRC")"
TAG="$(printf '%s-ci%s' "${VERSION_NAME%%-ci[0-9]*}" "$RUN_NUMBER" | sed -E 's/[^A-Za-z0-9._-]+/-/g')"
APK_NAME="BakaSU-$TAG-$ABI.apk"
mv "$APK_SRC" "$REL/$APK_NAME"; APK="$REL/$APK_NAME"
log "version $VERSION_NAME versionCode $VC tag $TAG cert size $CERT_SIZE sha256 $CERT_SHA"

RELEASE_ID="" PUBLISHED=0 REQ=""
cleanup() {
    rc=$?
    if [ "$rc" -ne 0 ] && [ -n "$REQ" ] && [ -z "$RELEASE_ID" ]; then
        # the POST gave no id but may have made the draft: only one with this run's text is its own
        made="$(api GET "/releases/tags/$TAG" || true)"
        if [ "$(jget body <<< "$made" 2>/dev/null || true)" = "$BODY" ]; then
            RELEASE_ID="$(jget id <<< "$made")"
        else
            log "failure: no draft of this run found for $TAG: check the forge by hand"
        fi
    fi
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
# release notes: the first-parent commits since the previous fork release, the <name>-ci<N> tag
# with the highest N in the dispatched commit (not at it) whose release was not deleted (404: the
# forge keeps its tag). Left out when there is none; a failed git lookup only leaves it out. Subjects
# go into a code block without backticks or control characters, so the forge links and mentions
# nothing in them.
release_notes() {
    local t n c prev="" best=-1 count
    git_auth fetch -q --no-tags origin '+refs/tags/*:refs/tags/*' || return 0
    while read -r t; do
        n="${t##*-ci}"
        [[ "$n" =~ ^[0-9]{1,9}$ ]] && [ "$n" -gt "$best" ] || continue
        c="$(git rev-parse -q --verify "$t^{commit}")" && [ "$c" != "$BASE_SHA" ] || continue
        [ "$(http_code "/releases/tags/$t")" != 404 ] || continue
        prev="$t" best="$n"
    done < <(git tag -l --merged "$BASE_SHA" '*-ci[0-9]*')
    [ -n "$prev" ] || return 0
    count="$(git rev-list --first-parent --count "$prev..$BASE_SHA")" && [ "$count" -gt 0 ] || return 0
    git log -z --first-parent -n 50 --abbrev=12 --format='%h %s' "$prev..$BASE_SHA" > "$AUTH_DIR/notes" || return 0
    python3 -I -c 'import sys
drop = dict.fromkeys([*range(32), 127, 0x60])
lines = [s.translate(drop)[:200] for s in sys.stdin.buffer.read().decode("utf-8", "replace").split("\0") if s]
more = int(sys.argv[2]) - len(lines)
if more > 0:
    lines.append("and %d more" % more)
print("\n\nChanges since %s:\n\x60\x60\x60\n%s\n\x60\x60\x60" % (sys.argv[1], "\n".join(lines)), end="")' "$prev" "$count" < "$AUTH_DIR/notes"
}
NOTES="$(release_notes)" || NOTES=""
# the KMIs of the kernelsu.ko modules ksud embeds: build mode built one per DDK_IMAGES entry
LKM_KMIS=""
for e in $DDK_IMAGES; do LKM_KMIS="$LKM_KMIS ${e%%@*}"; done
BODY="$(printf 'BakaSU manager %s (versionCode %s, package %s, %s only)\nBuilt by manager-release #%s from %s\nUpstream merged: Baka-SU/BakaSU@%s %s\n\nAPK sha256: %s  %s\nSigning certificate sha256: %s\nKernelSU dynamic manager signature: size %s (0x%x) hash %s\nKernel modules (DDK %s):%s' \
    "$VERSION_NAME" "$VC" "$PKG" "$ABI" "$RUN_NUMBER" "$SRC_SHA" "$UPSTREAM_BRANCH" "$UP_SHA" \
    "$APK_SHA" "$APK_NAME" "$CERT_SHA" "$CERT_SIZE" "$CERT_SIZE" "$CERT_SHA" "$DDK_RELEASE" "$LKM_KMIS")$NOTES"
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
