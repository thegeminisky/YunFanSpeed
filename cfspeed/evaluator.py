"""并发调度：延迟扫描 / 地区码补全 / 下载测速。"""
from __future__ import annotations

import random
from concurrent.futures import ThreadPoolExecutor

from . import probe
from .store import Config, Record


def _chunks(it, n):
    buf = []
    for x in it:
        buf.append(x)
        if len(buf) >= n:
            yield buf
            buf = []
    if buf:
        yield buf


def calibrate(pool, samples: int = 30, timeout: float = 1.0, port: int = 443) -> float:
    """抽样探测，返回单次探测的平均耗时（秒，含超时），用于估算总耗时。"""
    ips = pool.sample(min(samples, pool.total))
    if not ips:
        return timeout
    total = 0.0
    with ThreadPoolExecutor(max_workers=min(32, len(ips))) as ex:
        for ms in ex.map(lambda ip: probe.tcp_ping(ip, port, timeout), ips):
            total += timeout if ms is None else ms / 1000.0
    return total / len(ips)


def estimate_seconds(count: int, cfg: Config, per_probe: float) -> float:
    workers = max(1, cfg.concurrency)
    return count * max(0.02, per_probe) * max(1, cfg.attempts) / workers * 1.1


def latency_scan(ips, cfg: Config, progress=None) -> list[Record]:
    out: list[Record] = []
    timeout = cfg.timeout_ms / 1000.0
    step = max(cfg.concurrency * 4, 64)
    with ThreadPoolExecutor(max_workers=cfg.concurrency) as ex:
        for chunk in _chunks(ips, step):
            futs = [
                ex.submit(probe.measure, getattr(x, "ip", x), cfg.port, cfg.attempts, timeout)
                for x in chunk
            ]
            for x, fut in zip(chunk, futs):
                ip = getattr(x, "ip", x)
                try:
                    avg, loss = fut.result()
                except Exception:
                    avg, loss = None, 1.0
                alive = avg is not None and avg <= cfg.tl_max and loss <= cfg.tlr_max
                if alive:
                    out.append(Record(ip=ip, latency=round(avg, 2), loss=round(loss, 2)))
                if progress:
                    progress.add(bool(alive))
    return out


def colo_fill(records: list[Record], cfg: Config, progress=None) -> None:
    if not records:
        return
    with ThreadPoolExecutor(max_workers=min(48, len(records))) as ex:
        futs = {ex.submit(probe.fetch_colo, r.ip): r for r in records}
        for fut, r in futs.items():
            try:
                r.colo = fut.result()
            except Exception:
                r.colo = "N/A"
            if progress:
                progress.add(True)


def speed_fill(records: list[Record], cfg: Config, progress=None) -> None:
    """顺序测速，避免并发抢带宽导致数值失真。"""
    for r in records:
        try:
            r.speed = round(probe.speed_test(r.ip, cfg.speed_seconds), 2)
        except Exception:
            r.speed = 0.0
        if progress:
            progress.add(r.speed > 0)


def pick_best(records: list[Record]) -> Record | None:
    if not records:
        return None
    with_speed = [r for r in records if r.speed > 0]
    if with_speed:
        return max(with_speed, key=lambda r: (r.speed, -r.latency))
    return min(records, key=lambda r: r.latency)


def sample_from(records: list[Record], count: int) -> list[Record]:
    if count >= len(records):
        return list(records)
    return random.sample(records, count)
