# BakaSU fork: what it ships and how to check a release

This repository is a fork of [Baka-SU/BakaSU](https://github.com/Baka-SU/BakaSU). It carries
upstream's code (merged and reviewed in `main`, never rebased) plus fork commits, and it
releases the manager from its own pipeline in `.forgejo/`. Upstream's `.github/workflows`
are kept as they are and do not run here.

## What a release contains

- One APK per release, **arm64-v8a only**: `BakaSU-<tag>-arm64-v8a.apk`, tag
  `<upstream versionName>-ci<run number>`. Upstream also ships armeabi-v7a, x86_64, riscv64 and
  universal APKs, a Wear OS manager and x86_64 kernel modules; this fork does not build those.
- `ksud` (aarch64) inside the APK embeds `ksuinit` and a `kernelsu.ko` for every KMI of
  upstream's `.github/workflows/build-lkm.yml`; each release body names them in its line
  `Kernel modules (DDK <ddk_release>): <kmi> ...`. The modules are built in upstream's DDK images
  (`ghcr.io/ylarod/ddk-min:<kmi>-<ddk_release>`), pinned by digest in
  `.forgejo/manager-ci.sh`.
- The release body lists the version, versionCode, the package name, the built commit, the upstream
  commit it contains, the APK sha256, the signing certificate (also as a dynamic manager
  signature) and the KMIs of the embedded modules, then
  the commits of `main` (first parent, the newest 50) since the previous fork release in the
  built commit.

## Signing certificate

Releases are signed with the fork key (APK signature scheme v2 only). Its certificate, as
the kernel checks it (`kernel/manager/apk_sign.c`):

- size 725 (0x2d5)
- sha256 `572983b8a1be2134c6768f6505109ebe45f0796d78004a700c6d321c41e0efc8`

The embedded `kernelsu.ko` modules accept a manager with this certificate, with upstream's, with
tiann/KernelSU's or KOWX712/KernelSU's (they are built with `CONFIG_KSU_MULTI_MANAGER_SUPPORT`, as
upstream's are), and the one registered as dynamic manager. A kernel
built from `kernel/` always accepts it as a built-in manager signature
(`EXPECTED_SIZE_IVANGOTOY` / `EXPECTED_HASH_IVANGOTOY` in `kernel/manager/manager_sign.h`), also
with `CONFIG_KSU_MULTI_MANAGER_SUPPORT` off: the kernel recognises the manager at boot without
`ksud` or a dynamic manager entry, and keeps `/data/adb/ksud` writable for it, so the manager
can install its own `ksud`.

## Checking a downloaded APK

```sh
sha256sum BakaSU-<tag>-arm64-v8a.apk                     # = "APK sha256" in the release body
python3 .forgejo/apk-cert.py BakaSU-<tag>-arm64-v8a.apk  # prints: 725 572983b8a1be...0efc8
```

Without a checkout of this repository, `apksigner` from the Android SDK build-tools prints the
same certificate sha256:

```sh
apksigner verify --print-certs BakaSU-<tag>-arm64-v8a.apk  # "V2 Signer: certificate SHA-256 digest: 572983b8...0efc8"
```

## Updates and reporting problems

Releases are published only on the Releases page of the Forgejo repository,
<https://git.digtvbg.com/ivangotoy/BakaSU/releases>; mirrors of the repository carry no
release files. Since the manager's update check is off (see below), follow new releases with
the page's feed, <https://git.digtvbg.com/ivangotoy/BakaSU/releases.rss>.

Report problems with a fork release (the APK, its signing certificate, the release pipeline
or the behaviour listed below) in this repository's issues. Report everything else to
upstream; `SECURITY.md` is upstream's text.

## Release pipeline (`.forgejo/workflows/manager-release.yml`, dispatched by hand on `main`)

`.forgejo/manager-ci.sh` builds the dispatched commit as an unprivileged user, signs the APK
as root afterwards, then drafts the release, uploads the APK, downloads it back, compares the
sha256 and publishes. A failure before publishing deletes the draft; a killed run, or one
whose request to find, read or delete the draft fails, leaves it. Of the checks that stop
a run (inputs, digests, existing tags, the download back and more), these need a change in
the repository:

- upstream `main` has commits that are not in the built commit; the log lists them (count and
  the newest 20). Merge and review them in `main` first.
- upstream's DDK workflows no longer match the pins: the `ddk_release` default of
  `.github/workflows/ddk-lkm.yml` differs from `DDK_RELEASE`, or the KMI list of
  `.github/workflows/build-lkm.yml` differs from the KMIs of `DDK_IMAGES`. To update the pins,
  run `.forgejo/ddk-pins.sh <ddk_release>` (needs network access to ghcr.io) and replace the
  `DDK_RELEASE`, `DDK_REPO` and `DDK_IMAGES` lines of `.forgejo/manager-ci.sh` with its output.
  An image published as an index of platforms is pinned by its linux/amd64 image manifest.
- the signed APK's certificate is not the one above (`MANAGER_CERT_SIZE`,
  `MANAGER_CERT_SHA256` in `.forgejo/manager-ci.sh`), or is larger than the 1024 bytes the
  kernel modules of earlier releases accept.

Upstream's tags whose name has other characters than `A-Z a-z 0-9 . _ + -` are left out of the build
(the log names them): the version of the build comes from the tags and gets into its command lines.

## Behaviour that differs from upstream

- `ksud soft-reboot` refuses while a module install is running (exit status non-zero, message
  "a module install is running; soft reboot refused", which the manager shows when its soft
  reboot is refused), and no module install can start until
  the emulated reboot has applied the staged module updates (post-fs-data). This includes
  `ksud module install` run by a post-fs-data script during a soft reboot.
- A module install that was killed before it finished (process killed or crashed) is
  undone at the next boot, or at the next install of that module: its partial
  `modules_update/<id>` is dropped, never applied, and an earlier staged update of the module
  comes back.
- Only one module install runs at a time; a second one is refused ("another module install is
  running"). A failed install, also one whose zip cannot be unpacked completely, leaves the
  installed module, its disable and remove markers and an earlier staged update as they were.
- In a module's `customize.sh`, `set_perm_recursive` changes the target of a symlink only when
  that is a file of the module itself. `REPLACE` works with the built-in installer: each folder
  named there is made, marked opaque and gets mode 755; upstream's installer calls a function it
  does not have.
- When a module is removed at boot, its `uninstall.sh` is waited for until the time of the boot
  stage is used up, but at least 2 seconds; then the start goes on. A line of a `system.prop` that
  cannot be read or set is skipped, the other lines count.
- `ksud module action <id>` ends with a non-zero status when the script fails, and is refused
  while the same action still runs. `ksud module config set <key> <value>` takes a value that
  begins with a dash; the values `-t`, `--temp`, `--stdin` and `--` need a `--` before them.
- After a start in safe mode `ksud feature save` is refused while there are saved features that
  this start has not loaded; `ksud feature save <id>` saves one feature. A feature that a module
  manages keeps the user's saved value. `ksud feature load` ends with a non-zero status when the
  kernel refuses a feature that this ksud knows.
- `ksud boot-patch -b <image>` takes the KMI from that image when it can be read there, not from
  the running kernel. It keeps the image's list of blocked modules unless `--block-modules` is
  given; an invalid list, or one that is the default of an earlier ksud, becomes the current
  default. An image that is larger than the partition is not flashed, an output file whose name
  was not given never overwrites another, and `ksud boot-restore` uses a backup only when its sha1
  matches.
- `ksud susfs config` refuses a relative path, and settings that no start could apply (a too long
  path, a too long uname). `ksud susfs config restore` leaves such paths and unames out and prints
  them; a relative path that exists from `/` is kept as an absolute one. It also leaves out open
  redirects to a file that not only root can change, that is missing outside `/data/adb`, or that
  lies in `/proc`, `/sys` or `/mnt`, and saves the others without links; `open_redirect add` takes
  any file. A SUSFS config file that cannot be read is reported by these commands and only `restore`
  replaces it; a start then uses the defaults.
- `su` finds the program also after an option with its value attached (`su -g1000 <user>
  <program>`), and takes arguments that are not valid UTF-8.
- `ksud unload` tries for up to 2 seconds to remove the kernel module and ends with status 1 when
  it is still loaded.
- While the jailbreak (`ksud late-load --magica`) runs, its root adb listens on the phone itself only,
  on Android 11 and newer; adbd of older versions listens on the network as well.
- With an unusable retention value the root log is still written and no log is removed; upstream
  writes none then. Logs dated by a clock that was not set yet count as logs of the day they are
  found.
- In the kernel: names of blocked modules match with a dash or an underscore, a root grant changed
  after the start has completed is on the disk at once, and manager certificates up to 4096 bytes
  are accepted. An APK in which Android would not look for a v2 signature (the central directory does
  not end at the end record, or a ZIP64 locator stands before it) is never a manager; `ksud` finds no
  signature in it either.
- An app with a restricted root profile gets the capabilities of the profile and no others. With the
  manual or SuSFS hook, `su` also gets `CAP_DAC_READ_SEARCH` for the start of `ksud`.
- The manager's own update check is off, and the two switches for it in the settings (manager
  updates, beta updates) do not turn it on: fork releases are signed with another key than
  upstream's.
- The manager counts an APK signed with the fork key above as official, so a fork release
  does not show the "not the official manager" warning on the home page. Upstream's key counts
  as before; the kernel's registered dynamic manager counts too, which it does not upstream.
- A module or script zip that the manager has downloaded is refused when the file in `Download` was
  changed since. Launch and Restart start one activity of the app and pass nothing else on.
- A module's WebUI shows only pages of the module in frames, no other site and no server on
  `127.0.0.1`: every frame could run root commands. Scripts, images and requests to other sites work.

## Tests of the pipeline

`.forgejo/tests/run.sh` runs the pipeline modes offline against fixture repositories, a fake
forge and registry, and stub build tools. Run it only in a disposable container as an
unprivileged user, from the repository root, for example (`<image>`: an x86_64 one with bash,
git, python3, make and awk):

```sh
docker run --rm --network none --user 1000:1000 -v "$PWD:/src:ro" -w /src -e TMPDIR=/tmp \
    -e HOME=/tmp <image> bash .forgejo/tests/run.sh
```

It stubs the commands that build mode runs as root (`setpriv`, `kill`, `chroot`) and turns
off bash's builtin `kill` in the scripts it runs, but a test that reached a real `kill -9 -- -1`
would end every process of the user running it.
