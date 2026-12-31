"""Verify locally built Pebble APKs using the Android SDK. No phone or network access."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile


def find_aapt2() -> Path:
    executable = "aapt2.exe" if os.name == "nt" else "aapt2"
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if not os.environ.get(key):
            continue
        folder = Path(os.environ[key]) / "build-tools"
        versions = [p for p in folder.glob("*") if re.fullmatch(r"\d+\.\d+\.\d+", p.name)]
        for version in sorted(versions, key=lambda p: tuple(map(int, p.name.split("."))), reverse=True):
            tool = version / executable
            if tool.is_file():
                return tool
    raise ValueError("Set ANDROID_HOME or pass --aapt2 with the Android SDK tool path.")


def check(apk: Path, aapt2: Path, *, wallet_only: bool = False) -> list[str]:
    def dump(*args: str) -> str:
        output = subprocess.check_output([str(aapt2), "dump", *args], stderr=subprocess.PIPE)
        return output.decode("utf-8")

    manifest = dump("xmltree", str(apk), "--file", "AndroidManifest.xml")
    info = dump("badging", str(apk))
    package = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", info)
    if not package or package[1] not in {"com.quietledger.app", "com.quietledger.app.debug"}:
        raise ValueError("Expected a Pebble APK.")
    problems = []
    permissions = re.findall(r"(?m)^uses-permission(?:-sdk-\d+)?: name='([^']+)'", info)
    if len(permissions) != len(re.findall(r"(?m)^\s*E: uses-permission\b", manifest)):
        problems.append("incomplete permission listing")
    allowed = {
        "android.permission.FOREGROUND_SERVICE", "android.permission.POST_NOTIFICATIONS",
        "android.permission.RECEIVE_BOOT_COMPLETED", "android.permission.WAKE_LOCK",
        package[1] + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
    }
    if "android.permission.POST_NOTIFICATIONS" not in permissions:
        problems.append("missing local notification permission")
    for permission in sorted(set(permissions) - allowed):
        problems.append("unexpected permission " + permission)
    if "com.sunyt.testdemo" in manifest or "CampusAccessibilityService" in manifest:
        problems.append("retired campus service or target package")
    for binding in ("BIND_ACCESSIBILITY_SERVICE", "BIND_NOTIFICATION_LISTENER_SERVICE"):
        if sum("android.permission." + binding in line for line in manifest.splitlines()) != 1:
            problems.append("expected exactly one " + binding)

    if wallet_only:
        if '"cmb.pb"' in manifest:
            problems.append("bank application in manifest queries")
        packages = re.findall(r'E: package\b[^\n]*\n\s*A: [^\n]*:name\([^)]*\)="([^"]+)"', manifest)
        if sorted(packages) != ["com.eg.android.AlipayGphone", "com.tencent.mm"]:
            problems.append("unexpected application visibility outside the two wallets")
        # Resource file paths can be shortened in release APKs. Follow the metadata ID
        # into the compiled resource table, then check every configuration of that XML.
        metadata = re.findall(r':name\([^)]*\)="android\.accessibilityservice"[^\n]*\n'
                              r'\s*A: [^\n]*:resource\([^)]*\)=@(0x[0-9a-fA-F]+)', manifest)
        resources = dump("resources", str(apk)).splitlines()
        paths: set[str] = set()
        active = False
        for line in resources:
            if line.lstrip().startswith("resource "):
                active = len(metadata) == 1 and line.lstrip().startswith(f"resource {metadata[0]} xml/")
            elif active and (file := re.search(r"\(file\) (res/\S+\.xml)\b", line)):
                paths.add(file[1])
        if not paths:
            problems.append("cannot verify compiled accessibility configuration")
        for path in sorted(paths):
            service = dump("xmltree", str(apk), "--file", path)
            if ":canTakeScreenshot(" in service:
                problems.append("accessibility screenshot capability")
            targets = re.findall(r':packageNames\([^)]*\)="([^"]+)"', service)
            if len(targets) != 1 or sorted(targets[0].split(",")) != ["com.eg.android.AlipayGphone", "com.tencent.mm"]:
                problems.append("accessibility targets must be WeChat and Alipay only")
    with zipfile.ZipFile(apk) as archive:
        entries = archive.namelist()
        if any(re.search(r"(?i)^assets/ocr/|\.onnx$|onnx[-_]?runtime", name) for name in entries):
            problems.append("OCR model, library or obsolete runtime notice")
        if not {"assets/LICENSE", "assets/THIRD_PARTY_NOTICES.md",
                "assets/licenses/Apache-2.0.txt", "assets/licenses/Gradle-NOTICE.txt"} <= set(entries):
            problems.append("missing bundled license or notice")
        if "classes.dex" not in entries:
            problems.append("missing program code")
        retired = (
            b"Lai/onnxruntime/", b"/core/engine/ocr/", b"/feature/capture/ecard/",
            b"/CampusBillParser", b"/CampusLedgerWriter", b"/LegacyCampusTransfers", b"/RpaStateMachine",
            b"/CampusEcardCaptchaOcr", b"/CampusAccessibilityService", b"/CampusEcardSyncWorker",
            b"/CampusEcardApiClient", b"/CampusRpaCoordinator", b"webvpn.neu.edu.cn", b"pass.neu.edu.cn",
        )
        # These structural checks complement the service tests for explicit
        # initiation, pending rows, the per-run limit and safe navigation.
        conflict_code = {
            b"/WeChatDetailReader;", b"/WeChatPaymentDetail;", b"/WeChatCmbMatcher;",
            b"pendingRows", b"canInspect", b"confirmDetail", b"wechatRowNode", b"isActiveBillSyncFor",
            b"seenOrders", b"wechat_detail", b"wx-detail",
        }
        found = set()
        if wallet_only:
            retired += (
                b"/CmbAccessibilityPatrol", b"/CmbAccessibilityHandler", b"/CmbNodeDriver",
                b"/CmbQueryCache", b"/CmbQueryDriver", b"/CmbAccessibilityService",
                b"takeScreenshot", b"takeScreenshotOfWindow",
            )
        for name in entries:
            if re.fullmatch(r"classes\d*\.dex", name):
                code = archive.read(name)
                if wallet_only:
                    found.update(marker for marker in conflict_code if marker in code)
                if any(marker in code for marker in retired):
                    problems.append("retired feature code in " + name)
        # Published 1.3.0 has neither detail class. A build with either one
        # must include the components used for conflict-only verification.
        if found.intersection({b"/WeChatDetailReader;", b"/WeChatPaymentDetail;", b"wechatRowNode"}) and found != conflict_code:
            problems.append("incomplete WeChat conflict verification components")
    print(f"{package[1]} {package[3]} ({package[2]}), {apk.stat().st_size / 1048576:.2f} MiB, "
          f"{len(permissions)} permissions, {len(problems)} findings")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt2", type=Path, help="Android SDK build-tools aapt2 binary")
    parser.add_argument("--wallet-only", action="store_true",
                        help="Also verify that the current build only targets WeChat and Alipay for accessibility.")
    parser.add_argument("apk", type=Path, nargs="+")
    args = parser.parse_args()
    tool = args.aapt2 or find_aapt2()
    failed = False
    for apk in args.apk:
        for issue in check(apk, tool, wallet_only=args.wallet_only):
            failed = True
            print("BLOCK " + issue)
    return int(failed)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        sys.exit(f"APK check incomplete. {error}")
