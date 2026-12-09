# 日志导出密钥（后量子混合加密 YFLOG2）

- `yunfan-log-private.pem` —— **FIPS 203 ML-KEM-768 + RFC 7748 X25519** 双块 PKCS#8 私钥，**只有它能解密** App 导出的 `YFLOG2` `.yflog` 日志。只保存在本机项目目录（已加入 `.gitignore`），请自行离线备份，切勿外传。
- `yunfan-log-public.pem` —— 对应的 SPKI 公钥对，原始字节已以 Base64 常量形式内置在 `android/src/com/yunfan/speed/Logs.kt` 的 `LogCrypto` 中；轮换密钥时需同步替换。
- 若存在旧版 `YFLOG1`（RSA-4096）日志，可指定历史私钥归档文件解密（如 `keys/yunfan-log-rsa-legacy-private.pem`）。

## 解密

```bash
python tools/decrypt_log.py ~/Download/yunfan-log-20261209-120000.yflog
# 解密历史 YFLOG1 归档日志：
python tools/decrypt_log.py old.yflog keys/yunfan-log-rsa-legacy-private.pem
```

## 密钥轮换（生成全新 ML-KEM-768 + X25519 密钥对）

```bash
python tools/decrypt_log.py --keygen
# 将终端输出的 MLKEM768_EK_B64 与 X25519_PK_B64 替换进 Logs.kt 后重新构建 APK
```
