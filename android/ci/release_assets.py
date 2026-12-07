"""Derive public release metadata from the actual signed APK."""

import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys


def main():
    apk, aapt, tag, output = sys.argv[1:]
    lines = subprocess.check_output([aapt, "dump", "badging", apk], text=True)
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", lines, re.M)
    minimum = re.search(r"^sdkVersion:'(\d+)'", lines, re.M)
    architectures = re.search(r"^native-code: (.+)$", lines, re.M)
    if not package or not minimum or not architectures:
        raise SystemExit("Android package metadata is missing.")
    app, code, name = package.groups()
    if app != "com.ftorrent.android" or tag != f"android-v{name}" or not re.fullmatch(r"\d+\.\d+\.\d+", name):
        raise SystemExit("The signed APK's application or version does not match the release tag.")
    destination = Path(output)
    destination.mkdir(parents=True, exist_ok=True)
    filename = f"Ftorrent-{name}.apk"
    checksum = hashlib.sha256()
    with Path(apk).open("rb") as binary:
        for block in iter(lambda: binary.read(1024 * 1024), b""):
            checksum.update(block)
    digest = checksum.hexdigest()
    shutil.copyfile(apk, destination / filename)
    (destination / f"{filename}.sha256").write_text(f"{digest}  {filename}\n", encoding="utf-8")
    record = {
        "schema": 1, "applicationId": app, "versionCode": int(code), "versionName": name,
        "minSdk": int(minimum.group(1)), "abis": re.findall(r"'([^']+)'", architectures.group(1)),
        "apkFilename": filename, "sha256": digest,
    }
    (destination / "ftorrent-android-release.json").write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
