"""拉取离线构建所需的 Kotlin 编译器与 ZXing 核心 jar（支持阿里云与 Maven Central 自动容错）。"""
import os
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
IS_CI = os.environ.get("GITHUB_ACTIONS") == "true" or os.environ.get("CI") == "true"
BASES = (
    [os.environ["MAVEN_BASE"].rstrip("/")]
    if os.environ.get("MAVEN_BASE")
    else (
        ["https://repo1.maven.org/maven2", "https://maven.aliyun.com/repository/public"]
        if IS_CI
        else ["https://maven.aliyun.com/repository/public", "https://repo1.maven.org/maven2"]
    )
)

DL_DEPS = {
    "kotlin-compiler-embeddable.jar": "org/jetbrains/kotlin/kotlin-compiler-embeddable/2.1.0/kotlin-compiler-embeddable-2.1.0.jar",
    "kotlin-stdlib.jar": "org/jetbrains/kotlin/kotlin-stdlib/2.1.0/kotlin-stdlib-2.1.0.jar",
    "coroutines.jar": "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.1/kotlinx-coroutines-core-jvm-1.8.1.jar",
    "kotlin-script-runtime.jar": "org/jetbrains/kotlin/kotlin-script-runtime/2.1.0/kotlin-script-runtime-2.1.0.jar",
    "kotlin-reflect.jar": "org/jetbrains/kotlin/kotlin-reflect/2.1.0/kotlin-reflect-2.1.0.jar",
    "trove4j.jar": "org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar",
    "annotations.jar": "org/jetbrains/annotations/24.1.0/annotations-24.1.0.jar",
}

LIB_DEPS = {
    "zxing.jar": "com/google/zxing/core/3.5.3/core-3.5.3.jar",
}


def valid_jar(p: Path) -> bool:
    return p.exists() and p.stat().st_size > 10_000 and zipfile.is_zipfile(p)


def fetch_group(dest: Path, items: dict[str, str]):
    dest.mkdir(parents=True, exist_ok=True)
    for name, path in items.items():
        out = dest / name
        if valid_jar(out):
            print(f"skip {dest.name}/{name}")
            continue
        for base in BASES:
            url = f"{base}/{path}"
            print(f"download {dest.name}/{name} <- {base}")
            r = subprocess.run(["curl", "-fsSL", "--retry", "3", "-o", str(out), url])
            if r.returncode == 0 and valid_jar(out):
                break
            if out.exists():
                out.unlink()
        else:
            sys.exit(f"下载失败: {name}")


def main():
    fetch_group(ROOT / "_dl", DL_DEPS)
    fetch_group(ROOT / "libs", LIB_DEPS)
    print("done")


if __name__ == "__main__":
    main()
