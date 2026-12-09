"""离线构建云帆测速 APK：aapt2 -> kotlinc -> R8 -> libdeflate-12 zip -> zipalign -> apksigner(v2+v3)。"""
import json
import os
import secrets
import shutil
import struct
import subprocess
import sys
import zipfile
import zlib
from pathlib import Path

try:
    import deflate as _libdeflate
except ImportError:
    _libdeflate = None

ROOT = Path(__file__).resolve().parent
PROFILE_FILE = ROOT / "local_profile.json"
PROFILE = json.loads(PROFILE_FILE.read_text(encoding="utf-8")) if PROFILE_FILE.exists() else {}
TOOLS = Path(
    os.environ.get("ANDROID_TOOLS")
    or PROFILE.get("android_tools")
    or str(ROOT.parent / "android-tools")
)
BT = TOOLS / "build-tools" / "android-14"
PLATFORM = TOOLS / "platforms" / "android-34" / "android.jar"
JDK = TOOLS / "jdk" / "jdk-17.0.20.1+1"
DL = ROOT / "_dl"
KOTLIN_CP = [
    DL / "kotlin-compiler-embeddable.jar", DL / "kotlin-stdlib.jar",
    DL / "coroutines.jar", DL / "kotlin-script-runtime.jar",
    DL / "kotlin-reflect.jar", DL / "trove4j.jar", DL / "annotations.jar",
]
KOTLIN_STDLIB = DL / "kotlin-stdlib.jar"
LIBS = sorted((ROOT / "libs").glob("*.jar"))
BUILD = ROOT / "build"
OUT = ROOT.parent / "dist"

PKG_PATH = ("com", "yunfan", "speed")
VERSION_CODE = os.environ.get("YUNFAN_VERSION_CODE", "20")
VERSION_NAME = os.environ.get("YUNFAN_VERSION_NAME", "2.1.4")
APK_NAME = f"YunFanSpeed-{VERSION_NAME}.apk"

# 匿名签名证书与本地密钥口令（均在 android/keystore/ 下 gitignore，绝不硬编码入源码）
KEYSTORE = ROOT / "keystore" / "yunfan.keystore"
PASS_FILE = ROOT / "keystore" / "store.pass"
KS_ALIAS = "yunfan"
KS_DNAME = "CN=YunFan, OU=YunFan, O=YunFan, C=US"


def run(cmd, **kw):
    print("  $", " ".join(str(c) for c in cmd[:3]), "..." if len(cmd) > 3 else "")
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True,
                       encoding="utf-8", errors="replace", **kw)
    if r.returncode != 0:
        print(r.stdout[-4000:])
        print(r.stderr[-4000:])
        raise SystemExit(f"命令失败: {cmd[0]}")
    return r


def env():
    e = dict(os.environ)
    e["JAVA_HOME"] = str(JDK)
    e["PATH"] = f"{JDK / 'bin'};{BT};{e.get('PATH', '')}"
    return e


def load_or_create_ks_pass() -> str:
    pw = os.environ.get("YUNFAN_KS_PASS", "").strip()
    if pw:
        return pw
    if PASS_FILE.exists():
        pw = PASS_FILE.read_text(encoding="utf-8").strip()
        if pw:
            return pw
    PASS_FILE.parent.mkdir(parents=True, exist_ok=True)
    pw = secrets.token_urlsafe(18)
    PASS_FILE.write_text(pw + "\n", encoding="utf-8")
    return pw


def _deflate_best(raw: bytes) -> bytes:
    """使用 libdeflate level 12（若可用）或标准 zlib level 9 生成原始 DEFLATE 流。"""
    if _libdeflate is not None:
        return _libdeflate.deflate_compress(raw, 12)
    co = zlib.compressobj(9, zlib.DEFLATED, -15)
    return co.compress(raw) + co.flush()


def write_optimized_zip(out_path: Path, entries: list[tuple[str, bytes, bool]]):
    """
    写入标准 ZIP（deterministic timestamp 2026-01-01），
    stored=True 强制无压缩（如 resources.arsc），其余采用 libdeflate-12 / zlib-9 最优压缩。
    """
    mod_time = 0
    mod_date = ((2026 - 1980) << 9) | (1 << 5) | 1
    cd_records = []
    with open(out_path, "wb") as fh:
        for name, raw, force_stored in entries:
            name_b = name.encode("utf-8")
            flags = 0x0800 if any(b >= 0x80 for b in name_b) else 0
            crc = zlib.crc32(raw) & 0xFFFFFFFF
            if force_stored:
                method = 0
                payload = raw
            else:
                comp = _deflate_best(raw)
                if len(comp) < len(raw):
                    method = 8
                    payload = comp
                else:
                    method = 0
                    payload = raw
            lh_off = fh.tell()
            fh.write(struct.pack(
                "<4sHHHHHIIIHH",
                b"PK\x03\x04", 20, flags, method, mod_time, mod_date,
                crc, len(payload), len(raw), len(name_b), 0,
            ))
            fh.write(name_b)
            fh.write(payload)
            cd_records.append(struct.pack(
                "<4sHHHHHHIIIHHHHHII",
                b"PK\x01\x02", 20, 20, flags, method, mod_time, mod_date,
                crc, len(payload), len(raw), len(name_b), 0, 0, 0, 0, 0, lh_off,
            ) + name_b)
        cd_off = fh.tell()
        for rec in cd_records:
            fh.write(rec)
        cd_size = fh.tell() - cd_off
        fh.write(struct.pack(
            "<4sHHHHIIH",
            b"PK\x05\x06", 0, 0, len(cd_records), len(cd_records),
            cd_size, cd_off, 0,
        ))


def main():
    for f in [BT / "aapt2.exe", BT / "d8.bat", BT / "zipalign.exe", BT / "apksigner.bat",
              PLATFORM, KOTLIN_CP[0], KOTLIN_STDLIB] + LIBS:
        if not f.exists():
            raise SystemExit(f"缺少构建输入: {f}")

    if BUILD.exists():
        shutil.rmtree(BUILD)
    BUILD.mkdir(parents=True)
    OUT.mkdir(parents=True, exist_ok=True)

    print("[1/6] aapt2 compile")
    run([BT / "aapt2.exe", "compile", "--dir", ROOT / "res", "-o", BUILD / "res.zip"])

    print("[2/6] aapt2 link")
    link = [BT / "aapt2.exe", "link", "-o", BUILD / "base.apk",
            "-I", PLATFORM, "--manifest", ROOT / "AndroidManifest.xml",
            "--java", BUILD / "gen",
            "--min-sdk-version", "26", "--target-sdk-version", "34",
            "--version-code", VERSION_CODE, "--version-name", VERSION_NAME]
    assets = ROOT / "assets"
    if assets.exists():
        link += ["-A", assets]
    run(link + [BUILD / "res.zip"])

    print("[3.5/6] 编译 R.java")
    rjava = BUILD.joinpath("gen", *PKG_PATH, "R.java")
    (BUILD / "rclasses").mkdir()
    run([JDK / "bin" / "javac.exe", "-encoding", "UTF-8", "-source", "8", "-target", "8",
         "-Xlint:-options", "-classpath", PLATFORM, "-d", BUILD / "rclasses", rjava], env=env())
    run([JDK / "bin" / "jar.exe", "cf", BUILD / "r.jar", "-C", BUILD / "rclasses", "."], env=env())

    print("[3/6] kotlinc")
    # 由本地 gitignore 的 local_profile.json 生成构建期配置，开源仓库 / --public 发行版默认留空
    public_release = "--public" in sys.argv[1:] or os.environ.get("YUNFAN_PUBLIC_RELEASE") == "1"
    bp_dir = BUILD.joinpath("gen", *PKG_PATH)
    bp_dir.mkdir(parents=True, exist_ok=True)
    bp_file = bp_dir / "BuildProfile.kt"
    def _kt_str(k: str) -> str:
        val = "" if public_release else str(PROFILE.get(k, ""))
        return json.dumps(val, ensure_ascii=False)
    if public_release:
        print("  [public release mode] BuildProfile 已清空私有健康检查域名与节点前缀")
    bp_file.write_text(
        f"package {'.'.join(PKG_PATH)}\n\n"
        "internal object BuildProfile {\n"
        f"    val HK_HEALTH: String = {_kt_str('hk_health')}\n"
        f"    val STL_HEALTH: String = {_kt_str('stl_health')}\n"
        f"    val HK_PREFIX: String = {_kt_str('hk_node_prefix')}\n"
        f"    val STL_PREFIX: String = {_kt_str('stl_node_prefix')}\n"
        "}\n",
        encoding="utf-8",
    )
    sources = sorted(p for p in (ROOT / "src").rglob("*.kt")) + [bp_file]
    cp = ";".join(str(p) for p in KOTLIN_CP)
    run([JDK / "bin" / "java.exe", "-cp", cp,
         "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
         "-nowarn", "-jvm-target", "11", "-no-stdlib", "-no-reflect",
         "-classpath", ";".join([str(PLATFORM), str(KOTLIN_STDLIB), str(BUILD / 'rclasses')] +
                                [str(x) for x in LIBS]),
         "-d", BUILD / "classes.jar"] + sources, env=env())

    print("[4/6] R8（全量裁剪 + 混淆）")
    (BUILD / "dex").mkdir(exist_ok=True)
    rules = BUILD / "rules.pro"
    pkg = ".".join(PKG_PATH)
    kept_components = [
        "YunFanApp", "MainActivity", "SpeedTestActivity", "ResultActivity",
        "QrActivity", "AppListActivity", "PrefsActivity", "YunFanVpnService",
        "CaptureProvider",
    ]
    rules.write_text(
        "-dontwarn **\n"
        "-allowaccessmodification\n"
        "-repackageclasses 'a'\n"
        + "".join(f"-keep public class {pkg}.{c} {{ public <init>(); }}\n" for c in kept_components)
        + "-keep class libv2ray.** { *; }\n"
        "-keep class go.** { *; }\n"
        "-keep class * implements libv2ray.CoreCallbackHandler { *; }\n"
        "-keepclasseswithmembernames class * { native <methods>; }\n"
        "-keepclassmembers enum * {\n"
        "    public static **[] values();\n"
        "    public static ** valueOf(java.lang.String);\n"
        "}\n",
        encoding="utf-8",
    )
    r8 = BT / "lib" / "d8.jar"
    run([JDK / "bin" / "java.exe", "-cp", r8, "com.android.tools.r8.R8",
         "--release", "--min-api", "26", "--lib", PLATFORM,
         "--pg-conf", rules, "--output", BUILD / "dex",
         BUILD / "classes.jar", BUILD / "r.jar", KOTLIN_STDLIB] + LIBS, env=env())

    engine = "libdeflate-12" if _libdeflate is not None else "zlib-9"
    print(f"[5/6] 组装 APK ({engine})")
    dexes = sorted((BUILD / "dex").glob("*.dex"))
    if not dexes:
        raise SystemExit("R8 没有产出 dex")
    entries: list[tuple[str, bytes, bool]] = []
    with zipfile.ZipFile(BUILD / "base.apk") as zin:
        for item in zin.infolist():
            entries.append((item.filename, zin.read(item.filename), item.filename == "resources.arsc"))
    jni = ROOT / "jni"
    if jni.exists():
        for so in sorted(jni.rglob("*.so")):
            name = "lib/" + so.parent.name + "/" + so.name
            entries.append((name, so.read_bytes(), False))
    for i, d in enumerate(dexes):
        name = "classes.dex" if i == 0 else f"classes{i + 1}.dex"
        # API 26+ 支持压缩 classes.dex，由 ART 首次安装时解压优化
        entries.append((name, d.read_bytes(), False))

    unsigned = BUILD / "unsigned.apk"
    write_optimized_zip(unsigned, entries)

    print("[6/6] 对齐 + 签名 (v2 + v3)")
    aligned = BUILD / "aligned.apk"
    run([BT / "zipalign.exe", "-p", "-f", "4", unsigned, aligned])

    ks_pass = load_or_create_ks_pass()
    if not KEYSTORE.exists():
        print("  生成匿名签名密钥")
        KEYSTORE.parent.mkdir(parents=True, exist_ok=True)
        run([JDK / "bin" / "keytool.exe", "-genkeypair", "-keystore", KEYSTORE,
             "-alias", KS_ALIAS, "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000", "-storepass", ks_pass, "-keypass", ks_pass,
             "-dname", KS_DNAME],
            env=env())

    final = OUT / APK_NAME
    if final.exists():
        final.unlink()
    run([BT / "apksigner.bat", "sign",
         "--ks", KEYSTORE, "--ks-key-alias", KS_ALIAS,
         "--ks-pass", f"pass:{ks_pass}", "--key-pass", f"pass:{ks_pass}",
         "--v1-signing-enabled", "false",
         "--v2-signing-enabled", "true",
         "--v3-signing-enabled", "true",
         "--v4-signing-enabled", "false",
         "--min-sdk-version", "26", "--out", final, aligned], env=env())

    v = run([BT / "apksigner.bat", "verify", "--print-certs", final], env=env())
    print(v.stdout.strip()[:800])

    # 产物校验
    with zipfile.ZipFile(final) as z:
        names = z.namelist()
        assert "classes.dex" in names, "缺少 classes.dex"
        assert "resources.arsc" in names, "缺少 resources.arsc"
        info = z.getinfo("resources.arsc")
        assert info.compress_type == zipfile.ZIP_STORED, "resources.arsc 被压缩了"
        with open(final, "rb") as fh:
            fh.seek(info.header_offset)
            lh = fh.read(30)
            name_len = int.from_bytes(lh[26:28], "little")
            extra_len = int.from_bytes(lh[28:30], "little")
        data_off = info.header_offset + 30 + name_len + extra_len
        assert data_off % 4 == 0, f"resources.arsc 未 4 字节对齐 (offset {data_off})"
        dex = z.read("classes.dex")
        for cls in kept_components:
            assert cls.encode("ascii") in dex, f"dex 缺少 {cls}"
    size_bytes = final.stat().st_size
    print(f"\n完成: {final}  ({size_bytes / 1024:.0f} KB / {size_bytes / 1024 / 1024:.2f} MB)")


if __name__ == "__main__":
    main()
