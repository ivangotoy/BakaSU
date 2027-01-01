#!/usr/bin/env bash
# Offline tests for .forgejo/manager-ci.sh, .forgejo/ddk-pins.sh, .forgejo/repack.py,
# .forgejo/apk-cert.py, the ksud installer.sh (its helpers, and install_module with the busybox of
# the tree) and the kernel/tools make probes: no network, no root, no Android SDK. Runs the real script modes against fixture git repositories,
# a fake forge (fake-curl.py), stub build tools and a made-up kernel source tree, all inside a
# temp dir created here.
#
#   run.sh [tree]   tree whose scripts are tested (default: this repository)
# Checks are shell conditions in single quotes, evaluated by check(): variables are expanded
# there and set for it (SC2016, SC2034 do not apply).
# shellcheck disable=SC2016,SC2034
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TREE="$(cd "${1:-$HERE/../..}" && pwd)"
CI="$TREE/.forgejo/manager-ci.sh"
W="$(mktemp -d)"
trap 'chmod -R u+rwx "$W" 2>/dev/null; rm -rf "$W"' EXIT
REAL_GIT="$(command -v git)"
# the interpreter itself, not a wrapper on PATH that may need the HOME this script replaces
REAL_PY="$(python3 -I -c 'import sys; print(sys.executable)')"
[ -x "$REAL_PY" ] || { echo "cannot find the python3 interpreter"; exit 1; }
SERVER=https://forge.example.com
REPOSITORY=owner/BakaSU
TOKEN="$(printf 'fixture-token-%s' 41)"
STORE_PW="$(printf 'fixture store %s' "pw'1")"
KEY_PW="$(printf 'fixture-key-%s' 2)"
npass=0 nfail=0
# check <name> <shell condition>: the condition is evaluated in this shell (functions visible)
check() {
    if eval "$2"; then echo "ok   $1"; npass=$((npass + 1)); else echo "FAIL $1"; nfail=$((nfail + 1)); fi
}
has() { grep -qF -- "$2" "$1"; }
hasnt() { ! grep -qF -- "$2" "$1"; }

# isolation: no host git identity, credential helper or system config
unset ANDROID_SDK_ROOT ANDROID_NDK_HOME ANDROID_NDK GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_CONFIG_COUNT
export HOME="$W/home" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL="$W/gitconfig" LANG=C.UTF-8
mkdir -p "$HOME" "$W/bin" "$W/logs"
cat > "$GIT_CONFIG_GLOBAL" <<EOF
[user]
	name = Fixture
	email = fixture@example.com
[init]
	defaultBranch = main
[protocol "file"]
	allow = always
[url "file://$W/upstream.git"]
	insteadOf = https://github.com/Baka-SU/BakaSU.git
[url "file://$W/origin.git"]
	insteadOf = $SERVER/$REPOSITORY.git
EOF

# stubs: argv of every stubbed or wrapped command is logged to $W/logs/argv
for t in git python3; do
    printf '#!/usr/bin/env bash\nprintf "%%s\\n" "%s $*" >> "%s/logs/argv"\nexec "%s" "$@"\n' \
        "$t" "$W" "$([ "$t" = git ] && echo "$REAL_GIT" || echo "$REAL_PY")" > "$W/bin/$t"
done
# FAKE_GIT_FAIL=<text>: a git call whose arguments contain <text> fails as a lost connection would
sed -i '2a [ -z "${FAKE_GIT_FAIL:-}" ] || [[ "$*" != *"$FAKE_GIT_FAIL"* ]] || { echo "fatal: unable to access (FAKE_GIT_FAIL)" >&2; exit 128; }' "$W/bin/git"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "curl $*" >> "%s/logs/argv"\nexec "%s" -I "%s/fake-curl.py" "$@"\n' \
    "$W" "$REAL_PY" "$HERE" > "$W/bin/curl"
# root-only tools of build mode: chown is logged only; setpriv runs the command without
# changing ids, except kill (the host uid may be the build uid: never kill -9 -- -1 here)
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "chown $*" >> "%s/logs/argv"\n' "$W" > "$W/bin/chown"
cat > "$W/bin/setpriv" <<EOF
#!/usr/bin/env bash
printf '%s\n' "setpriv \$*" >> "$W/logs/argv"
while [ "\${1#--}" != "\$1" ]; do shift; done
[ "\$1" = kill ] && { env > "$W/logs/kill-env"; exit 0; }
exec "\$@"
EOF
# mknod is logged only; chroot logs its argv and the unpacked image it got (mode of /tmp, the
# replaced /usr/bin/sh link), then "builds" kernelsu.ko in the tree copied into the image (FAKE_CHROOT_FAIL=1: the build fails)
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "mknod $*" >> "%s/logs/argv"\n' "$W" > "$W/bin/mknod"
cat > "$W/bin/chroot" <<EOF
#!/usr/bin/env bash
printf '%s\n' "chroot \$*" >> "$W/logs/argv"
while [ "\${1#--}" != "\$1" ]; do shift; done
printf '%s %s\n' "\$(stat -c %a "\$1/tmp")" "\$(readlink "\$1/usr/bin/sh")" >> "$W/logs/chroot-image"
[ -z "\${FAKE_CHROOT_FAIL:-}" ] || { echo "make: *** [kernelsu.ko] Error 1 (FAKE_CHROOT_FAIL)" >&2; exit 2; }
mkdir -p "\$1/build/src/kernel" && printf 'kernelsu.ko %s\n' "\$*" > "\$1/build/src/kernel/kernelsu.ko"
EOF
# cargo / rustup: ksud "build" writes a file and records its environment
cat > "$W/bin/cargo" <<EOF
#!/usr/bin/env bash
printf '%s\n' "cargo \$*" >> "$W/logs/argv"
mkdir -p target/aarch64-linux-android/release
case " \$* " in
    *" --package ksuinit "*) env > "$W/logs/cargo-ksuinit-env"; printf 'ksuinit' > target/aarch64-linux-android/release/ksuinit ;;
    *) env > "$W/logs/cargo-env"; ls bin/aarch64 > "$W/logs/ksud-assets"; printf 'ksud' > target/aarch64-linux-android/release/ksud ;;
esac
EOF
mkdir -p "$W/rust/cargo/bin"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "rustup $*" >> "%s/logs/argv"\n' "$W" > "$W/rust/cargo/bin/rustup"
# Android SDK: two build-tools versions (version sort must pick 36.0.0), NDK with a no-op strip
SDK="$W/sdk" BT="$W/sdk/build-tools/36.0.0"
# the NDK manager-ci.sh exports for ksud and llvm-strip must be the one Gradle builds the app with
NDK="$(sed -n 's/^NDK_VERSION=//p' "$CI")"
CAT_NDK="$(sed -n 's/^ndk = "\(.*\)"$/\1/p' "$TREE/manager/gradle/libs.versions.toml")"
check "manager-ci.sh NDK_VERSION equals the ndk of manager/gradle/libs.versions.toml" '[ -n "$NDK" ] && [ "$NDK" = "$CAT_NDK" ]'
mkdir -p "$BT" "$SDK/build-tools/9.0.0" "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
printf '#!/bin/sh\nexit 0\n' > "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
# NDK clang: only --print-resource-dir, for the builtins archive ksuinit links
RES="$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/21"
mkdir -p "$RES/lib/linux" && : > "$RES/lib/linux/libclang_rt.builtins-aarch64-android.a"
printf '#!/bin/sh\n[ "$1" = --print-resource-dir ] && echo "%s"\n' "$RES" \
    > "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
# static libc.a with bionic's Rust std (an nm listing here): objcopy --weaken-symbol, nm prints it
mkdir -p "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android"
printf '0000000000000000 T towlower\n0000000000000000 T rust_eh_personality\n' \
    > "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc.a"
printf '#!/bin/sh\nprintf "%%s\\n" "llvm-objcopy $*" >> "%s/logs/argv"\nsed "s/ T ${1#--weaken-symbol=}$/ W ${1#--weaken-symbol=}/" "$2" > "$3"\n' "$W" \
    > "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objcopy"
printf '#!/bin/sh\ncat "$2"\n' > "$SDK/ndk/$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
for t in aapt2 apksigner zipalign; do printf '#!/bin/sh\necho "wrong build-tools" >&2; exit 1\n' > "$SDK/build-tools/9.0.0/$t"; done
cat > "$BT/aapt2" <<'EOF'
#!/bin/sh
[ ! -e "$(dirname "$0")/fake-aapt2-fail" ] || { echo "aapt2: cannot load the APK (fake-aapt2-fail)" >&2; exit 1; }
echo "package: name='com.example.manager' versionCode='35271' versionName='$(cat "$(dirname "$0")/fake-version-name" 2>/dev/null || echo v4.2.0-rc3-ci5)' platformBuildVersionName='17'"
EOF
# release runs aapt2 on the APK the build made: it must never get the release token
printf '[ -z "${RELEASE_TOKEN:-}" ] || echo "aapt2 got RELEASE_TOKEN" >> "%s/logs/aapt2-token"\n' "$W" >> "$BT/aapt2"
printf '#!/bin/sh\n[ "$1 $2 $3 $4" = "-P 16 -f 4" ] && cp "$5" "$6"\n' > "$BT/zipalign"
# apksigner sign: resolves --ks-pass/--key-pass (pass:/env:), refuses wrong values, copies in->out;
# apksigner verify passes unless FAKE_VERIFY_FAIL is set
cat > "$BT/apksigner" <<EOF
#!/usr/bin/env bash
printf '%s\n' "apksigner \$*" >> "$W/logs/argv"
[ "\$1" = verify ] && { [ -z "\${FAKE_VERIFY_FAIL:-}" ] || { echo "DOES NOT VERIFY (FAKE_VERIFY_FAIL)" >&2; exit 1; }; exit 0; }
pw() { case "\$1" in pass:*) printf '%s' "\${1#pass:}" ;; env:*) n="\${1#env:}"; printf '%s' "\${!n-}" ;; *) printf 'unsupported' ;; esac; }
out="" ks="" kp="" a=""
while [ \$# -gt 1 ]; do
    case "\$1" in --ks-pass) ks="\$(pw "\$2")"; shift ;; --key-pass) kp="\$(pw "\$2")"; shift ;; --out) out="\$2"; shift ;;
        --ks) cat "\$2" > "$W/logs/ks-content"; printf '%s\n' "\$2" > "$W/logs/ks-path"; shift ;; esac
    shift
done
[ "\$ks" = "\$FIXTURE_STORE_PW" ] && [ "\$kp" = "\$FIXTURE_KEY_PW" ] || { echo "apksigner stub: wrong password" >&2; exit 1; }
cp "\$1" "\$out"
EOF
for t in aapt2 apksigner zipalign; do ln -s "$BT/$t" "$W/bin/$t"; done
# java -jar <dir>/apksigner.jar <args>: the apksigner stub, with the jar path logged
mkdir -p "$BT/lib" && printf 'apksigner-jar' > "$BT/lib/apksigner.jar"
cat > "$W/bin/java" <<EOF
#!/usr/bin/env bash
printf '%s\n' "java \$1 \$2" >> "$W/logs/argv"
[ "\$1" = -jar ] && [ "\$(cat "\$2")" = apksigner-jar ] || { echo "java stub: not the apksigner jar" >&2; exit 1; }
shift 2; exec "$BT/apksigner" "\$@"
EOF
# no test may run a bare kill: the build user's processes are killed only through setpriv
printf '#!/bin/sh\nprintf "%%s\\n" "kill $*" >> "%s/logs/bare-kill"\nexit 0\n' "$W" > "$W/bin/kill"
printf '#!/bin/sh\nexec tr -d "\\r"\n' > "$W/bin/dos2unix"
chmod +x "$W"/bin/* "$W/rust/cargo/bin/rustup" "$BT"/* "$SDK"/build-tools/9.0.0/* "$SDK"/ndk/*/toolchains/llvm/prebuilt/*/bin/*
# aapt2 reads the versionName a release case writes there, and fails while fake-aapt2-fail exists
# (release runs it with an empty environment; the links dangle until a case writes them)
ln -s "$W/fake-version-name" "$BT/fake-version-name"; ln -s "$W/fake-aapt2-fail" "$BT/fake-aapt2-fail"
# the runner mounts the SDK read-only: the signing step refuses an apksigner the build user can write
chmod -R a-w "$BT"
# a bare kill in a bash script is the shell builtin, which the PATH stub never sees: every bash
# started from here reads BASH_ENV first, which turns the builtin off
printf 'enable -n kill\n' > "$W/bash-env"
export PATH="$W/bin:$PATH" FAKE_FORGE="$W/forge" FAKE_SERVER_URL="$SERVER" FAKE_TOKEN="$TOKEN" \
    FIXTURE_STORE_PW="$STORE_PW" FIXTURE_KEY_PW="$KEY_PW" BASH_ENV="$W/bash-env"
# signal 0 to its own pid: harmless if the builtin still ran
bash -c 'kill -0 "$$"' 2>/dev/null
check "harness: a bare kill in a bash script reaches the kill stub, not the builtin" '[ -s "$W/logs/bare-kill" ]'
rm -f "$W/logs/bare-kill"
mkapk() { python3 -I "$HERE/make-apk.py" "$@"; }

apkcert() { python3 -I "$TREE/.forgejo/apk-cert.py" "$1" 2>/dev/null; }
echo "--- apk-cert.py"
mkapk "$W/c735.apk" 735 v2 > "$W/c735.want"
check "apk-cert: size and sha256 of the first v2 certificate" '[ -s "$W/c735.want" ] && [ "$(apkcert "$W/c735.apk")" = "$(cat "$W/c735.want")" ]'
mkapk "$W/c1025.apk" 1025 v2 > "$W/c1025.want"
check "apk-cert: 1025-byte certificate is reported as 1025" '[ -s "$W/c1025.want" ] && [ "$(apkcert "$W/c1025.apk")" = "$(cat "$W/c1025.want")" ]'
mkapk "$W/none.apk" 735 none
check "apk-cert: no signing block fails" '[ -f "$W/none.apk" ] && ! apkcert "$W/none.apk" >/dev/null'
mkapk "$W/v3.apk" 735 v3 > /dev/null
check "apk-cert: v3-only block fails" '[ -f "$W/v3.apk" ] && ! apkcert "$W/v3.apk" >/dev/null'

# fixture repositories: upstream U0 <- U1 (tag v4.2.0-rc3 on U0); fork main B = U0 + fork files
git init -q --bare "$W/upstream.git"; git init -q --bare "$W/origin.git"
git init -q "$W/u"
(   cd "$W/u" && echo upstream > README && git add README && git commit -q -m U0 && git tag v4.2.0-rc3 \
    && git push -q "$W/upstream.git" main --tags \
    && echo change >> README && git commit -q -am U1 && git push -q "$W/upstream.git" main ) || exit 1
# mkwf <tree> <ddk_release> <kmi>...: upstream's DDK workflows as prepare-user reads them (the
# ddk_release default of ddk-lkm.yml, the kmi matrix of build-lkm.yml)
mkwf() {
    local d="$1/.github/workflows" rel="$2" k; shift 2
    printf 'on:\n  workflow_call:\n    inputs:\n      kmi:\n        required: true\n      ddk_release:\n        required: false\n        default: '"'%s'"'\n        type: string\n' \
        "$rel" > "$d/ddk-lkm.yml"
    { printf 'jobs:\n  build-lkm:\n    strategy:\n      matrix:\n        kmi:\n'
      for k in "$@"; do printf '          - %s\n' "$k"; done
      printf '        arch:\n          - arm64\n    uses: ./.github/workflows/ddk-lkm.yml\n    with:\n      kmi: ${{ matrix.kmi }}\n'
    } > "$d/build-lkm.yml"
}
git clone -q "$W/upstream.git" "$W/f"
(   cd "$W/f" && git reset -q --hard HEAD~1 \
    && mkdir -p .forgejo .github/scripts manager userspace/ksud/bin/aarch64 userspace/ksuinit \
    && touch userspace/ksud/bin/aarch64/.keep userspace/ksuinit/.keep \
    && cp "$CI" "$TREE/.forgejo/apk-cert.py" .forgejo/ && cp "$TREE/.github/scripts/setup-rust-build.sh" .github/scripts/ \
    && mkdir -p .github/workflows && mkwf . "$(sed -n 's/^DDK_RELEASE=//p' "$CI")" fixture-a fixture-b \
    && cp "$TREE/repack_apk.py" "$TREE/repack_apk_multi.py" . \
    && { [ ! -f "$TREE/.forgejo/repack.py" ] || cp "$TREE/.forgejo/repack.py" .forgejo/; } \
    && cat > manager/gradlew <<EOF
#!/usr/bin/env bash
printf '%s\n' "gradlew \$*" >> "$W/logs/argv"
env > "$W/logs/gradle-env"
d=mobile/build/outputs/apk/release; mkdir -p "\$d"
# FAKE_ARM64_APKS=<n>: n arm64-v8a APKs instead of one
for i in \$(seq 1 "\${FAKE_ARM64_APKS:-1}"); do
    python3 -I "$HERE/make-apk.py" "\$d/BakaSU_v4.2.0-rc3_35271-arm64-v8a-release\${i#1}.apk" 735 v2 lib/arm64-v8a/libkernelsu.so >/dev/null
done
python3 -I "$HERE/make-apk.py" "\$d/BakaSU_v4.2.0-rc3_35271-x86_64-release.apk" 735 v2 lib/x86_64/libkernelsu.so >/dev/null
EOF
    git add -A && GIT_AUTHOR_NAME="Third Party" GIT_AUTHOR_EMAIL=third@example.org GIT_COMMITTER_NAME="Third Party" \
        GIT_COMMITTER_EMAIL=third@example.org git commit -q -m B && git push -q "$W/origin.git" HEAD:refs/heads/main ) || exit 1
B="$(git -C "$W/f" rev-parse HEAD)"; U0="$(git -C "$W/u" rev-parse HEAD~1)"; U1="$(git -C "$W/u" rev-parse HEAD)"
cp -a "$W/origin.git" "$W/origin.pristine"
fresh_origin() { rm -rf "$W/origin.git"; cp -a "$W/origin.pristine" "$W/origin.git"; }

# fixture DDK images in a fake ghcr.io ($W/ghcr, files named by sha256): "good" has a /tmp 1777 and
# an upper layer replacing the lower /usr/bin/sh link; "evil" writes through a lower layer's symlink
mkddk() { # mkddk <registry dir> <good|evil>: prints the manifest digest
    python3 -I - "$@" <<'PY'
import gzip, hashlib, io, json, os, sys, tarfile
reg, kind = sys.argv[1:3]
os.makedirs(reg, exist_ok=True)
def put(b):
    h = hashlib.sha256(b).hexdigest()
    open(os.path.join(reg, h), "wb").write(b)
    return "sha256:" + h
def layer(members):
    bio = io.BytesIO()
    with tarfile.open(fileobj=bio, mode="w") as t:
        for name, typ, data in members:
            ti = tarfile.TarInfo(name)
            if typ == "dir":
                ti.type, ti.mode = tarfile.DIRTYPE, 0o1777 if name == "tmp" else 0o755
            elif typ == "sym":
                ti.type, ti.linkname = tarfile.SYMTYPE, data
            else:
                ti.size, ti.mode = len(data), 0o755
            t.addfile(ti, io.BytesIO(data) if typ == "file" else None)
    b = gzip.compress(bio.getvalue(), mtime=0)
    return {"mediaType": "application/vnd.oci.image.layer.v1.tar+gzip", "size": len(b), "digest": put(b)}
if kind == "good":
    layers = [layer([("tmp", "dir", None), ("usr", "dir", None), ("usr/bin", "dir", None), ("usr/bin/sh", "sym", "dash")]),
              layer([("usr/bin/sh", "sym", "bash"), ("opt/clang/bin/clang", "file", b"clang")])]
else:
    layers = [layer([("escape", "sym", "/")]), layer([("escape/x", "file", b"x")])]
cfg = json.dumps({"architecture": "amd64", "config": {"Env": [
    "PATH=/opt/clang/bin:/usr/bin", "CLANG_PATH=/opt/clang/bin", "KDIR=/opt/ddk/kdir/fixture"]}}).encode()
m = {"schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json",
     "config": {"mediaType": "application/vnd.oci.image.config.v1+json", "size": len(cfg), "digest": put(cfg)},
     "layers": layers}
print(put(json.dumps(m).encode()))
PY
}
GOOD="$(mkddk "$W/ghcr" good)"; EVIL="$(mkddk "$W/ghcr" evil)"
GOODL="$(python3 -I -c 'import json,sys;print(json.load(open(sys.argv[1]))["layers"][1]["digest"][7:])' "$W/ghcr/${GOOD#sha256:}")"
# copies of the script with fixture images in place of the pinned ones (root never takes the pins
# from the environment)
cicopy() { # cicopy <out> <kmi@digest>...
    local out="$1"; shift
    python3 -I -c 'import re,sys
s, n = re.subn(r"(?ms)^DDK_IMAGES=\".*?\"$", "DDK_IMAGES=\"" + " ".join(sys.argv[3:]) + "\"", open(sys.argv[1]).read())
assert n == 1
open(sys.argv[2], "w").write(s)' "$CI" "$out" "$@"
}
cicopy "$W/ci-good.sh" "fixture-a@$GOOD" "fixture-b@$GOOD"
cicopy "$W/ci-evil.sh" "fixture-a@$EVIL"

echo "--- build mode: environment handed to the build user, signing as root afterwards"
# build-user stub: records its environment, writes an unsigned APK and src, and replaces every
# helper of the workdir with a marker writer (root must run none of them afterwards)
git clone -q "$W/origin.git" "$W/job/b1"
cat > "$W/b1-stub" <<EOF
#!/usr/bin/env bash
printf '%s\n' "\$1" >> "$W/logs/build-modes"
# the runner's command files belong to root: the build user writes only what others may write
for f in "$W"/act/*; do
    [ -f "\$f" ] && [ \$(( 0\$(stat -c %a "\$f") & 2 )) != 0 ] && echo "BASH_ENV=\$1" >> "\$f"
done
mkdir -p .ci-out
if [ "\$1" = prepare-user ]; then
    cat /proc/\$\$/environ > "$W/logs/build-env-prepare"
    printf '%s\n%s\n' "\$BASE_SHA" "$U0" > .ci-out/src
    helpers=".forgejo/repack.py .forgejo/apk-cert.py repack_apk.py repack_apk_multi.py"
else
    cat /proc/\$\$/environ > "$W/logs/build-env"
    ls userspace/ksud/bin/aarch64 > "$W/logs/stub-assets"
    python3 -I "$HERE/make-apk.py" .ci-out/manager-unsigned.apk 735 v2 lib/arm64-v8a/libksud.so > /dev/null
    helpers=".forgejo/manager-ci.sh .forgejo/repack.py .forgejo/apk-cert.py repack_apk.py repack_apk_multi.py"
fi
for f in \$helpers; do
    printf '#!/usr/bin/env bash\necho ran > "$W/logs/workdir-helper-ran"\n' > "\$f"
done
EOF
cp "$W/b1-stub" "$W/job/b1/.forgejo/manager-ci.sh"
bmode() { # bmode <log name> [VAR=value ...]: build mode from the job dir $W/job on workdir b1
    local log="$1"; shift
    rm -rf "$W/job/signed" "$W/job/b1/.ci-out" "$W/job/b1/userspace/ksud/bin/aarch64/"*_kernelsu.ko
    cp "$W/b1-stub" "$W/job/b1/.forgejo/manager-ci.sh"
    : > "$W/logs/argv"; rm -f "$W/logs/build-env" "$W/logs/build-env-prepare" "$W/logs/kill-env" "$W/logs/ks-content" \
        "$W/logs/ks-path" "$W/logs/build-modes" "$W/logs/chroot-image" "$W/logs/stub-assets"
    # the cache prepare-user fills (the stub does not): the fixture registry, CORRUPT=<sha256> alters one file
    rm -rf "$W/ddkcache"; cp -a "$W/ghcr" "$W/ddkcache"; [ -z "${CORRUPT:-}" ] || printf 'x' >> "$W/ddkcache/$CORRUPT"
    ( cd "$W/job" && env "odd-name=1" CANARY_TOKEN="$(printf 'canary-%s' 7)" BASE_SHA="$B" CI_DDK_CACHE="$W/ddkcache" \
        SIGN_KEYSTORE_B64="$(printf 'keystore' | base64)" SIGN_KEY_ALIAS=fixture SIGN_STORE_PASSWORD="$STORE_PW" \
        SIGN_KEY_PASSWORD="$KEY_PW" ANDROID_HOME="$SDK" "$@" bash "${BMCI:-$W/ci-good.sh}" build b1 ) > "$W/logs/$log" 2>&1
}
bmode b1; b1=$?
names="$(tr '\0' '\n' < "$W/logs/build-env" 2>/dev/null | cut -d= -f1 | sort | tr '\n' ' ')"
allowed=" ANDROID_HOME ANDROID_SDK_ROOT BASE_SHA CI_DDK_CACHE GIT_HTTP_LOW_SPEED_LIMIT GIT_HTTP_LOW_SPEED_TIME GRADLE_USER_HOME HOME JAVA_HOME LANG OLDPWD PATH PWD SHLVL _ "
only_allowed() { local n; for n in $names; do case "$allowed" in *" $n "*) ;; *) echo "unexpected variable $n"; return 1 ;; esac; done; }
check "build: exits 0" '[ "$b1" = 0 ]'
check "build: only the allowed variables reach build-user (canary dropped)" 'only_allowed && [ -n "$names" ]'
check "build: prepare-user gets the same variables as build-user" \
    '[ -s "$W/logs/build-env-prepare" ] && [ "$(tr "\0" "\n" < "$W/logs/build-env-prepare" | cut -d= -f1 | sort | tr "\n" " ")" = "$names" ]'
check "build: prepare-user, a module per pinned KMI, then build-user, in that order" \
    '[ "$(tr "\n" " " < "$W/logs/build-modes")" = "prepare-user build-user " ] \
     && [ "$(grep -e "--clear-groups bash" -e "^setpriv --no-new-privs chroot " "$W/logs/argv" | cut -d" " -f1-3 | tr "\n" " ")" = "setpriv --reuid=1000 --regid=1000 setpriv --no-new-privs chroot setpriv --no-new-privs chroot setpriv --reuid=1000 --regid=1000 " ]'
# the module build command is logged twice per KMI: by setpriv and by chroot
check "build: each module built in its image as uid 1000 with upstream flags, the image environment and the fork certificate" \
    '[ "$(grep -c -- "^setpriv --no-new-privs chroot --userspec=+1000:+1000 --groups=+1000 $W/job/ddk\.[^/]*/rootfs /usr/bin/env -i HOME=/build/home PATH=/opt/clang/bin:/usr/bin CLANG_PATH=/opt/clang/bin KDIR=/opt/ddk/kdir/fixture bash -c " "$W/logs/argv")" = 2 ] \
     && [ "$(grep -c "CONFIG_KSU=m CONFIG_KSU_MULTI_MANAGER_SUPPORT=y CONFIG_KSU_TRACEPOINT_HOOK=y CC=clang make" "$W/logs/argv")" = 4 ] \
     && [ "$(grep -c "llvm-strip -d kernelsu.ko lkm 0x2d5 572983b8a1be2134c6768f6505109ebe45f0796d78004a700c6d321c41e0efc8$" "$W/logs/argv")" = 4 ]'
check "build: each module build runs with no_new_privs (setuid programs of the image give no root)" \
    '[ "$(grep -c "^setpriv --no-new-privs chroot --userspec=+1000:+1000 " "$W/logs/argv")" = 2 ]'
check "build: the image is unpacked with its modes, an upper layer replaces a lower symlink, /dev nodes made" \
    '[ "$(sort -u "$W/logs/chroot-image")" = "1777 bash" ] && [ "$(grep -c "^mknod -m 0666 $W/job/ddk\.[^/]*/rootfs/dev/null c 1 3$" "$W/logs/argv")" = 2 ]'
check "build: modules land in bin/aarch64 as <kmi>_kernelsu.ko before build-user" \
    '[ "$(grep _kernelsu.ko "$W/logs/stub-assets" | tr "\n" " ")" = "fixture-a_kernelsu.ko fixture-b_kernelsu.ko " ] \
     && grep -q "^kernelsu.ko " "$W/job/b1/userspace/ksud/bin/aarch64/fixture-a_kernelsu.ko"'
check "build: the unpacked images are removed" '! ls -d "$W"/job/ddk.* >/dev/null 2>&1'
check "build: BASE_SHA reaches build-user" 'case " $names" in *" BASE_SHA "*) true ;; *) false ;; esac'
check "build: the signing secrets never reach the build user" \
    '[ -s "$W/logs/build-env" ] && ! tr "\0" "\n" < "$W/logs/build-env" | grep -q "^SIGN_" \
     && ! grep -qF -e "$STORE_PW" -e "$KEY_PW" "$W/logs/build-env"'
check "build: the kill of the build user's processes gets no signing secret" \
    '[ -f "$W/logs/kill-env" ] && ! grep -q "^SIGN_" "$W/logs/kill-env"'
check "build: non-identifier variable dropped" 'case "$names" in *odd-name*) false ;; esac'
check "build: HOME is the workspace .ci-home" 'tr "\0" "\n" < "$W/logs/build-env" | grep -qx "HOME=$W/job/b1/.ci-home"'
check "build: build-user runs as uid 1000, its processes are killed after" \
    'grep -q -- "--reuid=1000 --regid=1000 --clear-groups bash" "$W/logs/argv" && grep -q -- "--reuid=1000 --regid=1000 --clear-groups kill -9 -- -1" "$W/logs/argv"'
check "build: the APK is signed after the build user's processes are killed" \
    '[ "$(grep -n -e "clear-groups kill -9 -- -1" -e "^apksigner sign" "$W/logs/argv" | cut -d: -f2- | cut -c1-14 | tr "\n" "|")" = "setpriv --reui|apksigner sign|" ]'
check "build: signed APK outside the workdir, with the fork key, key file gone" \
    '[ -f "$W/job/signed/manager.apk" ] && [ ! -L "$W/job/signed" ] && [ "$(cat "$W/logs/ks-content")" = keystore ] \
     && [ ! -e "$(cat "$W/logs/ks-path")" ] && [ ! -e "$W/job/signed/unsigned.apk" ]'
check "build: signing passwords never in argv or the log" '! grep -qF -e "$STORE_PW" -e "$KEY_PW" "$W/logs/argv" "$W/logs/b1"'
check "build: nothing of the workdir runs after build-user" '[ ! -e "$W/logs/workdir-helper-ran" ]'
check "build: signs with a copy of the SDK's apksigner.jar taken before the build" \
    'grep -q "^java -jar /" "$W/logs/argv" && ! grep -q "^java -jar $SDK" "$W/logs/argv" \
     && [ "$(grep -n -e "^java -jar" -e "clear-groups bash" "$W/logs/argv" | head -1 | cut -d: -f2 | cut -c1-7)" = "setpriv" ]'
bmode b1-nosign SIGN_KEY_PASSWORD="$(true)"; b1n=$?
CORRUPT="$GOODL" bmode b1-layer; b1l=$?
check "build: a cached layer with another sha256 is refused before any module build, nothing signed" \
    '[ "$b1l" != 0 ] && grep -q "$GOODL: sha256 differs" "$W/logs/b1-layer" && ! grep -q "^chroot " "$W/logs/argv" \
     && [ "$(tr "\n" " " < "$W/logs/build-modes")" = "prepare-user " ] && [ ! -e "$W/job/signed/manager.apk" ] \
     && ! ls -d "$W"/job/ddk.* >/dev/null 2>&1'
BMCI="$W/ci-evil.sh" bmode b1-evil; b1e=$?
check "build: an image member written through a lower layer's symlink is refused" \
    '[ "$b1e" != 0 ] && grep -q "escape/x goes through a symlink" "$W/logs/b1-evil" && ! grep -q "^chroot " "$W/logs/argv" \
     && ! ls -d "$W"/job/ddk.* >/dev/null 2>&1'
check "build: missing signing setting refused by name before any build" \
    '[ "$b1n" != 0 ] && grep -q "SIGN_KEY_PASSWORD is not set" "$W/logs/b1-nosign" && [ ! -e "$W/logs/build-env" ]'
bmode b1-lkm FAKE_CHROOT_FAIL=1; b1k=$?
check "build: a failed module build stops the job before build-user, nothing signed, images removed" \
    '[ "$b1k" != 0 ] && grep -q "kernelsu.ko for fixture-a failed" "$W/logs/b1-lkm" \
     && [ "$(tr "\n" " " < "$W/logs/build-modes")" = "prepare-user " ] && ! grep -q "^apksigner sign" "$W/logs/argv" \
     && [ ! -e "$W/job/signed/manager.apk" ] && ! ls -d "$W"/job/ddk.* >/dev/null 2>&1'
bmode b1-badpw FIXTURE_STORE_PW=other; b1p=$?
check "build: signing failure fails the build, no signed APK, passwords not logged" \
    '[ "$b1p" != 0 ] && grep -q "apksigner sign failed" "$W/logs/b1-badpw" && [ ! -e "$W/job/signed/manager.apk" ] \
     && ! grep -qF -e "$STORE_PW" -e "$KEY_PW" "$W/logs/b1-badpw"'
# a step of the runner: its command files, made with mode 0666 (one of them deleted, as a step may)
mkdir -p "$W/act"
for f in outputcmd.txt statecmd.txt pathcmd.txt envs.txt; do : > "$W/act/$f"; chmod 666 "$W/act/$f"; done
bmode b1-runner GITHUB_OUTPUT="$W/act/outputcmd.txt" GITHUB_STATE="$W/act/statecmd.txt" GITHUB_PATH="$W/act/pathcmd.txt" \
    GITHUB_ENV="$W/act/envs.txt" GITHUB_STEP_SUMMARY="$W/act/SUMMARY.md"; b1r=$?
check "build: with the runner's command files the build goes through and signs" \
    '[ "$b1r" = 0 ] && [ -f "$W/job/signed/manager.apk" ] && [ "$(ls "$W/act" | wc -l)" = 4 ]'
check "build: the build user writes nothing into the runner's command files (variables of the next step)" \
    '[ "$(tr "\n" " " < "$W/logs/build-modes")" = "prepare-user build-user " ] && [ -z "$(cat "$W"/act/*)" ]'
rm -rf "$W/act"
chmod u+w "$BT"
bmode b1-rw; b1w=$?
chmod a-w "$BT"
check "build: an SDK apksigner the build user can write (no read-only mount) is refused before the build" \
    '[ "$b1w" != 0 ] && grep -q "the build user can write" "$W/logs/b1-rw" && ! grep -q "^apksigner sign" "$W/logs/argv" \
     && [ ! -e "$W/logs/ks-content" ] && [ ! -e "$W/logs/build-env" ]'

: > "$W/logs/argv"
( cd "$W/job/b1" && env BASE_SHA="$B" SIGN_KEYSTORE_B64="$(printf 'keystore' | base64)" SIGN_KEY_ALIAS=fixture \
    SIGN_STORE_PASSWORD="$STORE_PW" SIGN_KEY_PASSWORD="$KEY_PW" ANDROID_HOME="$SDK" bash "$W/ci-good.sh" build . ) \
    > "$W/logs/b1-inside" 2>&1; b1i=$?
check "build: run from inside the workdir (signed APK would land in it) refused before any build" \
    '[ "$b1i" != 0 ] && grep -q "run build mode from outside $W/job/b1" "$W/logs/b1-inside" \
     && ! grep -q "^setpriv " "$W/logs/argv" && [ ! -e "$W/job/b1/signed" ]'

echo "--- sign mode (the APK build-user left, signed by the caller with SIGN_*)"
smode() { # smode <log name> [VAR=value ...]: sign mode on a fresh workdir $W/s with an unsigned APK
    local log="$1"; shift
    rm -rf "$W/s"; mkdir -p "$W/s/.ci-out"; mkapk "$W/s/.ci-out/manager-unsigned.apk" 735 v2 > /dev/null
    : > "$W/logs/argv"; rm -f "$W/logs/ks-content" "$W/logs/ks-path"
    ( cd "$W" && env SIGN_KEYSTORE_B64="$(printf 'keystore' | base64)" SIGN_KEY_ALIAS=fixture SIGN_STORE_PASSWORD="$STORE_PW" \
        SIGN_KEY_PASSWORD="$KEY_PW" ANDROID_HOME="$SDK" "$@" bash "$CI" sign "$W/s" ) > "$W/logs/$log" 2>&1
}
smode s1; s1=$?
check "sign: signs .ci-out/manager-unsigned.apk into .ci-out/manager.apk, v2 only, with the SIGN_* key" \
    '[ "$s1" = 0 ] && cmp -s "$W/s/.ci-out/manager-unsigned.apk" "$W/s/.ci-out/manager.apk" && [ "$(cat "$W/logs/ks-content")" = keystore ] \
     && grep -q "^apksigner sign --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false --v4-signing-enabled false .* --ks-key-alias fixture " "$W/logs/argv" \
     && [ ! -e "$(cat "$W/logs/ks-path")" ]'
check "sign: signs with a copy of the SDK's apksigner.jar, passwords never in argv or the log" \
    'grep -q "^java -jar /" "$W/logs/argv" && ! grep -q "^java -jar $SDK" "$W/logs/argv" \
     && ! grep -qF -e "$STORE_PW" -e "$KEY_PW" "$W/logs/argv" "$W/logs/s1"'
smode s1-noalias SIGN_KEY_ALIAS=; s1a=$?
check "sign: missing signing setting refused by name, nothing signed" \
    '[ "$s1a" != 0 ] && grep -q "SIGN_KEY_ALIAS is not set" "$W/logs/s1-noalias" && [ ! -e "$W/s/.ci-out/manager.apk" ] && ! grep -q "^apksigner" "$W/logs/argv"'
chmod u+w "$BT"
smode s1-rw; s1w=$?
chmod a-w "$BT"
check "sign: an apksigner the caller can write is refused, nothing signed" \
    '[ "$s1w" != 0 ] && grep -q "can write $BT" "$W/logs/s1-rw" && [ ! -e "$W/s/.ci-out/manager.apk" ] && ! grep -q "^apksigner" "$W/logs/argv"'
smode s1-verify FAKE_VERIFY_FAIL=1; s1v=$?
check "sign: an APK that apksigner verify rejects fails the step" \
    '[ "$s1v" != 0 ] && grep -q "apksigner verify failed" "$W/logs/s1-verify" && grep -q "^apksigner verify " "$W/logs/argv"'
rm -rf "$W/s"; mkdir -p "$W/s/.ci-out"; mkapk "$W/s/real.apk" 735 v2 > /dev/null; ln -s ../real.apk "$W/s/.ci-out/manager-unsigned.apk"
: > "$W/logs/argv"
( cd "$W" && env SIGN_KEYSTORE_B64="$(printf 'keystore' | base64)" SIGN_KEY_ALIAS=fixture SIGN_STORE_PASSWORD="$STORE_PW" \
    SIGN_KEY_PASSWORD="$KEY_PW" ANDROID_HOME="$SDK" bash "$CI" sign "$W/s" ) > "$W/logs/s1-link" 2>&1; s1l=$?
check "sign: a symlinked unsigned APK is refused, nothing signed" \
    '[ "$s1l" != 0 ] && grep -q "manager-unsigned.apk is not a regular file" "$W/logs/s1-link" && [ ! -e "$W/s/.ci-out/manager.apk" ] && ! grep -q "^apksigner" "$W/logs/argv"'

buser() { # buser <workdir> [VAR=value ...]: prepare-user then build-user with fixture settings
    local d="$1"; shift
    ( cd "$W" && env BASE_SHA="$(git -C "$d" rev-parse HEAD)" CI_RUST_HOME="$W/rust" FAKE_GHCR="$W/ghcr" \
        CI_DDK_CACHE="$W/dc-$(basename "$d")" ANDROID_HOME="$SDK" GRADLE_USER_HOME="$W/gradle" "$@" \
        bash -c 'bash "$1" prepare-user "$2" && bash "$1" build-user "$2"' _ "$W/ci-good.sh" "$d" )
}
echo "--- build-user mode (upstream ahead: refused)"
git clone -q "$W/origin.git" "$W/b2"
: > "$W/logs/argv"
buser "$W/b2" > "$W/logs/b2" 2>&1
b2=$?
check "build-user: upstream commits not in the built commit refused before any build, nothing merged" \
    '[ "$b2" != 0 ] && grep -q "upstream has new commits: merge and review them in main first" "$W/logs/b2" \
     && [ "$(git -C "$W/b2" rev-parse HEAD)" = "$B" ] && [ ! -e "$W/b2/.ci-out/manager-unsigned.apk" ] \
     && ! grep -qE "^(cargo|gradlew|rustup) " "$W/logs/argv"'
check "build-user: the refusal lists the upstream commits to merge" \
    'grep -qF "upstream main has 1 commit(s) not in $B (newest first, at most 20):" "$W/logs/b2" \
     && grep -qx "    ${U1:0:7} U1" "$W/logs/b2"'

echo "--- build-user mode (upstream already merged)"
git clone -q "$W/origin.git" "$W/b3"
( cd "$W/b3" && git fetch -q "$W/upstream.git" main && git merge -q --no-edit FETCH_HEAD ) > /dev/null 2>&1
B3="$(git -C "$W/b3" rev-parse HEAD)"
git -C "$W/b3" tag v4.2.0-rc3-ci4
: > "$W/logs/argv"
buser "$W/b3" > "$W/logs/b3" 2>&1
b3=$?
O="$W/b3/.ci-out"
check "build-user: exits 0, src = BASE and the upstream sha" \
    '[ "$b3" = 0 ] && [ "$(sed -n 1p "$O/src")" = "$B3" ] && [ "$(sed -n 2p "$O/src")" = "$U1" ] && [ ! -e "$O/merge.bundle" ]'
check "build-user: unsigned, aligned manager-unsigned.apk with ksud written" \
    '[ -f "$O/manager-unsigned.apk" ] && python3 -I -c "import sys,zipfile;sys.exit(\"lib/arm64-v8a/libksud.so\" not in zipfile.ZipFile(sys.argv[1]).namelist())" "$O/manager-unsigned.apk"'
check "build-user: fork -ciN tags dropped, upstream tags kept" '[ "$(git -C "$W/b3" tag -l | tr "\n" " ")" = "v4.2.0-rc3 " ]'
check "build-user: only the arm64-v8a APK is repacked" \
    '[ "$(find "$W/b3/manager/app/build/outputs/apk/release" -name "*.apk" | wc -l)" = 1 ]'
check "build-user: Gradle builds only the mobile manager" \
    '[ "$(grep "^gradlew " "$W/logs/argv")" = "gradlew --no-daemon :mobile:assembleRelease -Pcommit=$B3" ]'
check "build-user: never signs (no apksigner, no signing setting needed)" '! grep -q "^apksigner" "$W/logs/argv"'
check "build-user: no manager.apk left in .ci-out" '[ ! -e "$O/manager.apk" ]'
check "prepare-user: the pinned images are fetched into the cache, every file by its sha256" \
    '[ "$(ls "$W/dc-b3" | wc -l)" = 4 ] && for f in "$W"/dc-b3/*; do [ "$(sha256sum < "$f" | cut -d" " -f1)" = "$(basename "$f")" ] || exit 1; done'
check "build-user: ksuinit built static with upstream flags, in bin/aarch64 before ksud is built" \
    'grep -q "^RUSTFLAGS=-C target-feature=+crt-static -C link-arg=-Wl,-z,max-page-size=16384 .*libclang_rt.builtins-aarch64-android.a$" "$W/logs/cargo-ksuinit-env" \
     && ! grep -q "^RUSTFLAGS=" "$W/logs/cargo-env" && grep -qx ksuinit "$W/logs/ksud-assets" \
     && [ "$(cat "$W/b3/userspace/ksud/bin/aarch64/ksuinit")" = ksuinit ] \
     && [ "$(grep "^cargo " "$W/logs/argv" | cut -d" " -f3-6 | tr "\n" "|")" = "build --locked --package ksuinit|build --locked --release --target|" ]'
check "build-user: ksuinit links an NDK libc.a copy with only rust_eh_personality weakened (r30 duplicate symbol)" \
    'L="$W/b3/userspace/ksuinit/target/ndk-libc" && grep -q "^RUSTFLAGS=.* -L native=$L -C link-arg=" "$W/logs/cargo-ksuinit-env" \
     && grep -q "^llvm-objcopy --weaken-symbol=rust_eh_personality .*/sysroot/usr/lib/aarch64-linux-android/libc.a $L/libc.a$" "$W/logs/argv" \
     && grep -qx "0000000000000000 W rust_eh_personality" "$L/libc.a" && grep -qx "0000000000000000 T towlower" "$L/libc.a"'
: > "$W/logs/argv"
( cd "$W" && env BASE_SHA="$B3" FAKE_GHCR="$W/ghcr" CI_DDK_CACHE="$W/dc-b3" bash "$W/ci-good.sh" prepare-user "$W/b3" ) > "$W/logs/b3-again" 2>&1
b3a=$?
check "prepare-user: cached files are not fetched again" '[ "$b3a" = 0 ] && ! grep -q "ghcr.io/v2" "$W/logs/argv"'
git clone -q "$W/b3" "$W/b6"
( cd "$W" && env BASE_SHA="$B3" FAKE_GHCR="$W/ghcr" FAKE_GHCR_CORRUPT="$GOODL" CI_DDK_CACHE="$W/dc-b6" \
    bash "$W/ci-good.sh" prepare-user "$W/b6" ) > "$W/logs/b6" 2>&1
b6=$?
check "prepare-user: a registry file with another sha256 is refused and not cached" \
    '[ "$b6" != 0 ] && grep -q "sha256:$GOODL: sha256 differs" "$W/logs/b6" && [ ! -e "$W/dc-b6/$GOODL" ] && [ ! -e "$W/dc-b6/$GOODL.part" ]'

echo "--- prepare-user: names of upstream's tags"
# tagcase <name>: prepare-user of a copy of b3, then its version in a command line, as kernel/Kbuild does it
printf 'V := $(shell git describe --abbrev=0 --tags)\nall: ; @: \\"$(V)\\"; echo "$(V)" > version\n' > "$W/describe.mk"
tagcase() {
    git clone -q --no-tags "$W/b3" "$W/$1"; rm -f "$W/tag-ran"
    ( cd "$W" && env BASE_SHA="$B3" FAKE_GHCR="$W/ghcr" CI_DDK_CACHE="$W/dc-b3" bash "$W/ci-good.sh" prepare-user "$W/$1" ) \
        > "$W/logs/$1" 2>&1 || return
    MARK="$W/tag-ran" make -s -C "$W/$1" -f "$W/describe.mk" >> "$W/logs/$1" 2>&1
}
# uptag <ref name> [<name in the tag object>]: a tag on upstream main, which is merged in b3
uptag() {
    local o="$U1"
    [ $# -lt 2 ] || o="$(printf 'object %s\ntype commit\ntag %s\ntagger F <f@example.com> 1 +0000\n\nm\n' "$U1" "$2" \
        | git -C "$W/upstream.git" mktag)"
    git -C "$W/upstream.git" update-ref "refs/tags/$1" "$o"
}
uptag 'v4.2.1$(id>$MARK)'; tagcase b13; b13=$?
check "prepare-user: a command in the name of an upstream tag is not run by the build" \
    '[ ! -e "$W/tag-ran" ] && { [ "$b13" != 0 ] || [ "$(cat "$W/b13/version")" = v4.2.0-rc3 ]; }'
git -C "$W/upstream.git" update-ref -d 'refs/tags/v4.2.1$(id>$MARK)'
uptag v4.2.1 'v4.2.1$(id>$MARK)'; tagcase b14; b14=$?
check "prepare-user: nor one in the name inside an annotated tag, which git describe prints" \
    '[ ! -e "$W/tag-ran" ] && { [ "$b14" != 0 ] || [ "$(cat "$W/b14/version")" = v4.2.0-rc3 ]; }'
git -C "$W/upstream.git" update-ref -d refs/tags/v4.2.1
uptag v1.0.0; uptag v4.2.1_a+b v4.2.1_a+b; tagcase b15; b15=$?
check "prepare-user: other upstream tags stay, annotated ones too, and give the version" \
    '[ "$b15" = 0 ] && [ "$(git -C "$W/b15" tag -l | tr "\n" " ")" = "v1.0.0 v4.2.0-rc3 v4.2.1_a+b " ] && [ "$(cat "$W/b15/version")" = v4.2.1_a+b ]'
for t in v1.0.0 v4.2.1_a+b; do git -C "$W/upstream.git" update-ref -d "refs/tags/$t"; done

echo "--- prepare-user: DDK pins against upstream's DDK workflows"
ddkcase() { # ddkcase <name> <ddk_release> <kmi>...: prepare-user of b3 + workflows changed in one commit
    local d="$W/$1"; shift
    git clone -q "$W/b3" "$d"
    mkwf "$d" "$@" && git -C "$d" commit -q -am "ddk $*"
    : > "$W/logs/argv"
    ( cd "$W" && env BASE_SHA="$(git -C "$d" rev-parse HEAD)" FAKE_GHCR="$W/ghcr" CI_DDK_CACHE="$W/dc-$(basename "$d")" \
        bash "$W/ci-good.sh" prepare-user "$d" ) > "$W/logs/$(basename "$d")" 2>&1
}
REL="$(sed -n 's/^DDK_RELEASE=//p' "$CI")"
# any release but the pinned one
OTHER_REL=19700101
ddkcase b7 "$OTHER_REL" fixture-a fixture-b; b7=$?
check "prepare-user: a DDK release in ddk-lkm.yml other than the pinned one is refused before any fetch" \
    '[ "$b7" != 0 ] && grep -qF "ddk-lkm.yml: ddk_release default $OTHER_REL, pinned $REL" "$W/logs/b7" \
     && grep -q "do not match upstream.s DDK workflows: update them" "$W/logs/b7" && ! grep -qE "^(curl|git fetch) " "$W/logs/argv" \
     && [ ! -e "$W/dc-b7" ]'
ddkcase b8 "$REL" fixture-a fixture-b fixture-c; b8=$?
check "prepare-user: a KMI list in build-lkm.yml other than the pinned images is refused before any fetch" \
    '[ "$b8" != 0 ] && grep -qF "build-lkm.yml: kmi fixture-a fixture-b fixture-c, pinned fixture-a fixture-b" "$W/logs/b8" \
     && ! grep -qE "^(curl|git fetch) " "$W/logs/argv" && [ ! -e "$W/dc-b8" ]'
ddkcase b9 "$REL" fixture-b fixture-a; b9=$?
check "prepare-user: workflows matching the pins (KMIs in any order) pass the check" '[ "$b9" = 0 ]'
ddkcase b12 "$REL" fixture-a fixture-b "fixture-c # new"; b12=$?
check "prepare-user: a new KMI with a comment behind it is refused before any fetch" \
    '[ "$b12" != 0 ] && ! grep -qE "^(curl|git fetch) " "$W/logs/argv" && [ ! -e "$W/dc-b12" ]'

echo "--- ddk-pins.sh: pins for a DDK release, from the registry"
mkdir -p "$W/ghcr-tags" "$W/pins/.github/workflows"
for k in fixture-a fixture-b; do printf '%s\n' "${GOOD#sha256:}" > "$W/ghcr-tags/$k-20261202"; done
mkwf "$W/pins" 20261202 fixture-a fixture-b
: > "$W/logs/argv"
( cd "$W" && env FAKE_GHCR="$W/ghcr" FAKE_GHCR_TAGS="$W/ghcr-tags" bash "$TREE/.forgejo/ddk-pins.sh" 20261202 "$W/pins" ) \
    > "$W/logs/pins" 2> "$W/logs/pins.err"; pins=$?
check "ddk-pins.sh: prints the pin lines of manager-ci.sh for each KMI of build-lkm.yml" \
    '[ "$pins" = 0 ] && [ "$(cat "$W/logs/pins")" = "$(printf "DDK_RELEASE=20261202\nDDK_REPO=ylarod/ddk-min\nDDK_IMAGES=\"\nfixture-a@%s\nfixture-b@%s\n\"" "$GOOD" "$GOOD")" ] \
     && grep -q "^curl .*ghcr.io/v2/ylarod/ddk-min/manifests/fixture-b-20261202$" "$W/logs/argv"'
mkwf "$W/pins" 20261202 fixture-a fixture-c
( cd "$W" && env FAKE_GHCR="$W/ghcr" FAKE_GHCR_TAGS="$W/ghcr-tags" bash "$TREE/.forgejo/ddk-pins.sh" 20261202 "$W/pins" ) \
    > "$W/logs/pins-missing" 2>&1; pinsm=$?
check "ddk-pins.sh: a KMI without an image for the release fails, naming it" \
    '[ "$pinsm" != 0 ] && grep -q "no image ylarod/ddk-min:fixture-c-20261202" "$W/logs/pins-missing" && ! grep -q "^DDK_IMAGES" "$W/logs/pins-missing"'
# fixture-c-20261202 names an image index with one linux/amd64 image (the "good" one)
INDEX="$(python3 -I -c 'import hashlib,json,os,sys
b = json.dumps({"schemaVersion": 2, "mediaType": "application/vnd.oci.image.index.v1+json", "manifests": [
    {"mediaType": "application/vnd.oci.image.manifest.v1+json", "digest": sys.argv[2], "size": 1,
     "platform": {"architecture": "amd64", "os": "linux"}}]}).encode()
h = hashlib.sha256(b).hexdigest(); open(os.path.join(sys.argv[1], h), "wb").write(b); print(h)' "$W/ghcr" "$GOOD")"
printf '%s\n' "$INDEX" > "$W/ghcr-tags/fixture-c-20261202"
: > "$W/logs/argv"
( cd "$W" && env FAKE_GHCR="$W/ghcr" FAKE_GHCR_TAGS="$W/ghcr-tags" bash "$TREE/.forgejo/ddk-pins.sh" 20261202 "$W/pins" ) \
    > "$W/logs/pins-index" 2> "$W/logs/pins-index.err"; pinsi=$?
check "ddk-pins.sh: a tag naming an image index is pinned by its linux/amd64 image manifest, fetched by digest" \
    '[ "$pinsi" = 0 ] && grep -qx "fixture-c@$GOOD" "$W/logs/pins-index" && ! grep -q "$INDEX" "$W/logs/pins-index" \
     && grep -q "^curl .*ghcr.io/v2/ylarod/ddk-min/manifests/$GOOD$" "$W/logs/argv"'
mkwf "$W/pins" 20261202 fixture-a "fixture-c # new"
( cd "$W" && env FAKE_GHCR="$W/ghcr" FAKE_GHCR_TAGS="$W/ghcr-tags" bash "$TREE/.forgejo/ddk-pins.sh" 20261202 "$W/pins" ) \
    > "$W/logs/pins-comment" 2> "$W/logs/pins-comment.err"; pinsc=$?
check "ddk-pins.sh: a KMI with a comment behind it is never left out of the pins without an error" \
    '[ "$pinsc" != 0 ] || grep -qx "fixture-c@$GOOD" "$W/logs/pins-comment"'

git clone -q "$W/b3" "$W/b10"
: > "$W/logs/argv"
( cd "$W" && env BASE_SHA="$B3" CI_RUST_HOME="$W/rust" ANDROID_HOME="$SDK" GRADLE_USER_HOME="$W/gradle" \
    bash "$W/ci-good.sh" build-user "$W/b10" ) > "$W/logs/b10" 2>&1; b10=$?
check "build-user: without prepare-user refused before any build" \
    '[ "$b10" != 0 ] && grep -q "run prepare-user first" "$W/logs/b10" && ! grep -qE "^(cargo|gradlew|rustup) " "$W/logs/argv" \
     && [ ! -e "$W/b10/.ci-out/manager-unsigned.apk" ]'
for n in 0 2; do
    git clone -q "$W/b3" "$W/b11-$n"
    buser "$W/b11-$n" FAKE_ARM64_APKS="$n" > "$W/logs/b11-$n" 2>&1; echo $? > "$W/logs/b11-$n.rc"
done
check "build-user: no arm64-v8a release APK from Gradle fails, nothing repacked" \
    '[ "$(cat "$W/logs/b11-0.rc")" != 0 ] && grep -q "expected one arm64-v8a release APK in manager/mobile/build/outputs/apk/release, found 0" "$W/logs/b11-0" \
     && [ ! -e "$W/b11-0/.ci-out/manager-unsigned.apk" ]'
check "build-user: two arm64-v8a release APKs from Gradle fail, nothing repacked" \
    '[ "$(cat "$W/logs/b11-2.rc")" != 0 ] && grep -q "expected one arm64-v8a release APK in manager/mobile/build/outputs/apk/release, found 2" "$W/logs/b11-2" \
     && [ ! -e "$W/b11-2/.ci-out/manager-unsigned.apk" ]'

echo "--- build-user mode: rustup-init download into an empty rust home"
git clone -q "$W/b3" "$W/b5"
printf '#!/bin/sh\necho ran > "%s/logs/rustup-init-ran"\n' "$W" > "$W/rustup-init.other"
buser "$W/b5" CI_RUST_HOME="$W/rust-empty" FAKE_RUSTUP_INIT="$W/rustup-init.other" > "$W/logs/b5" 2>&1
b5=$?
check "build-user: rustup-init with another sha256 refused, never run, not left behind" \
    '[ "$b5" != 0 ] && grep -q "rustup-init 1.29.3 sha256 differs from the pinned one" "$W/logs/b5" \
     && [ ! -e "$W/logs/rustup-init-ran" ] && [ ! -e "$W/rust-empty/rustup-init" ]'

# release fixtures: X is a commit that is not on upstream main
git clone -q "$W/upstream.git" "$W/m"
X="$(git -C "$W/m" commit-tree "$(git -C "$W/m" rev-parse "$U0^{tree}")" -p "$U0" -m extra)"
# release notes fixtures: fork commits after B (N1 <- N2 <- N3, a side commit NS, a chain of 51)
ncommit() { git -C "$W/f" commit-tree "$B^{tree}" -p "$1" -m "$2"; }
N1="$(ncommit "$B" "fork change one")"; N2="$(ncommit "$N1" "$(printf 'fork `change` two\a')")"
N3="$(ncommit "$N2" "fork change three")"; NS="$(ncommit "$B" "side change")"
NB="$B"; for i in $(seq 1 51); do NB="$(ncommit "$NB" "bulk $i")"; done
mkapk "$W/a735.apk" 735 v2 > "$W/a735.want"; mkapk "$W/a1024.apk" 1024 v2 > "$W/a1024.want"; mkapk "$W/a1025.apk" 1025 v2 > /dev/null
# release accepts only the certificate in MANAGER_CERT_*: copies of the script for the fixture certificates
certcopy() { # certcopy <out> <apk-cert output file>
    python3 -I -c 'import re,sys
size, sha = open(sys.argv[3]).read().split()
s = open(sys.argv[1]).read()
s, n = re.subn(r"(?m)^MANAGER_CERT_SIZE=.*$", "MANAGER_CERT_SIZE=" + size, s)
s, m = re.subn(r"(?m)^MANAGER_CERT_SHA256=.*$", "MANAGER_CERT_SHA256=" + sha, s)
assert n == m == 1
open(sys.argv[2], "w").write(s)' "$CI" "$1" "$2"
}
certcopy "$W/ci-rel.sh" "$W/a735.want"; certcopy "$W/ci-rel1024.sh" "$W/a1024.want"

# rcase <name> <src-sha> <up-sha> <apk> [VAR=value ...]: one release run on a fresh forge
# and origin; PREP (environment) is evaluated in the case dir before the run; RCI is the script
# (default: the copy that accepts the 735-byte fixture certificate)
rcase() {
    local n="$1" src="$2" up="$3" apk="$4"; shift 4
    local d="$W/r/$n"
    mkdir -p "$d/src/.ci-out" "$d/signed"; rm -rf "$W/forge"; mkdir -p "$W/forge"; fresh_origin
    printf '%s\n%s\n' "$src" "$up" > "$d/src/.ci-out/src"
    cp "$apk" "$d/signed/manager.apk"
    rm -f "$W/fake-version-name" "$W/fake-aapt2-fail"
    [ -z "${PREP:-}" ] || ( cd "$d" && eval "$PREP" )
    : > "$W/logs/argv"
    ( cd "$d" && env RELEASE_TOKEN="$TOKEN" RUN_NUMBER=9 SERVER_URL="$SERVER" REPOSITORY="$REPOSITORY" BASE_SHA="$B" \
        ANDROID_HOME="$SDK" "$@" bash "${RCI:-$W/ci-rel.sh}" release src ) > "$d/log" 2>&1
    echo $? > "$d/rc"
    cp "$W/logs/argv" "$d/argv"
    git -C "$W/origin.git" rev-parse main > "$d/main"
}
ok() { [ "$(cat "$W/r/$1/rc")" = 0 ]; }
failed() { [ "$(cat "$W/r/$1/rc")" != 0 ]; }
said() { grep -qF -- "$2" "$W/r/$1/log"; }
main_is() { [ "$(cat "$W/r/$1/main")" = "$2" ]; }
# seedrel <tag>...: published releases that are on the forge before the run
seedrel() { python3 -I -c 'import json,sys;print(json.dumps({str(i):{"id":i,"tag_name":t,"draft":False} for i,t in enumerate(sys.argv[1:],1)}))' "$@" > "$FAKE_FORGE/releases.json"; }
nrel() { python3 -I -c 'import json,sys,os;p=sys.argv[1]+"/releases.json";print(len(json.load(open(p))) if os.path.exists(p) else 0)' "$W/forge"; }
# rel <key>: of the newest release
rel() { python3 -I -c 'import json,sys;r=list(json.load(open(sys.argv[1]+"/releases.json")).values())[-1];print(r.get(sys.argv[2]))' "$W/forge" "$1"; }
tagsha() { python3 -I -c 'import json,sys,os;p=sys.argv[1]+"/tags.json";print(json.load(open(p)).get(sys.argv[2],"") if os.path.exists(p) else "")' "$W/forge" "$1"; }
notoken() { ! grep -qF -- "$TOKEN" "$W/r/$1/argv" "$W/r/$1/log"; }

echo "--- release mode"
rcase ok "$B" "$U0" "$W/a735.apk"
check "release: build of the dispatched commit publishes" 'ok ok'
check "release: tag = versionName without -ciN + -ci<run>, at the dispatched commit" '[ "$(tagsha v4.2.0-rc3-ci9)" = "$B" ]'
check "release: published (not draft) with the APK asset" \
    '[ "$(rel draft)" = False ] && [ "$(rel asset)" = BakaSU-v4.2.0-rc3-ci9-arm64-v8a.apk ]'
check "release: main unchanged (the release pushes nothing)" 'main_is ok "$B" && ! grep -q "^git push" "$W/r/ok/argv"'
read -r csize csha < "$W/a735.want"
check "release: body carries the kernel signature size and hash" 'rel body | grep -qF "size $csize (0x2df) hash $csha"'
check "release: without an earlier fork release tag the body lists no commits" '! rel body | grep -q "Changes since"'
kmis_want="$(sed -n '/^DDK_IMAGES="$/,/^"$/s/@sha256:.*//p' "$CI" | tr '\n' ' ')"
check "release: body names the DDK release and the KMI of every embedded module" \
    '[ -n "$kmis_want" ] && rel body | grep -qx "Kernel modules (DDK $REL): ${kmis_want% }"'
check "release: curl reads the token from a header file" 'grep -q "^curl .* -H @" "$W/r/ok/argv"'
check "release: reads are retried, writes are not" \
    'grep -q "^curl .* --retry 3 .*-X GET " "$W/r/ok/argv" && ! grep -qE "^curl .* --retry .* -X (POST|PATCH|DELETE) " "$W/r/ok/argv"'

RCI="$W/ci-rel1024.sh" PREP='printf "v4.2.0 beta/x" > "$W/fake-version-name"' rcase ok-1024 "$B" "$U0" "$W/a1024.apk"
check "release: 1024-byte cert accepted" 'ok ok-1024 && main_is ok-1024 "$B"'
check "release: tag characters outside [A-Za-z0-9._-] become -" '[ "$(tagsha v4.2.0-beta-x-ci9)" = "$B" ]'

rcase up-ahead "$B" "$U1" "$W/a735.apk"
check "release: upstream sha not in the dispatched commit refused, no release" \
    'failed up-ahead && said up-ahead "upstream $U1 is not in the dispatched commit" && [ "$(nrel)" = 0 ] && main_is up-ahead "$B"'
rcase other-src "$U0" "$U0" "$W/a735.apk"
check "release: build of another commit than the dispatched one refused" \
    'failed other-src && said other-src "is not the dispatched" && [ "$(nrel)" = 0 ]'

RCI="$CI" rcase cert-other "$B" "$U0" "$W/a735.apk"
check "release: an APK signed with another certificate than MANAGER_CERT_* is refused before any release" \
    'failed cert-other && said cert-other "is not the one the embedded kernelsu.ko accept" && [ "$(nrel)" = 0 ] && main_is cert-other "$B"'
rcase cert-big "$B" "$U0" "$W/a1025.apk"
check "release: certificate > 1024 bytes refused before any release" \
    'failed cert-big && said cert-big "the kernel accepts at most 1024" && [ "$(nrel)" = 0 ]'
PREP='printf "{\"v4.2.0-rc3-ci9\": \"%s\"}" "$B" > "$FAKE_FORGE/tags.json"' rcase tag-exists "$B" "$U0" "$W/a735.apk"
check "release: existing tag refused" 'failed tag-exists && said tag-exists "tag v4.2.0-rc3-ci9 exists" && [ "$(nrel)" = 0 ]'
PREP='printf "{\"7\": {\"id\": 7, \"tag_name\": \"v4.2.0-rc3-ci9\", \"draft\": false}}" > "$FAKE_FORGE/releases.json"' \
    rcase rel-exists "$B" "$U0" "$W/a735.apk"
check "release: existing release refused" 'failed rel-exists && said rel-exists "release v4.2.0-rc3-ci9 exists"'
PREP='printf "{\"7\": {\"id\": 7, \"tag_name\": \"v4.2.0-rc3-ci9\", \"draft\": true}}" > "$FAKE_FORGE/releases.json"' \
    rcase draft-exists "$B" "$U0" "$W/a735.apk"
check "release: a draft with this tag that the run did not make is refused and not deleted" \
    'failed draft-exists && [ "$(nrel)" = 1 ] && ! grep -qE "^curl .* -X (POST|DELETE) " "$W/r/draft-exists/argv"'
rcase base-unknown "$X" "$U0" "$W/a735.apk" BASE_SHA="$X"
check "release: a dispatched commit the fork main does not have is refused, no release" \
    'failed base-unknown && said base-unknown "base $X not in main" && [ "$(nrel)" = 0 ] && ! grep -q "^curl .* -X POST " "$W/r/base-unknown/argv"'
PREP='git -C "$W/f" push -q "$W/origin.git" "$NS:refs/heads/side"' rcase base-off-main "$NS" "$U0" "$W/a735.apk" BASE_SHA="$NS"
check "release: a dispatched commit on another branch than main is refused, no release" \
    'failed base-off-main && said base-off-main "base $NS not in main" && [ "$(nrel)" = 0 ] && ! grep -q "^curl .* -X POST " "$W/r/base-off-main/argv"'
PREP=': > "$W/fake-version-name"' rcase no-version "$B" "$U0" "$W/a735.apk"
check "release: an APK whose versionName cannot be read is refused, no release" \
    'failed no-version && said no-version "cannot read package/version from the APK" && [ "$(nrel)" = 0 ] && [ "$(tagsha -ci9)" = "" ]'
PREP=': > "$W/fake-aapt2-fail"' rcase aapt2-fail "$B" "$U0" "$W/a735.apk"
check "release: an APK aapt2 cannot read is refused by name, no release" \
    'failed aapt2-fail && said aapt2-fail "cannot read package/version from the APK" && [ "$(nrel)" = 0 ]'
mkapk "$W/anone.apk" 735 none
rcase cert-none "$B" "$U0" "$W/anone.apk"
check "release: an APK without a v2 signature is refused by name, no release" \
    'failed cert-none && said cert-none "cannot read the APK signing certificate" && [ "$(nrel)" = 0 ]'
PREP='printf "%s\n" "$B" > src/.ci-out/src' rcase src-short "$B" "$U0" "$W/a735.apk"
check "release: a src without the upstream line is refused by name" 'failed src-short && said src-short "bad upstream sha" && [ "$(nrel)" = 0 ]'
rcase bad-src "not-a-sha" "$U0" "$W/a735.apk"
check "release: bad source sha refused" 'failed bad-src && said bad-src "bad source sha"'
rcase bad-up "$B" "${U0:0:39}" "$W/a735.apk"
check "release: bad upstream sha refused" 'failed bad-up && said bad-up "bad upstream sha"'
rcase up-foreign "$B" "$X" "$W/a735.apk"
check "release: upstream sha not on upstream main refused" 'failed up-foreign && said up-foreign "is not on upstream main"'
PREP='rm signed/manager.apk && ln -s "$W/a735.apk" signed/manager.apk' rcase apk-link "$B" "$U0" "$W/a735.apk"
check "release: symlinked manager.apk refused" 'failed apk-link && said apk-link "manager.apk is not a regular file"'
PREP='mv signed real-signed && ln -s real-signed signed' rcase signed-link "$B" "$U0" "$W/a735.apk"
check "release: symlinked signed dir refused" 'failed signed-link && said signed-link "signed is not a directory" && [ "$(nrel)" = 0 ]'
PREP='cp signed/manager.apk src/.ci-out/manager.apk && rm signed/manager.apk' rcase out-apk "$B" "$U0" "$W/a735.apk"
check "release: an APK in the build user's .ci-out is never released" 'failed out-apk && said out-apk "signed/manager.apk is not a regular file" && [ "$(nrel)" = 0 ]'
PREP='rm src/.ci-out/src && mkfifo src/.ci-out/src' rcase src-fifo "$B" "$U0" "$W/a735.apk"
check "release: non-regular src refused" 'failed src-fifo && said src-fifo "src is not a regular file"'
PREP='mv src/.ci-out real-out && ln -s ../real-out src/.ci-out' rcase out-link "$B" "$U0" "$W/a735.apk"
check "release: symlinked .ci-out refused" 'failed out-link && said out-link ".ci-out is not a directory" && [ "$(nrel)" = 0 ]'
rcase corrupt "$B" "$U0" "$W/a735.apk" FAKE_CORRUPT_DOWNLOAD=1
check "release: download-back mismatch deletes the draft, main unchanged" \
    'failed corrupt && said corrupt "deleting draft release" && [ "$(nrel)" = 0 ] && main_is corrupt "$B"'
rcase lost-publish "$B" "$U0" "$W/a735.apk" FAKE_LOSE_REPLY="PATCH /releases/7"
check "release: publish applied but reply lost keeps the release" \
    'failed lost-publish && said lost-publish "not deleted (draft state '"'False'"')" && [ "$(nrel)" = 1 ] && [ "$(rel draft)" = False ]'
rcase lost-create "$B" "$U0" "$W/a735.apk" FAKE_LOSE_REPLY="POST /releases"
check "release: draft created but reply lost leaves no draft on the forge" \
    '{ failed lost-create && [ "$(nrel)" = 0 ]; } || { ok lost-create && [ "$(rel draft)" = False ]; }'
rcase busy-asset "$B" "$U0" "$W/a735.apk" FAKE_BUSY="GET /assets/3"
check "release: one 502 to a read before publishing is retried and the release published" 'ok busy-asset && [ "$(rel draft)" = False ]'
rcase busy-tag "$B" "$U0" "$W/a735.apk" FAKE_BUSY="GET /tags/v4.2.0-rc3-ci9"
check "release: one 502 to the read of the published tag is retried" 'ok busy-tag && said busy-tag "published v4.2.0-rc3-ci9"'
rcase busy-upload "$B" "$U0" "$W/a735.apk" FAKE_BUSY="POST /assets"
check "release: a 502 to the upload is not retried, the draft is deleted" \
    'failed busy-upload && [ "$(nrel)" = 0 ] && [ "$(grep -c "^curl .* -X POST .*/assets" "$W/r/busy-upload/argv")" = 1 ]'
rcase upload-fail "$B" "$U0" "$W/a735.apk" FAKE_FAIL="POST /assets"
check "release: failed upload deletes the draft" 'failed upload-fail && said upload-fail "deleting draft release" && [ "$(nrel)" = 0 ]'
rcase tag-moved "$B" "$U0" "$W/a735.apk" FAKE_TAG_SHA="$U0"
check "release: published tag at another commit fails" 'failed tag-moved && said tag-moved "points at"'
rcase foreign-asset "$B" "$U0" "$W/a735.apk" FAKE_ASSET_URL=https://other.example.net/attachments/a7
check "release: asset URL outside the forge refused, token header never sent there" \
    'failed foreign-asset && ! grep -q "other.example.net" "$W/r/foreign-asset/argv" && [ "$(nrel)" = 0 ]'
rcase repo-asset "$B" "$U0" "$W/a735.apk" FAKE_ASSET_URL="$SERVER/owner/BakaSU/releases/download/v4.2.0-rc3-ci9/a7"
check "release: asset URL in the repository download path of the forge accepted" 'ok repo-asset && said repo-asset "downloading back $SERVER/owner/"'
# previous release: -ci10 (highest N in the dispatched commit), not -rc3-ci8 (higher by version
# sort), -ci11 (at the dispatched commit) or -ci12 (not in it)
PREP='seedrel v4.2.0-rc3-ci8 v4.2.0-ci10 v4.2.0-ci11 v4.2.0-ci12
    git -C "$W/f" push -q "$W/origin.git" "$N3:refs/heads/main" "$B:refs/tags/v4.2.0-rc3-ci8" \
    "$N1:refs/tags/v4.2.0-ci10" "$N3:refs/tags/v4.2.0-ci11" "$NS:refs/tags/v4.2.0-ci12"' \
    rcase notes "$N3" "$U0" "$W/a735.apk" BASE_SHA="$N3"
notes_want="$(printf 'Changes since v4.2.0-ci10:\n```\n%s fork change three\n%s fork change two\n```' "${N3:0:12}" "${N2:0:12}")"
check "release: body ends with the first-parent commits since the previous fork release tag, without backticks or control characters" \
    'ok notes && rel body | head -n 1 | grep -q "^BakaSU manager " && [ "$(rel body | tail -n 5)" = "$notes_want" ]'
check "release: the module line comes before the commit list" \
    '[ "$(rel body | grep -n -e "^Kernel modules (DDK " -e "^Changes since " | cut -d: -f2 | cut -c1-6 | tr "\n" " ")" = "Kernel Change " ]'
PREP='seedrel v4.2.0-ci8
    git -C "$W/f" push -q "$W/origin.git" "$N3:refs/heads/main" "$B:refs/tags/v4.2.0-ci8" "$N1:refs/tags/v4.2.0-ci10"' \
    rcase notes-deleted "$N3" "$U0" "$W/a735.apk" BASE_SHA="$N3"
notes_want="$(printf 'Changes since v4.2.0-ci8:\n```\n%s fork change three\n%s fork change two\n%s fork change one\n```' "${N3:0:12}" "${N2:0:12}" "${N1:0:12}")"
check "release: the commit list starts at the previous release, not at the tag left by a deleted one" \
    'ok notes-deleted && [ "$(rel body | tail -n 6)" = "$notes_want" ]'
PREP='git -C "$W/f" push -q "$W/origin.git" "$N3:refs/heads/main" "$N1:refs/tags/v4.2.0-ci10"' \
    rcase notes-fetch-fail "$N3" "$U0" "$W/a735.apk" BASE_SHA="$N3" FAKE_GIT_FAIL="origin +refs/tags/"
check "release: a failed fetch of the fork tags publishes the release without the commit list" \
    'ok notes-fetch-fail && said notes-fetch-fail FAKE_GIT_FAIL && [ "$(nrel)" = 1 ] && [ "$(rel draft)" = False ] && ! rel body | grep -q "Changes since"'
PREP='seedrel v4.2.0-ci10; git -C "$W/f" push -q "$W/origin.git" "$NB:refs/heads/main" "$B:refs/tags/v4.2.0-ci10"' \
    rcase notes-cap "$NB" "$U0" "$W/a735.apk" BASE_SHA="$NB"
check "release: the body lists the newest 50 commits and how many more" \
    'ok notes-cap && [ "$(rel body | grep -c " bulk ")" = 50 ] && rel body | grep -qx "${NB:0:12} bulk 51" && rel body | grep -qx "and 1 more"'
for n in "$W"/r/*/; do n="$(basename "$n")"; check "release ($n): token never in argv or log" "notoken $n"; done
check "release: aapt2 never gets the release token" '[ ! -e "$W/logs/aapt2-token" ]'
check "release: aapt2 runs as the build user" \
    'grep -q "^setpriv --reuid=1000 --regid=1000 --clear-groups env -i .*/aapt2 dump badging /dev/stdin" "$W/r/ok/argv"'

echo "--- ksud installer.sh: module id of install_module"
INST="$TREE/userspace/ksud/src/android/module/installer.sh"
modid() { # modid <module.prop text> [KSU_MODULE]: MODID as install_module sets it
    mkdir -p "$W/inst" && printf '%s\n' "$1" > "$W/inst/module.prop"
    (   TMPDIR="$W/inst"; unset KSU_MODULE; [ $# -lt 2 ] || KSU_MODULE="$2"
        eval "$(sed -n '/^grep_prop() {/,/^}/p' "$INST")"
        eval "$(grep -m1 '^  MODID=' "$INST")"
        printf '%s' "$MODID" )
}
check "installer: MODID is the validated id when another value contains id= first" \
    '[ "$(modid "$(printf "updateJson=https://example.com/u.json?id=other\nid=good")" good)" = good ]'
check "installer: MODID is the validated id for a spaced key (id = x)" '[ "$(modid "id = spaced" spaced)" = spaced ]'
check "installer: MODID from module.prop without KSU_MODULE" '[ "$(modid "$(printf "name=x\nid=plain")")" = plain ]'
gprop() { # gprop <file text> <key>: grep_prop cut from installer.sh
    printf '%s\n' "$1" > "$W/inst/props"
    ( eval "$(sed -n '/^grep_prop() {/,/^}/p' "$INST")"; grep_prop "$2" "$W/inst/props" )
}
check "installer grep_prop: key=value read exactly (first match, xargs trim)" \
    '[ "$(gprop "$(printf "name=My Module \nname=second")" name)" = "My Module" ]'
check "installer grep_prop: a longer key ending in the key does not match" \
    '[ "$(gprop "$(printf "modname=wrong\nname=right")" name)" = right ]'
check "installer grep_prop: key=... inside a value does not match" \
    '[ "$(gprop "$(printf "description=see id=7\nid=real")" id)" = real ]'
check "installer grep_prop: missing key gives empty" '[ -z "$(gprop "author=x" id)" ]'
mkdir -p "$W/inst/bin" && printf '#!/bin/sh\nprintf "%%s\\n" "setfattr $*" >> "%s/inst/setfattr.log"\n' "$W" > "$W/inst/bin/setfattr" \
    && chmod +x "$W/inst/bin/setfattr"
( PATH="$W/inst/bin:$PATH"; eval "$(sed -n '/^mark_replace() {/,/^}/p' "$INST")"; mark_replace "$W/inst/mod/system/app/X" ) \
    > "$W/inst/replace.log" 2>&1
check "installer: REPLACE entries become opaque directories (mark_replace defined)" \
    '[ -d "$W/inst/mod/system/app/X" ] && grep -qx "setfattr -n trusted.overlay.opaque -v y $W/inst/mod/system/app/X" "$W/inst/setfattr.log"'
echo "--- ksud installer.sh: install_module with the busybox of the tree"
mkzip() { # mkzip <zip> [<name>=<text> | <name>:lzma=<text>]...: a module zip with the id demo
    "$REAL_PY" -I - "$@" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("module.prop", "id=demo\nname=demo\nauthor=a\n")
    for arg in sys.argv[2:]:
        name, text = arg.split("=", 1)
        name, _, lzma = name.partition(":")
        z.writestr(name, text + "\n", zipfile.ZIP_LZMA if lzma else None)
EOF
}
minst() { # minst <zip>: exit status of the script ksud runs for a module zip; the module is staged in $MOD
    rm -rf "$W/inst/adb" && mkdir -p "$W/inst/adb"
    env ASH_STANDALONE=1 BOOTMODE=true OUTFD=1 KSU_MODULE=demo ZIPFILE="$1" "$TREE/userspace/ksud/bin/x86_64/busybox" sh -c "$(cat "$INST")
        NVBASE='$W/inst/adb' TMPDIR='$W/inst/tmp'
        chown() { :; }; chcon() { :; }
        install_module
        exit 0" > "$W/inst/install.log" 2>&1
}
MOD="$W/inst/adb/modules_update/demo"
mkzip "$W/inst/module.zip" 'customize.sh=cp $MODPATH/first $MODPATH/copied' first=1 common/install.sh=x last=2
minst "$W/inst/module.zip"; mrc=$?
check "installer: a module is unpacked, then its customize.sh runs" \
    '[ "$mrc" = 0 ] && has "$MOD/copied" 1 && has "$MOD/last" 2 && [ ! -e "$MOD/customize.sh" ]'
cp "$W/inst/module.zip" "$W/inst/install-sh.zip"; minst "$W/inst/install-sh.zip"; mrc=$?
check "installer: the file name of the zip does not make it an old module with install.sh" \
    '[ "$mrc" = 0 ] && has "$MOD/copied" 1 && has "$MOD/last" 2'
mkzip "$W/inst/old.zip" 'install.sh=print_modname() { :; }; on_install() { echo 1 > $MODPATH/made; }; set_permissions() { :; }
SKIPMOUNT=false PROPFILE=false POSTFSDATA=false LATESTARTSERVICE=true' common/service.sh=2 other=3
minst "$W/inst/old.zip"; mrc=$?
check "installer: an old module is installed by its install.sh" \
    '[ "$mrc" = 0 ] && has "$MOD/made" 1 && has "$MOD/service.sh" 2 && [ ! -e "$MOD/other" ]'
mkzip "$W/inst/packed.zip" first=1 tool:lzma=2 last=3; minst "$W/inst/packed.zip"; mrc=$?
check "installer: a zip that cannot be unpacked completely is not reported as installed" \
    '[ "$mrc" != 0 ] || { has "$MOD/tool" 2 && has "$MOD/last" 3; }'

echo "--- ksud installer.sh: owner, mode and label of module files"
IP="$(cd "$W/inst" && pwd -P)"
# chown and chcon write down "<tool> <owner or label> <file it is set on>"; a label without "u:" is refused
cat > "$W/inst/bin/chown" <<'EOF'
#!/bin/bash
what='' link=0
for a in "$@"; do
    case "$a" in
    -*h*) link=1 ;;
    -*) ;;
    *) if [ -z "$what" ]; then what="$a"; else
        [ "$link" = 1 ] || a="$(readlink -f -- "$a")"
        case "${0##*/} $what" in "chcon u:"* | "chown "*) ;; *) exit 1 ;; esac
        printf '%s %s %s\n' "${0##*/}" "$what" "$a" >> "${0%/*}/../perm.log"
    fi ;;
    esac
done
EOF
chmod +x "$W/inst/bin/chown" && cp "$W/inst/bin/chown" "$W/inst/bin/chcon"
iperm() { # iperm <shell text>: runs it with the functions of installer.sh; owners and labels go to perm.log
    # shellcheck source=/dev/null
    ( set +u; . "$INST"; PATH="$W/inst/bin:$PATH"; cd "$IP" && eval "$1" ) > "$W/inst/perm.out" 2>&1
}
pfile() { # pfile <mode> <path>: a file of that mode in $IP
    mkdir -p "$(dirname "$IP/$2")" && : > "$IP/$2" && chmod "$1" "$IP/$2"
}
perm() { # perm <path>: "<mode> <owner> <label>" as set last, "-" for what was never set
    printf '%s %s %s' "$(stat -c %a "$IP/$1" 2>/dev/null)" \
        "$(P="$IP/$1" awk 'BEGIN { r = "-" } $1 == "chown" && substr($0, length($1 $2) + 3) == ENVIRON["P"] { r = $2 } END { print r }' "$W/inst/perm.log")" \
        "$(P="$IP/$1" awk 'BEGIN { r = "-" } $1 == "chcon" && substr($0, length($1 $2) + 3) == ENVIRON["P"] { r = $2 } END { print r }' "$W/inst/perm.log")"
}
SYSCON=u:object_r:system_file:s0 VENCON=u:object_r:vendor_file:s0
: > "$W/inst/perm.log"
pfile 600 tree/a; pfile 777 tree/sub/b; pfile 600 ven/c; pfile 600 one; pfile 600 odd; pfile 600 beside
chmod 700 "$IP/tree/sub"
iperm 'set_perm_recursive "$IP/tree" 0 0 0755 0644; set_perm_recursive "$IP/ven" 0 2000 0755 0755 $VENCON; set_perm "$IP/one" 0 2000 0750'
check "installer set_perm_recursive: folders and files get their modes, the owner and the system label" \
    '[ "$(perm tree), $(perm tree/sub), $(perm tree/a), $(perm tree/sub/b)" = "755 0:0 $SYSCON, 755 0:0 $SYSCON, 644 0:0 $SYSCON, 644 0:0 $SYSCON" ]'
check "installer set_perm_recursive: a given label is used" '[ "$(perm ven), $(perm ven/c)" = "755 0:2000 $VENCON, 755 0:2000 $VENCON" ]'
check "installer set_perm: one file, nothing beside it" '[ "$(perm one), $(perm beside)" = "750 0:2000 $SYSCON, 600 - -" ]'
check "installer set_perm: a refused label fails the call but owner and mode are set" \
    '! iperm '\''set_perm "$IP/odd" 0 0 0755 0644'\'' && [ "$(perm odd)" = "755 0:0 -" ]'
pfile 755 outside/tool; pfile 600 outside/dir/f; chmod 750 "$IP/outside/dir"; pfile 600 links/file
ln -s "$IP/outside/tool" "$IP/links/tool"; ln -s ../outside/dir "$IP/links/dir"; ln -s nowhere "$IP/links/dangling"
iperm 'set_perm_recursive "$IP/links" 0 0 0755 0644'
check "installer set_perm_recursive: what the links of a module point to stays as it is" \
    '[ "$(perm links/file), $(perm outside/tool), $(perm outside/dir), $(perm outside/dir/f)" = "644 0:0 $SYSCON, 755 - -, 750 - -, 600 - -" ]'
pfile 600 "blank/My Font.ttf"; pfile 600 "blank/My Tones/a b.ogg"; chmod 700 "$IP/blank/My Tones"
iperm 'set_perm_recursive "$IP/blank" 0 0 0755 0644'
check "installer set_perm_recursive: names with blanks get mode, owner and label too" \
    '[ "$(perm "blank/My Font.ttf"), $(perm "blank/My Tones"), $(perm "blank/My Tones/a b.ogg")" = "644 0:0 $SYSCON, 755 0:0 $SYSCON, 644 0:0 $SYSCON" ]'
pfile 644 mod/system/app/Player/Player.apk; chmod 755 "$IP/mod/system/app/Player"
iperm 'mark_replace "$IP/mod/system/app/Player"; mark_replace "$IP/mod/system/app/Bloat"'
check "installer mark_replace: every app can open the replaced folder, only its owner writes to it" \
    '[ "$(stat -c %a "$IP/mod/system/app/Player" "$IP/mod/system/app/Bloat" | tr "\n" " ")" = "755 755 " ]'

echo "--- kernel/tools probes, evaluated by make against a made-up kernel source tree"
KT="$TREE/kernel/tools" K="$W/ksrc"
printf 'print:\n\t@printf "%%s\\n" "$(ccflags-y)"\n' > "$W/print.mk"
kmk() { # kmk <fragment> [target]: stdout and exit status of the fragment for the tree $K
    make -s -f "$KT/$1" -f "$W/print.mk" srctree="$K" objtree="$K" REPO_NAME=KSU VERSION=5 PATCHLEVEL=10 "${2:-print}" 2>/dev/null
}
mkdir -p "$K/include/linux" "$K/kernel" "$K/security/selinux/include" "$K/security/selinux/ss"
printf 'struct user_struct *alloc_uid(kuid_t);\n' > "$K/include/linux/sched.h"
printf 'int seccomp_filter;\n' > "$K/kernel/seccomp.c"
printf 'int seccomp;\n' > "$K/include/linux/seccomp.h"
kmk kernel_compat.mk > "$W/kcompat.out"
check "kernel_compat.mk: alloc_uid(kuid_t) in include/linux/sched.h sets KSU_HAS_MODERN_ALLOC_UID" \
    'grep -qw -- -DKSU_HAS_MODERN_ALLOC_UID "$W/kcompat.out"'
check "kernel_compat.mk: a missing put_seccomp_filter is reported as not found" \
    'grep -qx -- "-- KSU/compat: put_seccomp_filter not found" "$W/kcompat.out" && grep -qw -- -DKSU_OPTIONAL_SECCOMP_FILTER_RELEASE "$W/kcompat.out"'
for f in selinuxfs.c ss/status.c ss/services.c hooks.c; do printf '/* no static declarations */\n' > "$K/security/selinux/$f"; done
printf 'struct selinux_ss;\n' > "$K/security/selinux/include/security.h"
kmk static_export_check.mk > "$W/kexport.out"; kx=$?
check "static_export_check.mk: the sidtab check is labelled sidtab" \
    '[ "$kx" = 0 ] && grep -qx -- "-- KSU/symbol_export: export sidtab found" "$W/kexport.out" && [ "$(grep -c "context_struct_compute_av" "$W/kexport.out")" = 1 ]'
rm "$K/security/selinux/selinuxfs.c"
kmk static_export_check.mk > "$W/kexport-missing.out"; kx=$?
check "static_export_check.mk: an unreadable source fails the check" \
    '[ "$kx" != 0 ] && grep -qF "export write_op in your kernel'"'"'s selinuxfs.c" "$W/kexport-missing.out"'

check "no bare kill ran (only setpriv as the build user)" '[ ! -e "$W/logs/bare-kill" ]'

echo
echo "forgejo tests: $npass passed, $nfail failed"
[ "$nfail" = 0 ]
