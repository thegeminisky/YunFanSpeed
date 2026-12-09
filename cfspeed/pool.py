"""Cloudflare IP 池：解析 ip.txt 中的 CIDR 段，按比例均匀抽样。"""
from __future__ import annotations

import bisect
import ipaddress
import random
from dataclasses import dataclass
from pathlib import Path


@dataclass
class Range:
    first: int
    count: int
    label: str


class IPPool:
    def __init__(self, path: str | Path):
        self.path = Path(path)
        self.ranges: list[Range] = []
        self.starts: list[int] = []
        self._load()

    def _load(self) -> None:
        if not self.path.exists():
            raise FileNotFoundError(f"IP 段文件不存在: {self.path}")
        for raw in self.path.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            try:
                net = ipaddress.ip_network(line, strict=False)
            except ValueError:
                continue
            if net.version != 4:
                continue
            self.ranges.append(
                Range(int(net.network_address), net.num_addresses, str(net))
            )
        # 合并区间并生成前缀和（ip.txt 中的段有重叠，必须去重）
        self.ranges.sort(key=lambda r: r.first)
        merged: list[Range] = []
        for r in self.ranges:
            if merged and r.first <= merged[-1].first + merged[-1].count:
                prev = merged[-1]
                end = max(prev.first + prev.count, r.first + r.count)
                prev.count = end - prev.first
            else:
                merged.append(Range(r.first, r.count, r.label))
        self.ranges = merged
        acc = 0
        self.starts = []
        for r in self.ranges:
            self.starts.append(acc)
            acc += r.count
        self.total = acc

    def ip_at(self, index: int) -> str:
        i = bisect.bisect_right(self.starts, index) - 1
        r = self.ranges[i]
        return str(ipaddress.ip_address(r.first + (index - self.starts[i])))

    def sample(self, count: int, rng: random.Random | None = None) -> list[str]:
        """在整个池子里无重复地均匀抽样 count 个 IP（按段大小加权）。"""
        n = min(count, self.total)
        if n <= 0:
            return []
        rng = rng or random.Random()
        idx = rng.sample(range(self.total), n)
        return [self.ip_at(i) for i in idx]

    def all_ips(self):
        for i in range(self.total):
            yield self.ip_at(i)

    def ratio_count(self, percent: float) -> int:
        return max(1, int(self.total * percent / 100.0))

    def describe(self) -> str:
        return f"{len(self.ranges)} 个 IP 段 / 共 {self.total:,} 个 IPv4 地址"
