"""Check the exact Git index and reachable history before publishing. No uploads."""
from __future__ import annotations

import hashlib
import io
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]

# Wrapper, sample data and the approved release artwork are reviewed separately.
PINNED = {
    "01-home.png": "712c8a8f253a404f365cf8e6108f4282741ffdcf18d8bf1c03bd4c71ff6e11d4",
    "02-ledger.png": "092e4f4472ca40299e78e59c1630ef4409e1d61af64064640751fdeb36c0423a",
    "03-inbox.png": "bc6efd8dfedb58074d33961141dd35184b923f4e68262c3cc1de774a4181631b",
    "04-statistics.png": "c43c3fc6c11f0f33c2a5bcffe886cb28ba108a144a002ec235e15e114f16d0e5",
    "05-merchants.png": "a5c919b31487ff1a18146dab290bff80fb115bee4c8b73522288041c22109b2f",
    "06-savings.png": "c60fcd59a2c5bf8a03f16894455a0a6162542da59241f79d6b75f3ff6ff45280",
    "pebble.svg": "69a957ffe5144e6a62899e51ac1975756918fa56c7b53137afee7da7a008fea5",
    "gradle/wrapper/gradle-wrapper.jar": "7d3a4ac4de1c32b59bc6a4eb8ecb8e612ccd0cf1ae1e99f66902da64df296172",
    "fixtures/neu_campus/n2.xml": "e0bf1c9e1ce033f32ce9b3b9c9b0ab1bdfc8ac075e5032518d0dc6390b6f5221",
    "fixtures/neu_campus/n3.xml": "774d2a1cfb6b1935b87ca42b0e2c636b74af9e1fc5b0d8260f82e7bc3e1c27e5",
    "fixtures/neu_campus/n4.xml": "68e3b8eca020353fa6575fa1f57e927b5fbcb1d0eea72c2f1d13d0bf87ee238e",
    "fixtures/neu_campus/records.json": "24d1f5ee233fbd16b07e8bf9a60c45af1f3600ba22099ef66301bd69ec0cdf78",
}

HISTORICAL_ARTWORK = {
    "01-home.png": {
        "62cb80617e796abf54e7f264a076ccab199e319268ec3ac470f5cef25de188d4",
        "d02cc182cae8cd2a20829d288f3e734d7377a43272f01c098ce586cc81e7315c",
    },
    "02-ledger.png": {"c222ca801043280de53cc7432294272bf3c220d46cb1bb053e4c9006cd90b864"},
}

# These files can occur in pre-1.2 commits only. Their exact old hashes remain mandatory.
RETIRED = {
    "app/src/main/assets/ocr/PP-OCRv6_det_small.onnx": "090f04abcd9d9a7498bc4ebf677e4cb9bdce1fe4197ddb7e529f1ef44e1ff94f",
    "app/src/main/assets/ocr/PP-OCRv6_rec_small.onnx": "6f327246b50388f3c176ae304bd95767ea6dc0c9ae92153ef8cbe210b3c14884",
    "ONNX-Runtime.txt": "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c",
    "licenses/ONNX-Runtime.txt": "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c",
}

SINGLE_FILES = {
    ".gitattributes", ".gitignore", "README.md", "LICENSE", "THIRD_PARTY_NOTICES.md",
    "RELEASE_NOTES.md", "SHA256SUMS.txt", "使用教程.md", "隐私与权限.md",
    "Apache-2.0.txt", "Gradle-NOTICE.txt",
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
    "gradle/wrapper/gradle-wrapper.properties", "app/build.gradle.kts", "app/src/main/AndroidManifest.xml",
    "app/src/main/assets/rules/categories_v1.json", "design/prototype.html", "design/ui_tokens.json",
    "tools/check_public.py", "tools/check_offline_apk.py",
}
SOURCE = re.compile(
    r"进度\.md|app/src/(?:main|test)/java/(?:[\w]+/)+[\w]+\.kt"
    r"|app/src/(?:main|debug)/res/[\w-]+/[\w.-]+\.xml"
    r"|app/schemas/com\.quietledger\.app\.core\.database\.AppDatabase/\d+\.json"
    r"|licenses/[\w.-]+\.txt|(?:docs|\.github/ISSUE_TEMPLATE)/[\w.-]+\.md"
)

# Never print the matched value. These heuristics do not replace human review.
RULES = {
    "local path": r"(?:[a-z]:[\\/]+(?:users|documents and settings)[\\/]+|(?<![\w.])/(?:home|users)/)[^\\/\s]+|file\:(?:/+|\\+)",
    "private key": r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----",
    "access token": r"\b(?:gh[pousr]_[\w]{27,}|github_pat_[\w]{35,}|(?:AKIA|ASIA)[A-Z0-9]{16}\b|"
                    r"AIza[\w-]{35}\b|sk-(?:proj-|svcacct-)?[\w-]{22,}|xox[baprs]-[\w-]{10,}|glpat-[\w-]{20,})",
    "authorization": r"(?<!\w)(?:Bearer\s+[\w./+=-]{14,}|eyJ[\w-]{8,}\.eyJ[\w-]{8,}\.[\w-]{10,})",
    "login cookie": r"(?:wengine_vpn_ticket|ASP\.NET_SessionId|JSESSIONID|PHPSESSID|CASTGC)=(?!demo_)[\w./+=-]{6,}",
    "secret assignment": r"""\b(?:storePassword|keyPassword|password|passwd|api_?key|access_?token|refresh_?token|client_?secret)["']?\s*[:=]\s*["'][^"'\r\n$]{4,}["']""",
    "signing property": r"(?m)^\s*(?:keyPassword|storePassword|storeFile|keyAlias)\s*=\s*(?!\s*(?:keystoreProperties\b|rootProject\.file\(storePath\)))\S+",
    "URL credentials": r"https?://[^/\s:@]+:[^/\s@]+@|[?&](?:access_token|token|ticket|api_?key)=[\w./+=-]{10,}",
    "phone": r"(?<![\da-z])(?:\+?86[ -]?)?1[3-9]\d{9}(?![\da-z])",
    "identity number": r"(?<!\d)[1-8]\d{5}(?:19|20)\d\d[01]\d[0-3]\d\d{3}[\dX](?!\d)",
    "private email": r"\b[\w.+-]+@(?!(?:[\w.-]+\.)?(?:example\.(?:com|org|net)|users\.noreply\.github\.com|invalid)\b)[\w.-]+\.[a-z]{2,}\b",
    "device record needs review": r"(?:真机|实机|真实账单|实测样本)(?:记录|订单|原始|样本|流水|[:：， ]){0,6}\s*\d{1,2}(?:[-/月])\d{1,2}",
    "possible real account": r"(?:尾号|尾號|银行卡号|订单号|学号|卡号|身份证号)\s*[:：]?\s*(?!00000042\b)\d{8,}",
    "private IP": r"(?<![\w.])(?:192\.168|10\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}(?![\w.])",
}
CHECKS = {name: re.compile(pattern, re.IGNORECASE) for name, pattern in RULES.items()}


def git(*args: str, data: bytes = b"") -> bytes:
    return subprocess.run(
        ["git", "--no-optional-locks", "-C", str(ROOT), *args],
        input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
        env={**os.environ, "GIT_TERMINAL_PROMPT": "0", "GIT_NO_LAZY_FETCH": "1", "GIT_NO_REPLACE_OBJECTS": "1"},
    ).stdout


def findings(text: str) -> list[str]:
    result = []
    for label, rule in CHECKS.items():
        match = rule.search(text)
        if match:
            result.append(f"{label} (line {text.count(chr(10), 0, match.start()) + 1})")
    return result


def inspect(path: str, contents: bytes, *, index: bool) -> list[str]:
    if index and path in RETIRED:
        return ["retired OCR asset or notice in current release"]
    if path in PINNED or path in RETIRED:
        digest = hashlib.sha256(contents).hexdigest()
        expected = PINNED.get(path, RETIRED.get(path))
        if digest != expected and (index or digest not in HISTORICAL_ARTWORK.get(path, ())):
            return ["unreviewed binary, illustration or fixture"]
        if path.endswith((".onnx", ".jar", ".png")):
            return []
    elif path not in SINGLE_FILES and not SOURCE.fullmatch(path):
        return ["outside publication allowlist"]
    try:
        text = contents.decode("utf-8")
    except UnicodeDecodeError:
        return ["not UTF-8"]
    if "\0" in text:
        return ["unexpected binary content"]
    # Kotlin's qualified this can look like an email. Restrict the exception to a method
    # call in a test assignment using this file's own class as the receiver label.
    if path.startswith("app/src/test/") and path.endswith("Test.kt"):
        owner = re.escape(Path(path).stem)
        if re.search(rf"(?m)^class {owner}\b", text):
            text = re.sub(rf"(?m)^([ \t]*val \w+ = this)@(?={owner}\.\w+\()", r"\1 ", text)
    issues = findings(text)
    if index and (path.startswith("app/src/main/") or path.endswith(".gradle.kts")):
        if re.search(r"(?i)onnxruntime|webvpn\.neu\.edu\.cn|\.engine\.ocr\b|CampusEcard(?:ApiClient|SyncWorker|LoginScreen)", text):
            issues.append("retired campus client or OCR dependency")
    return issues


def main() -> int:
    if Path(os.fsdecode(git("rev-parse", "--show-toplevel").strip())).resolve() != ROOT:
        raise ValueError("not at repository root")
    if git("rev-parse", "--is-shallow-repository").strip() != b"false":
        raise ValueError("incomplete history")
    problems = 0
    seen: dict[tuple[str, bytes], str] = {}

    def complain(label: str, reason: str) -> None:
        nonlocal problems
        problems += 1
        if problems <= 30:
            print(f"BLOCK {label}: {reason}")

    def scan(tree: bytes, index: bool, ref: str) -> set[str]:
        paths = set()
        for raw in tree.split(b"\0"):
            if not raw:
                continue
            meta, name = raw.split(b"\t", 1)
            path = name.decode("utf-8")
            mode, field2, field3 = meta.split()
            obj = field2 if index else field3
            paths.add(path)
            safe = path if not findings(path) and (path in PINNED or path in RETIRED or path in SINGLE_FILES or SOURCE.fullmatch(path)) else "[path withheld]"
            label = f"{ref} {safe}"
            if mode not in (b"100644", b"100755") or (index and field3 != b"0"):
                complain(label, "unmerged file, symlink or submodule")
                continue
            if index and path == "gradlew" and mode != b"100755":
                complain(label, "missing execute permission")
            if (path, obj) in seen:
                continue
            seen[path, obj] = label
            if findings(path):
                complain(label, "sensitive filename")
        return paths

    current = scan(git("ls-files", "--stage", "-z"), True, "index")
    for missing in sorted((set(PINNED) | SINGLE_FILES) - current):
        complain(missing, "required file missing from index")
    commits = git("rev-list", "--all").splitlines()
    for raw_id in commits:
        rev = raw_id.decode("ascii")
        metadata = git("cat-file", "commit", rev).decode("utf-8", "replace")
        # GitHub signs web commits with its own public committer address.
        metadata = re.sub(r"(?m)^committer GitHub <noreply@github\.com> ", "committer GitHub ", metadata)
        for issue in findings(metadata):
            complain(rev[:12], issue)
        scan(git("ls-tree", "-r", "-z", rev), False, rev[:12])

    entries = list(seen.items())
    for pos in range(0, len(entries), 48):
        batch = entries[pos:pos + 48]
        query = b"".join(obj + b"\n" for (_, obj), _ in batch)
        stream = io.BytesIO(git("cat-file", "--batch", data=query))
        for (path, obj), label in batch:
            actual, kind, size = stream.readline().split()
            if actual != obj or kind != b"blob":
                raise ValueError("unexpected object")
            payload = stream.read(int(size))
            if len(payload) != int(size) or stream.read(1) != b"\n":
                raise ValueError("truncated file")
            # A Windows startup script must use the caller's JDK and Android SDK.
            if label == "index gradlew.bat" and re.search(
                rb"(?im)^[^\r\n]*(?:JAVA_HOME|ANDROID_HOME|ANDROID_SDK_ROOT)\s*=\s*[\"']?(?:[a-z]:[\\/]|\\\\)", payload
            ):
                complain(label, "machine-specific JDK or SDK path")
            for issue in inspect(path, payload, index=label.startswith("index ")):
                complain(label, issue)

    print(f"{len(current)} staged paths, {len(commits)} commits, {len(seen)} file revisions, {problems} findings")
    return 1 if problems else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError):
        sys.exit("Check incomplete. Verify Git, the repository root, UTF-8 paths and full local history.")
