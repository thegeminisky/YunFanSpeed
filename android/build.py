"""离线构建云帆测速 APK：aapt2 -> kotlinc -> R8 -> libdeflate-12 zip -> zipalign -> apksigner(v2+v3)。

支持本地 Windows（读取 android/local_profile.json）与 Linux CI（GitHub Actions 仓库环境变量/Secrets）双模式构建：
- 环境变量优先级高于 android/local_profile.json：
  - YUNFAN_LOCAL_PROFILE_JSON：完整 JSON 字符串（可选）
  - YUNFAN_HK_HEALTH / YUNFAN_STL_HEALTH / YUNFAN_HK_NODE_PREFIX / YUNFAN_STL_NODE_PREFIX：单项覆盖
  - YUNFAN_PUBLIC_RELEASE=1 或 --public：显式清空私有 T4 端点与前缀（纯开源构建）
  - YUNFAN_REQUIRE_T4=1 或 --require-t4：强校验双路 T4 健康端点非空（防止 CI 误发残缺版本）
  - YUNFAN_KEYSTORE / YUNFAN_KS_PASS / YUNFAN_KS_ALIAS / --require-keystore：签名证书配置与强校验
"""
import json
import os
import re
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

IS_WIN = sys.platform.startswith("win")
ROOT = Path(__file__).resolve().parent
PROFILE_FILE = ROOT / "local_profile.json"
MANIFEST_FILE = ROOT / "AndroidManifest.xml"


def _load_profile() -> dict:
    """合并 local_profile.json 与环境变量（环境变量优先，绝不把私有域名写回仓库）。"""
    prof: dict = {}
    if PROFILE_FILE.exists():
        try:
            prof.update(json.loads(PROFILE_FILE.read_text(encoding="utf-8")))
        except Exception as e:
            raise SystemExit(f"解析 {PROFILE_FILE} 失败: {e}")

    raw_json = os.environ.get("YUNFAN_LOCAL_PROFILE_JSON", "").strip()
    if raw_json:
        try:
            data = json.loads(raw_json)
            if not isinstance(data, dict):
                raise ValueError("must be JSON object")
            prof.update(data)
        except Exception as e:
            raise SystemExit(f"解析环境变量 YUNFAN_LOCAL_PROFILE_JSON 失败: {e}")

    env_map = {
        "YUNFAN_HK_HEALTH": "hk_health",
        "YUNFAN_STL_HEALTH": "stl_health",
        "YUNFAN_HK_NODE_PREFIX": "hk_node_prefix",
        "YUNFAN_STL_NODE_PREFIX": "stl_node_prefix",
    }
    for env_key, prof_key in env_map.items():
        val = os.environ.get(env_key)
        if val is not None and val.strip() != "":
            prof[prof_key] = val.strip()
    return prof


def _exe(dirpath: Path, name: str, bat: bool = False) -> Path:
    if IS_WIN:
        return dirpath / (f"{name}.bat" if bat else f"{name}.exe")
    return dirpath / name


def _find_build_tools(tools: Path) -> Path:
    explicit = os.environ.get("ANDROID_BUILD_TOOLS", "").strip()
    if explicit:
        return Path(explicit)
    bt_root = tools / "build-tools"
    preferred = bt_root / "android-14"
    if preferred.exists():
        return preferred
    if bt_root.exists():
        candidates = sorted(
            (p for p in bt_root.iterdir() if p.is_dir() and _exe(p, "aapt2").exists() and (p / "lib" / "d8.jar").exists()),
            key=lambda p: (
                1 if p.name.startswith("34.") else 0,
                [int(x) if x.isdigit() else x for x in re.split(r"([0-9]+)", p.name)],
            ),
            reverse=True,
        )
        if candidates:
            return candidates[0]
    return preferred


def _find_platform(tools: Path) -> Path:
    explicit = os.environ.get("ANDROID_PLATFORM_JAR", "").strip()
    if explicit:
        return Path(explicit)
    preferred = tools / "platforms" / "android-34" / "android.jar"
    if preferred.exists():
        return preferred
    plat_root = tools / "platforms"
    if plat_root.exists():
        candidates = sorted(
            (p / "android.jar" for p in plat_root.iterdir() if p.is_dir() and (p / "android.jar").exists()),
            key=lambda p: [int(x) if x.isdigit() else x for x in re.split(r"([0-9]+)", p.parent.name)],
            reverse=True,
        )
        if candidates:
            return candidates[0]
    return preferred


def _find_jdk(tools: Path) -> Path:
    bundled = tools / "jdk" / "jdk-17.0.20.1+1"
    if bundled.exists():
        return bundled
    for env_key in ("YUNFAN_JDK", "JAVA_HOME_17_X64", "JAVA_HOME"):
        val = os.environ.get(env_key, "").strip()
        if val and _exe(Path(val) / "bin", "javac").exists():
            return Path(val)
    javac = shutil.which("javac")
    if javac:
        return Path(javac).resolve().parent.parent
    return bundled


def _read_manifest_version() -> tuple[str, str]:
    text = MANIFEST_FILE.read_text(encoding="utf-8")
    m_code = re.search(r'android:versionCode="([^"]+)"', text)
    m_name = re.search(r'android:versionName="([^"]+)"', text)
    return (
        m_code.group(1) if m_code else "21",
        m_name.group(1) if m_name else "2.1.5",
    )


PROFILE = _load_profile()
TOOLS = Path(
    os.environ.get("ANDROID_TOOLS")
    or os.environ.get("ANDROID_HOME")
    or os.environ.get("ANDROID_SDK_ROOT")
    or PROFILE.get("android_tools")
    or str(ROOT.parent / "android-tools")
)
BT = _find_build_tools(TOOLS)
PLATFORM = _find_platform(TOOLS)
JDK = _find_jdk(TOOLS)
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
_MANIFEST_CODE, _MANIFEST_NAME = _read_manifest_version()
VERSION_CODE = os.environ.get("YUNFAN_VERSION_CODE", "").strip() or _MANIFEST_CODE
VERSION_NAME = os.environ.get("YUNFAN_VERSION_NAME", "").strip() or _MANIFEST_NAME
APK_NAME = f"YunFanSpeed-{VERSION_NAME}.apk"

# 匿名签名证书与本地密钥口令（均在 android/keystore/ 下 gitignore，绝不硬编码入源码）
KEYSTORE = Path(os.environ.get("YUNFAN_KEYSTORE", "").strip() or str(ROOT / "keystore" / "yunfan.keystore"))
PASS_FILE = ROOT / "keystore" / "store.pass"
KS_ALIAS = os.environ.get("YUNFAN_KS_ALIAS", "").strip() or "yunfan"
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
    e["PATH"] = os.pathsep.join([str(JDK / "bin"), str(BT), e.get("PATH", "")])
    return e


def load_or_create_ks_pass(require_existing: bool = False) -> str:
    pw = os.environ.get("YUNFAN_KS_PASS", "").strip()
    if pw:
        return pw
    if PASS_FILE.exists():
        pw = PASS_FILE.read_text(encoding="utf-8").strip()
        if pw:
            return pw
    if require_existing:
        raise SystemExit("缺少签名口令：请设置环境变量 YUNFAN_KS_PASS 或提供 android/keystore/store.pass")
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
    args = set(sys.argv[1:])
    public_release = "--public" in args or os.environ.get("YUNFAN_PUBLIC_RELEASE") == "1"
    require_t4 = "--require-t4" in args or os.environ.get("YUNFAN_REQUIRE_T4") == "1"
    require_ks = "--require-keystore" in args or os.environ.get("YUNFAN_REQUIRE_KEYSTORE") == "1"

    aapt2 = _exe(BT, "aapt2")
    zipalign = _exe(BT, "zipalign")
    apksigner = _exe(BT, "apksigner", bat=True)
    r8 = BT / "lib" / "d8.jar"
    java_bin = _exe(JDK / "bin", "java")
    javac_bin = _exe(JDK / "bin", "javac")
    jar_bin = _exe(JDK / "bin", "jar")
    keytool_bin = _exe(JDK / "bin", "keytool")

    required_libs = [ROOT / "libs" / "libv2ray.jar", ROOT / "libs" / "zxing.jar"]
    for f in [aapt2, r8, zipalign, apksigner, java_bin, javac_bin, jar_bin,
              PLATFORM, KOTLIN_CP[0], KOTLIN_STDLIB] + required_libs + LIBS:
        if not f.exists():
            raise SystemExit(f"缺少构建输入: {f}")

    if require_ks and not KEYSTORE.exists():
        raise SystemExit(f"缺少签名密钥库（--require-keystore）: {KEYSTORE}")

    hk_health = "" if public_release else str(PROFILE.get("hk_health", "")).strip()
    stl_health = "" if public_release else str(PROFILE.get("stl_health", "")).strip()
    hk_prefix = "" if public_release else str(PROFILE.get("hk_node_prefix", "")).strip()
    stl_prefix = "" if public_release else str(PROFILE.get("stl_node_prefix", "")).strip()

    if require_t4 and (not hk_health or not stl_health):
        raise SystemExit(
            "缺少双路 T4 健康端点配置（--require-t4）：请配置环境变量 "
            "YUNFAN_HK_HEALTH / YUNFAN_STL_HEALTH（或本地 android/local_profile.json）"
        )

    if BUILD.exists():
        shutil.rmtree(BUILD)
    BUILD.mkdir(parents=True)
    OUT.mkdir(parents=True, exist_ok=True)

    # 若环境变量覆盖了版本号，生成临时 Manifest 同步替换（aapt2 link 参数不覆盖 Manifest 静态属性）
    manifest_to_link = MANIFEST_FILE
    if VERSION_CODE != _MANIFEST_CODE or VERSION_NAME != _MANIFEST_NAME:
        mt = MANIFEST_FILE.read_text(encoding="utf-8")
        mt = re.sub(r'android:versionCode="[^"]+"', f'android:versionCode="{VERSION_CODE}"', mt, count=1)
        mt = re.sub(r'android:versionName="[^"]+"', f'android:versionName="{VERSION_NAME}"', mt, count=1)
        manifest_to_link = BUILD / "AndroidManifest.xml"
        manifest_to_link.write_text(mt, encoding="utf-8")

    print(f"[env] version={VERSION_NAME} ({VERSION_CODE}), bt={BT.name}, platform={PLATFORM.parent.name}")

    print("[1/6] aapt2 compile")
    run([aapt2, "compile", "--dir", ROOT / "res", "-o", BUILD / "res.zip"])

    print("[2/6] aapt2 link")
    link = [aapt2, "link", "-o", BUILD / "base.apk",
            "-I", PLATFORM, "--manifest", manifest_to_link,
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
    run([javac_bin, "-encoding", "UTF-8", "-source", "8", "-target", "8",
         "-Xlint:-options", "-classpath", PLATFORM, "-d", BUILD / "rclasses", rjava], env=env())
    run([jar_bin, "cf", BUILD / "r.jar", "-C", BUILD / "rclasses", "."], env=env())

    print("[3/6] kotlinc")
    bp_dir = BUILD.joinpath("gen", *PKG_PATH)
    bp_dir.mkdir(parents=True, exist_ok=True)
    bp_file = bp_dir / "BuildProfile.kt"
    if public_release:
        print("  [profile] public release mode: T4 端点与前缀已清空")
    else:
        hk_cnt = len([x for x in hk_prefix.split(",") if x.strip()])
        stl_cnt = len([x for x in stl_prefix.split(",") if x.strip()])
        print(
            f"  [profile] T4 endpoints: hk={'set' if hk_health else 'empty'}, "
            f"stl={'set' if stl_health else 'empty'}, prefixes=({hk_cnt}, {stl_cnt})"
        )
    bp_file.write_text(
        f"package {'.'.join(PKG_PATH)}\n\n"
        "internal object BuildProfile {\n"
        f"    val HK_HEALTH: String = {json.dumps(hk_health, ensure_ascii=False)}\n"
        f"    val STL_HEALTH: String = {json.dumps(stl_health, ensure_ascii=False)}\n"
        f"    val HK_PREFIX: String = {json.dumps(hk_prefix, ensure_ascii=False)}\n"
        f"    val STL_PREFIX: String = {json.dumps(stl_prefix, ensure_ascii=False)}\n"
        "}\n",
        encoding="utf-8",
    )
    sources = sorted(p for p in (ROOT / "src").rglob("*.kt")) + [bp_file]
    cp = os.pathsep.join(str(p) for p in KOTLIN_CP)
    compile_cp = os.pathsep.join(
        [str(PLATFORM), str(KOTLIN_STDLIB), str(BUILD / "rclasses")] + [str(x) for x in LIBS]
    )
    run([java_bin, "-cp", cp,
         "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
         "-nowarn", "-jvm-target", "11", "-no-stdlib", "-no-reflect",
         "-classpath", compile_cp,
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
    run([java_bin, "-cp", r8, "com.android.tools.r8.R8",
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
    run([zipalign, "-p", "-f", "4", unsigned, aligned])

    ks_pass = load_or_create_ks_pass(require_existing=require_ks)
    if not KEYSTORE.exists():
        print("  生成匿名签名密钥")
        KEYSTORE.parent.mkdir(parents=True, exist_ok=True)
        run([keytool_bin, "-genkeypair", "-keystore", KEYSTORE,
             "-alias", KS_ALIAS, "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000", "-storepass", ks_pass, "-keypass", ks_pass,
             "-dname", KS_DNAME],
            env=env())

    final = OUT / APK_NAME
    if final.exists():
        final.unlink()
    run([apksigner, "sign",
         "--ks", KEYSTORE, "--ks-key-alias", KS_ALIAS,
         "--ks-pass", f"pass:{ks_pass}", "--key-pass", f"pass:{ks_pass}",
         "--v1-signing-enabled", "false",
         "--v2-signing-enabled", "true",
         "--v3-signing-enabled", "true",
         "--v4-signing-enabled", "false",
         "--min-sdk-version", "26", "--out", final, aligned], env=env())

    v = run([apksigner, "verify", "--print-certs", final], env=env())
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
        if require_t4:
            assert hk_health.encode("utf-8") in dex, "dex 未包含 HK T4 端点"
            assert stl_health.encode("utf-8") in dex, "dex 未包含 STL T4 端点"
    size_bytes = final.stat().st_size
    print(f"\n完成: {final}  ({size_bytes / 1024:.0f} KB / {size_bytes / 1024 / 1024:.2f} MB)")


if __name__ == "__main__":
    main()
