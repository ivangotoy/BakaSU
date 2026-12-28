#!/usr/bin/env python3
"""Repack the release APK with ksud through upstream repack_apk.py (APK selection by file name,
ksud injection, strip, required-library check) and zipalign it, as upstream repack_apk_multi.py
does before it signs (upstream's workflow passes --no-strip there: a strip drops the LKM archive of
a repack-lkm ksud; the ksud built here embeds the modules at compile time). No signing here: .forgejo/manager-ci.sh signs as root after the build user's
processes are gone.

repack.py <workspace> <abi> <out apk>"""
import sys
from pathlib import Path

ws, abi, out = sys.argv[1:4]
sys.path.insert(0, ws)
import repack_apk as repack  # noqa: E402
import repack_apk_multi as multi  # noqa: E402

apks = [p for p in multi.find_all_apks("release") if multi.detect_arch_from_filename(p) == abi]
if len(apks) != 1:
    sys.exit(f"expected one {abi} release APK, found {len(apks)}")
ksud = repack.find_ksud_binaries_by_arch("release", [abi])
if abi not in ksud:
    sys.exit(f"ksud for {abi} not found")
strip = repack.find_strip_tool()
if strip is None:
    print("[WARN] strip tool not found; ksud is not stripped", file=sys.stderr)
zipalign = repack.find_android_tool("zipalign")
if zipalign is None:
    sys.exit("zipalign not found")
unaligned = Path(out + ".unaligned")
try:
    repack.repack_apk(apks[0], unaligned, [abi], ksud, strip)
    repack.assert_required_libs(unaligned, [abi])
    repack.run_cmd([str(zipalign), "-P", "16", "-f", "4", str(unaligned), out], "zipalign failed")
finally:
    unaligned.unlink(missing_ok=True)
