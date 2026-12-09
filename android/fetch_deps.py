"""从阿里云 Maven 镜像拉取离线构建 Kotlin 所需的 jar（约 120MB）。"""
import subprocess
import sys
from pathlib import Path

BASE = "https://maven.aliyun.com/repository/public"
DEPS = {
    "kotlin-compiler-embeddable.jar": "org/jetbrains/kotlin/kotlin-compiler-embeddable/2.1.0/kotlin-compiler-embeddable-2.1.0.jar",
    "kotlin-stdlib.jar": "org/jetbrains/kotlin/kotlin-stdlib/2.1.0/kotlin-stdlib-2.1.0.jar",
    "coroutines.jar": "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.1/kotlinx-coroutines-core-jvm-1.8.1.jar",
    "kotlin-script-runtime.jar": "org/jetbrains/kotlin/kotlin-script-runtime/2.1.0/kotlin-script-runtime-2.1.0.jar",
    "kotlin-reflect.jar": "org/jetbrains/kotlin/kotlin-reflect/2.1.0/kotlin-reflect-2.1.0.jar",
    "trove4j.jar": "org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar",
    "annotations.jar": "org/jetbrains/annotations/24.1.0/annotations-24.1.0.jar",
}

dest = Path(__file__).resolve().parent / "_dl"
dest.mkdir(exist_ok=True)
for name, path in DEPS.items():
    out = dest / name
    if out.exists() and out.stat().st_size > 10_000:
        print(f"skip {name}")
        continue
    print(f"download {name}")
    subprocess.run(["curl", "-sL", "-o", str(out), f"{BASE}/{path}"], check=True)
print("done")
