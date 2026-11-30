#!/usr/bin/env python3
"""v1.4.6 regression check: every packageName in catalog.json must be
listed in AndroidManifest.xml <queries>, or getPackageInfo() throws
NameNotFoundException on Android 11+ and the store can never see that
app as installed (no Open, no Update — always Install).

Also a static tripwire for the stale-download rule: AppDownloader's
isDownloaded() must compare the saved vc_<id> against the app's
current versionCode, so a COMPLETE download for an older version is
not treated as "downloaded" (and its stale APK is never offered for
install). That check is static text only — it cannot prove runtime
behaviour; there is no Android test infra in this repo.

Usage: python3 tool/check_queries.py   (exit 0 = pass, 1 = fail)
"""
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CATALOG = ROOT / "catalog.json"
MANIFEST = ROOT / "android/app/src/main/AndroidManifest.xml"
DOWNLOADER = ROOT / "android/app/src/main/java/com/gohar/store/AppDownloader.kt"

failures = []

# 1. Every catalog packageName must be in <queries>.
catalog = json.loads(CATALOG.read_text(encoding="utf-8"))
apps = catalog["apps"] if isinstance(catalog, dict) else catalog
catalog_pkgs = sorted({a["packageName"] for a in apps if a.get("packageName")})

manifest = MANIFEST.read_text(encoding="utf-8")
queries_block = re.search(r"<queries>(.*?)</queries>", manifest, re.DOTALL)
if not queries_block:
    failures.append("AndroidManifest.xml has no <queries> block")
    queried = set()
else:
    queried = set(re.findall(r'<package\s+android:name="([^"]+)"', queries_block.group(1)))

missing = [p for p in catalog_pkgs if p not in queried]
extra = sorted(queried - set(catalog_pkgs))
print(f"catalog packages: {len(catalog_pkgs)}, in <queries>: {len(queried)}")
if missing:
    failures.append(f"catalog packages missing from <queries>: {missing}")
else:
    print("OK: every catalog packageName is in <queries>")
if extra:
    print(f"note: <queries> also lists non-catalog packages (harmless): {extra}")

# 2. Static tripwire: isDownloaded() must check the saved versionCode.
src = DOWNLOADER.read_text(encoding="utf-8")
m = re.search(r"fun isDownloaded\(.*?\)[^{]*\{(.*?)\n    \}", src, re.DOTALL)
if not m:
    failures.append("AppDownloader.kt: could not find isDownloaded() body")
else:
    body = m.group(1)
    if "vc_" not in body or "versionCode" not in body:
        failures.append(
            "AppDownloader.kt: isDownloaded() does not compare the saved "
            "vc_<id> against app.versionCode — a stale COMPLETE download "
            "would be treated as downloaded"
        )
    else:
        print("OK (static): isDownloaded() compares saved vc_<id> to versionCode")

if failures:
    for f in failures:
        print(f"FAIL: {f}", file=sys.stderr)
    sys.exit(1)
print("PASS")
