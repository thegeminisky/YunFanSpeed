"""可连通 IP 列表与配置的持久化（JSON）。"""
from __future__ import annotations

import json
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

DATA = Path(__file__).resolve().parent.parent / "data"


@dataclass
class Config:
    ratio: float = 1.0          # 全量测试抽样比例（%）
    concurrency: int = 300      # 延迟测速并发
    timeout_ms: int = 1000      # 单次超时
    port: int = 443
    attempts: int = 3           # 每个 IP 的探测次数
    tl_max: int = 9999          # 平均延迟上限
    tlr_max: float = 1.0        # 丢包率上限
    quick_count: int = 1000     # 快速测试抽取数量
    speed_normal: int = 20      # 普通测试测速数量
    speed_quick: int = 5        # 快速测试测速数量
    speed_seconds: float = 8.0  # 单 IP 测速时长
    speed_min: float = 0.0      # 速度下限（MB/s），低于则丢弃
    colo: str = ""              # 默认 colo 过滤


@dataclass
class Record:
    ip: str
    latency: float = 0.0
    loss: float = 0.0
    colo: str = "N/A"
    speed: float = 0.0
    ts: float = field(default_factory=time.time)


def _ensure() -> None:
    DATA.mkdir(parents=True, exist_ok=True)


def load_config() -> Config:
    _ensure()
    p = DATA / "config.json"
    if not p.exists():
        cfg = Config()
        save_config(cfg)
        return cfg
    try:
        raw = json.loads(p.read_text(encoding="utf-8"))
    except Exception:
        return Config()
    cfg = Config()
    for k, v in raw.items():
        if hasattr(cfg, k):
            cur = getattr(cfg, k)
            try:
                setattr(cfg, k, type(cur)(v))
            except Exception:
                pass
    return cfg


def save_config(cfg: Config) -> None:
    _ensure()
    (DATA / "config.json").write_text(
        json.dumps(asdict(cfg), ensure_ascii=False, indent=2), encoding="utf-8"
    )


class Store:
    def __init__(self) -> None:
        _ensure()
        self.path = DATA / "ips.json"
        self.items: dict[str, Record] = {}
        self.updated: float = 0.0
        self.load()

    def load(self) -> None:
        if not self.path.exists():
            return
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except Exception:
            return
        self.updated = raw.get("updated", 0.0)
        for d in raw.get("ips", []):
            try:
                self.items[d["ip"]] = Record(**{k: d[k] for k in d if k in Record.__dataclass_fields__})
            except Exception:
                continue

    def save(self) -> None:
        self.updated = time.time()
        payload = {
            "updated": self.updated,
            "count": len(self.items),
            "ips": [asdict(r) for r in self.items.values()],
        }
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self.path)

    def upsert(self, records: list[Record]) -> None:
        for r in records:
            self.items[r.ip] = r
        self.save()

    def all(self) -> list[Record]:
        return list(self.items.values())

    def colos(self) -> list[tuple[str, int]]:
        """地区码清单：按字母 A–Z，N/A（未知）排最后。"""
        cnt: dict[str, int] = {}
        for r in self.items.values():
            k = r.colo or "N/A"
            cnt[k] = cnt.get(k, 0) + 1
        return sorted(cnt.items(), key=lambda kv: (kv[0] == "N/A", kv[0]))

    def drop_low_speed(self, minimum: float) -> int:
        if minimum <= 0:
            return 0
        bad = [k for k, r in self.items.items() if r.speed > 0 and r.speed < minimum]
        for k in bad:
            del self.items[k]
        if bad:
            self.save()
        return len(bad)
