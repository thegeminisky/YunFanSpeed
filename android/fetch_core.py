"""下载 Xray 内核 AAR（2dust/AndroidLibXrayLite），抽出 arm64 的 .so 与 Java 类。

用法：python android/fetch_core.py
产物：android/jni/arm64-v8a/libgojni.so、android/libs/libv2ray.jar
"""
import os
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
AAR = ROOT / "_core" / "libv2ray.aar"
URL = "https://github.com/2dust/AndroidLibXrayLite/releases/download/v26.12.2/libv2ray.aar"
MIRROR = "https://ghfast.top/" + URL
IS_CI = os.environ.get("GITHUB_ACTIONS") == "true" or os.environ.get("CI") == "true"


def main():
    (ROOT / "_core").mkdir(exist_ok=True)
    if not (AAR.exists() and AAR.stat().st_size > 10_000_000 and zipfile.is_zipfile(AAR)):
        print("downloading libv2ray.aar (~59MB) ...")
        urls = (URL, MIRROR) if IS_CI else (MIRROR, URL)
        for url in urls:
            r = subprocess.run(["curl", "-fsSL", "--retry", "3", "-m", "1800", "-o", str(AAR), url])
            if r.returncode == 0 and AAR.exists() and AAR.stat().st_size > 10_000_000 and zipfile.is_zipfile(AAR):
                break
            if AAR.exists():
                AAR.unlink()
        else:
            sys.exit("下载失败，请手动放置 android/_core/libv2ray.aar")

    with zipfile.ZipFile(AAR) as z:
        so = z.read("jni/arm64-v8a/libgojni.so")
        jar = z.read("classes.jar")
    (ROOT / "jni" / "arm64-v8a").mkdir(parents=True, exist_ok=True)
    (ROOT / "libs").mkdir(exist_ok=True)
    (ROOT / "jni" / "arm64-v8a" / "libgojni.so").write_bytes(so)
    (ROOT / "libs" / "libv2ray.jar").write_bytes(jar)
    print(f"ok: so {len(so)//1048576} MB, classes {len(jar)//1024} KB")


if __name__ == "__main__":
    main()
