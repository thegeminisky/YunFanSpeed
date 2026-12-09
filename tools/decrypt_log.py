#!/usr/bin/env python3
"""解密云帆导出的 .yflog 加密日志。

支持两种容器版本：
- YFLOG2（当前默认）：ML-KEM-768 (FIPS 203) + X25519 混合后量子密钥封装 + AES-256-GCM (AAD)
- YFLOG1（历史归档）：RSA-4096-OAEP-SHA256 + AES-256-CBC + HMAC-SHA256

用法：
    python tools/decrypt_log.py yunfan-log-20261209-120000.yflog          # -> .log
    python tools/decrypt_log.py yunfan-tests-20261209-120000.yflog        # -> .jsonl
    python tools/decrypt_log.py xxx.yflog keys/yunfan-log-private.pem     # 指定私钥
    python tools/decrypt_log.py --keygen                                  # 生成/轮换后量子混合密钥对

依赖：优先使用 Python cryptography（>=46 / OpenSSL 3.5+），无此包时自动回退至本机 openssl 3.5+ CLI。
"""
import argparse
import base64
import hashlib
import hmac
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile

MAGIC_V1 = b"YFLOG1"
MAGIC_V2 = b"YFLOG2"
DOMAIN_V2 = b"YFLOG2-MLKEM768-X25519"
MLKEM768_CT_LEN = 1088
X25519_LEN = 32
GCM_NONCE_LEN = 12
GCM_TAG_LEN = 16


def _find_openssl() -> str:
    for cand in [
        shutil.which("openssl"),
        r"C:\Program Files\Git\usr\bin\openssl.exe",
        r"C:\Program Files\OpenSSL-Win64\bin\openssl.exe",
    ]:
        if cand and os.path.exists(cand):
            return cand
    raise SystemExit("找不到 openssl 可执行文件，且未安装 Python cryptography 库")


def _split_pem_blocks(pem_bytes: bytes) -> list[bytes]:
    return re.findall(
        rb"-----BEGIN [^-]+-----\r?\n.*?\r?\n-----END [^-]+-----\r?\n?",
        pem_bytes,
        flags=re.DOTALL,
    )


def _try_import_cryptography():
    try:
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import mlkem, x25519
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        return serialization, mlkem, x25519, AESGCM
    except Exception:
        return None


# ───────────────────────── YFLOG2: ML-KEM-768 + X25519 + AES-256-GCM ─────────────────────────
def decrypt_v2(data: bytes, priv_path: str) -> bytes:
    ver = data[6]
    if ver != 2:
        raise SystemExit(f"不支持的 YFLOG2 容器版本：{ver}")
    head_len = 6 + 1 + MLKEM768_CT_LEN + X25519_LEN + GCM_NONCE_LEN
    if len(data) < head_len + GCM_TAG_LEN:
        raise SystemExit("文件长度异常，已截断或损坏")

    off = 7
    ct_pq = data[off:off + MLKEM768_CT_LEN]
    off += MLKEM768_CT_LEN
    eph_x = data[off:off + X25519_LEN]
    off += X25519_LEN
    nonce = data[off:off + GCM_NONCE_LEN]
    off += GCM_NONCE_LEN
    head = data[:off]
    ct_and_tag = data[off:]

    pem_bytes = open(priv_path, "rb").read()
    blocks = _split_pem_blocks(pem_bytes)
    if len(blocks) < 2:
        raise SystemExit("后量子私钥文件应包含 2 个 PEM 块（ML-KEM-768 与 X25519）")

    crypto = _try_import_cryptography()
    if crypto is not None:
        serialization, mlkem, x25519, AESGCM = crypto
        mlkem_sk = None
        x_sk = None
        for blk in blocks:
            k = serialization.load_pem_private_key(blk, password=None)
            if isinstance(k, mlkem.MLKEM768PrivateKey):
                mlkem_sk = k
            elif isinstance(k, x25519.X25519PrivateKey):
                x_sk = k
        if mlkem_sk is None or x_sk is None:
            raise SystemExit("私钥文件中缺少 ML-KEM-768 或 X25519 私钥")
        ss_pq = mlkem_sk.decapsulate(ct_pq)
        peer_pk_x = x_sk.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        ss_x = x_sk.exchange(x25519.X25519PublicKey.from_public_bytes(eph_x))
        if ss_x == b"\x00" * 32:
            raise SystemExit("非法 X25519 共享密钥")
        aes_key = hashlib.sha3_256(
            DOMAIN_V2 + ss_pq + ss_x + ct_pq + eph_x + peer_pk_x
        ).digest()
        try:
            return AESGCM(aes_key).decrypt(nonce, ct_and_tag, head)
        except Exception as e:
            raise SystemExit(f"AES-256-GCM 校验/解密失败（文件被篡改或密钥不匹配）：{e}")

    # 回退至 OpenSSL 3.5+ CLI（若未安装 Python cryptography）
    return _decrypt_v2_openssl(blocks, ct_pq, eph_x, nonce, head, ct_and_tag)


def _decrypt_v2_openssl(
    blocks: list[bytes],
    ct_pq: bytes,
    eph_x: bytes,
    nonce: bytes,
    head: bytes,
    ct_and_tag: bytes,
) -> bytes:
    openssl = _find_openssl()
    with tempfile.TemporaryDirectory() as td:
        mlkem_pem = None
        x_pem = None
        for idx, blk in enumerate(blocks):
            p = os.path.join(td, f"k{idx}.pem")
            with open(p, "wb") as f:
                f.write(blk)
            info = subprocess.run([openssl, "pkey", "-in", p, "-text", "-noout"], capture_output=True, text=True)
            txt = info.stdout + info.stderr
            if "ML-KEM-768" in txt:
                mlkem_pem = p
            elif "X25519" in txt:
                x_pem = p
        if not mlkem_pem or not x_pem:
            raise SystemExit("OpenSSL 未能从私钥文件识别 ML-KEM-768 与 X25519 密钥")

        ct_path = os.path.join(td, "ct.bin")
        ss_pq_path = os.path.join(td, "ss_pq.bin")
        with open(ct_path, "wb") as f:
            f.write(ct_pq)
        r = subprocess.run([openssl, "pkeyutl", "-decap", "-inkey", mlkem_pem, "-in", ct_path, "-out", ss_pq_path], capture_output=True)
        if r.returncode != 0:
            raise SystemExit("ML-KEM-768 解封失败：\n" + r.stderr.decode("utf-8", "replace"))
        ss_pq = open(ss_pq_path, "rb").read()

        # 组装 X25519 临时公钥 SPKI DER (prefix 302a300506032b656e032100 + 32B)
        spki_prefix = bytes.fromhex("302a300506032b656e032100")
        eph_der = os.path.join(td, "eph.der")
        ss_x_path = os.path.join(td, "ss_x.bin")
        with open(eph_der, "wb") as f:
            f.write(spki_prefix + eph_x)
        r = subprocess.run([openssl, "pkeyutl", "-derive", "-inkey", x_pem, "-peerkey", eph_der, "-peerform", "DER", "-out", ss_x_path], capture_output=True)
        if r.returncode != 0:
            raise SystemExit("X25519 派生失败：\n" + r.stderr.decode("utf-8", "replace"))
        ss_x = open(ss_x_path, "rb").read()

        pub_der = subprocess.run([openssl, "pkey", "-in", x_pem, "-pubout", "-outform", "DER"], capture_output=True)
        if pub_der.returncode != 0 or len(pub_der.stdout) < 32:
            raise SystemExit("无法提取 X25519 公钥")
        peer_pk_x = pub_der.stdout[-32:]

        aes_key = hashlib.sha3_256(
            DOMAIN_V2 + ss_pq + ss_x + ct_pq + eph_x + peer_pk_x
        ).digest()
        raise SystemExit(
            f"检测到已用 OpenSSL 3.5+ 成功解出会话密钥（fingerprint={hashlib.sha256(aes_key).hexdigest()[:12]}），"
            "但 OpenSSL enc CLI 不支持 AES-GCM AAD 解密；请安装 Python cryptography 包（pip install cryptography）"
        )


# ───────────────────────── YFLOG1（历史归档）：RSA-4096 + AES-256-CBC + HMAC-SHA256 ─────────────────────────
def _rsa_unwrap_v1(wrapped: bytes, priv_path: str) -> bytes:
    crypto = _try_import_cryptography()
    if crypto is not None:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import padding
        sk = serialization.load_pem_private_key(open(priv_path, "rb").read(), password=None)
        return sk.decrypt(
            wrapped,
            padding.OAEP(
                mgf=padding.MGF1(algorithm=hashes.SHA256()),
                algorithm=hashes.SHA256(),
                label=None,
            ),
        )
    openssl = _find_openssl()
    with tempfile.TemporaryDirectory() as td:
        src = os.path.join(td, "wrapped.bin")
        dst = os.path.join(td, "seed.bin")
        with open(src, "wb") as f:
            f.write(wrapped)
        cmd = [
            openssl, "pkeyutl", "-decrypt",
            "-inkey", priv_path,
            "-pkeyopt", "rsa_padding_mode:oaep",
            "-pkeyopt", "rsa_oaep_md:sha256",
            "-pkeyopt", "rsa_mgf1_md:sha256",
            "-in", src, "-out", dst,
        ]
        r = subprocess.run(cmd, capture_output=True)
        if r.returncode != 0:
            raise SystemExit("RSA 解密失败：\n" + r.stderr.decode("utf-8", "replace"))
        return open(dst, "rb").read()


def decrypt_v1(data: bytes, priv_path: str) -> bytes:
    ver = data[6]
    if ver != 1:
        raise SystemExit(f"不支持的 YFLOG1 容器版本：{ver}")
    key_len = struct.unpack(">H", data[7:9])[0]
    off = 9
    wrapped = data[off:off + key_len]
    off += key_len
    iv = data[off:off + 16]
    off += 16
    mac = data[off:off + 32]
    off += 32
    body = data[off:]
    head = data[:off - 32]

    seed = _rsa_unwrap_v1(wrapped, priv_path)
    enc_key = hashlib.sha256(seed + b"enc").digest()
    mac_key = hashlib.sha256(seed + b"mac").digest()

    calc = hmac.new(mac_key, head + body, hashlib.sha256).digest()
    if not hmac.compare_digest(calc, mac):
        raise SystemExit("校验失败：文件被篡改或密钥不匹配")

    crypto = _try_import_cryptography()
    if crypto is not None:
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
        from cryptography.hazmat.primitives import padding as sym_pad
        dec = Cipher(algorithms.AES(enc_key), modes.CBC(iv)).decryptor()
        padded = dec.update(body) + dec.finalize()
        unp = sym_pad.PKCS7(128).unpadder()
        return unp.update(padded) + unp.finalize()

    openssl = _find_openssl()
    with tempfile.TemporaryDirectory() as td:
        src = os.path.join(td, "body.bin")
        dst = os.path.join(td, "plain.bin")
        with open(src, "wb") as f:
            f.write(body)
        r = subprocess.run([
            openssl, "enc", "-d", "-aes-256-cbc",
            "-K", enc_key.hex(), "-iv", iv.hex(),
            "-in", src, "-out", dst,
        ], capture_output=True)
        if r.returncode != 0:
            raise SystemExit("AES 解密失败：\n" + r.stderr.decode("utf-8", "replace"))
        return open(dst, "rb").read()


# ───────────────────────── 密钥生成 / 轮换 ─────────────────────────
def generate_keys(keys_dir: str) -> None:
    crypto = _try_import_cryptography()
    if crypto is None:
        raise SystemExit("生成后量子密钥对需要 Python cryptography（>=46 / OpenSSL 3.5+）")
    serialization, mlkem, x25519, _ = crypto
    os.makedirs(keys_dir, exist_ok=True)

    mlkem_sk = mlkem.MLKEM768PrivateKey.generate()
    x_sk = x25519.X25519PrivateKey.generate()

    priv_pem = (
        mlkem_sk.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
        + x_sk.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    pub_pem = (
        mlkem_sk.public_key().public_bytes(
            serialization.Encoding.PEM,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        + x_sk.public_key().public_bytes(
            serialization.Encoding.PEM,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
    )
    ek_raw = mlkem_sk.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )
    x_raw = x_sk.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )

    priv_path = os.path.join(keys_dir, "yunfan-log-private.pem")
    pub_path = os.path.join(keys_dir, "yunfan-log-public.pem")
    with open(priv_path, "wb") as f:
        f.write(priv_pem)
    with open(pub_path, "wb") as f:
        f.write(pub_pem)

    fp = hashlib.sha256(ek_raw + x_raw).hexdigest()
    print(f"已生成后量子混合密钥对（ML-KEM-768 + X25519）：")
    print(f"  私钥（请离线备份，切勿提交）: {priv_path}")
    print(f"  公钥: {pub_path}")
    print(f"  公钥指纹 (SHA-256): {fp}")
    print("\n--- 以下常量写入 android/src/com/yunfan/speed/Logs.kt ---")
    print("MLKEM768_EK_B64:")
    ek_b64 = base64.b64encode(ek_raw).decode("ascii")
    for i in range(0, len(ek_b64), 64):
        print(ek_b64[i:i + 64])
    print("X25519_PK_B64:")
    print(base64.b64encode(x_raw).decode("ascii"))


def main() -> None:
    parser = argparse.ArgumentParser(description="解密云帆 .yflog（支持 YFLOG2 后量子混合加密与 YFLOG1 历史归档）")
    parser.add_argument("file", nargs="?", help=".yflog 加密文件路径")
    parser.add_argument("privkey", nargs="?", help="私钥 PEM 路径（默认 keys/yunfan-log-private.pem）")
    parser.add_argument("--keygen", action="store_true", help="生成/轮换新的 ML-KEM-768 + X25519 后量子混合密钥对")
    args = parser.parse_args()

    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    keys_dir = os.path.join(repo_root, "keys")

    if args.keygen:
        generate_keys(keys_dir)
        return

    if not args.file:
        parser.print_help()
        raise SystemExit(1)

    priv = args.privkey or os.path.join(keys_dir, "yunfan-log-private.pem")
    if not os.path.exists(priv):
        raise SystemExit(f"找不到私钥：{priv}")

    data = open(args.file, "rb").read()
    magic = data[:6]
    if magic == MAGIC_V2:
        plain = decrypt_v2(data, priv)
        algo = "YFLOG2 (ML-KEM-768 + X25519 + AES-256-GCM)"
    elif magic == MAGIC_V1:
        plain = decrypt_v1(data, priv)
        algo = "YFLOG1 (legacy RSA-4096 + AES-256-CBC + HMAC-SHA256)"
    else:
        raise SystemExit("不是云帆的 .yflog 文件")

    stem = os.path.splitext(args.file)[0]
    is_jsonl = plain.lstrip()[:8].startswith(b'{"v":1')
    out = stem + (".jsonl" if is_jsonl else ".log")
    with open(out, "wb") as f:
        f.write(plain)
    print(f"已解密 [{algo}] -> {out}（{len(plain)} 字节）")


if __name__ == "__main__":
    main()
