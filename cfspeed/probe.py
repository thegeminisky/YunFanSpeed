"""延迟 / 地区码 / 下载速度探测（纯标准库，不依赖 cfst.exe）。"""
from __future__ import annotations

import socket
import ssl
import time

TRACE_HOST = "speed.cloudflare.com"
TRACE_PATH = "/cdn-cgi/trace"
DOWN_HOST = "speed.cloudflare.com"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) cfspeed/1.0"


def _ctx() -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    try:
        ctx.set_ciphers("DEFAULT@SECLEVEL=1")
    except ssl.SSLError:
        pass
    return ctx


def tcp_ping(ip: str, port: int = 443, timeout: float = 1.0) -> float | None:
    """单次 TCP 握手耗时（毫秒），失败返回 None。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(timeout)
    t0 = time.perf_counter()
    try:
        s.connect((ip, port))
        return (time.perf_counter() - t0) * 1000.0
    except OSError:
        return None
    finally:
        try:
            s.close()
        except OSError:
            pass


def measure(ip: str, port: int = 443, attempts: int = 4, timeout: float = 1.0):
    """多次探测，返回 (平均延迟ms 或 None, 丢包率 0~1)。"""
    ok = 0
    total = 0.0
    for _ in range(max(1, attempts)):
        ms = tcp_ping(ip, port, timeout)
        if ms is None:
            continue
        ok += 1
        total += ms
    if ok == 0:
        return None, 1.0
    return total / ok, 1.0 - ok / max(1, attempts)


def fetch_colo(ip: str, timeout: float = 2.5) -> str:
    """读取 Cloudflare /cdn-cgi/trace 里的 colo（IATA 机房码），失败返回 N/A。"""
    # 优先 80 明文（快），失败退回 443 + TLS
    for tls in (False, True):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.settimeout(timeout)
            s.connect((ip, 443 if tls else 80))
            sock = _ctx().wrap_socket(s, server_hostname=TRACE_HOST) if tls else s
            req = (
                f"GET {TRACE_PATH} HTTP/1.1\r\n"
                f"Host: {TRACE_HOST}\r\n"
                f"User-Agent: {UA}\r\n"
                "Accept: */*\r\nConnection: close\r\n\r\n"
            )
            sock.sendall(req.encode())
            buf = b""
            deadline = time.time() + timeout
            while len(buf) < 8192 and time.time() < deadline:
                chunk = sock.recv(2048)
                if not chunk:
                    break
                buf += chunk
                if b"colo=" in buf and b"\n" in buf.split(b"colo=")[-1]:
                    break
            sock.close()
            for line in buf.decode("utf-8", "ignore").splitlines():
                if line.startswith("colo="):
                    return line[5:].strip() or "N/A"
        except OSError:
            continue
    return "N/A"


def speed_test(ip: str, seconds: float = 8.0, max_bytes: int = 40_000_000,
               warmup: float = 0.6) -> float:
    """下载测速，返回 MB/s（10^6 字节/秒）。失败返回 0。"""
    try:
        raw = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        raw.settimeout(seconds + 2)
        raw.connect((ip, 443))
        sock = _ctx().wrap_socket(raw, server_hostname=DOWN_HOST)
    except OSError:
        return 0.0

    req = (
        f"GET /__down?bytes={max_bytes} HTTP/1.1\r\n"
        f"Host: {DOWN_HOST}\r\n"
        f"User-Agent: {UA}\r\n"
        "Accept: */*\r\nConnection: close\r\n\r\n"
    )
    got = 0
    body_started = False
    t0 = time.perf_counter()
    t_body = t0
    try:
        sock.sendall(req.encode())
        while True:
            now = time.perf_counter()
            if now - t0 > seconds or got >= max_bytes:
                break
            sock.settimeout(max(0.4, seconds - (now - t0)))
            chunk = sock.recv(65536)
            if not chunk:
                break
            if not body_started:
                idx = chunk.find(b"\r\n\r\n")
                if idx >= 0:
                    body_started = True
                    t_body = time.perf_counter()
                    got += len(chunk) - idx - 4
                continue
            got += len(chunk)
    except OSError:
        pass
    finally:
        try:
            sock.close()
        except OSError:
            pass

    elapsed = time.perf_counter() - t_body
    if got <= 0 or elapsed <= 0:
        return 0.0
    if elapsed <= warmup:  # 传输太快说明只是小文件，按实际耗时算
        return got / elapsed / 1_000_000
    # 扣掉 TLS/首包预热时间，更接近稳态吞吐
    return got / (elapsed - 0.15) / 1_000_000
