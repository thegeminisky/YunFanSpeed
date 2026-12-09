"""CF 优选测试台 —— 电脑端命令行工具（Python 标准库实现）。"""
from __future__ import annotations

import os
import sys
import time
from pathlib import Path

from . import evaluator, ui
from .pool import IPPool
from .store import Config, Record, Store, load_config, save_config

ROOT = Path(__file__).resolve().parent.parent
POOL_FILE = ROOT / "ip.txt"

# 就近机房：库里没有某个 colo 时给替代建议
COLO_NEAR = {
    "STL": ["ORD", "IAD", "DFW", "MCI"],
    "MCI": ["STL", "ORD", "DFW"],
    "ORD": ["STL", "IAD", "DTW", "MSP"],
    "IAD": ["ORD", "EWR", "ATL", "CLT"],
    "DFW": ["STL", "ORD", "IAH", "AUS"],
    "MSP": ["ORD", "STL", "DTW"],
    "DEN": ["DFW", "ORD", "SLC"],
    "LAX": ["SJC", "SAN", "LAS", "PHX"],
    "SJC": ["LAX", "SEA", "PDX"],
    "SEA": ["PDX", "SJC", "LAX"],
    "ATL": ["CLT", "IAD", "MIA"],
    "MIA": ["ATL", "TPA", "IAD"],
    "EWR": ["IAD", "BOS", "PHL"],
    "HKG": ["TPE", "SIN", "NRT"],
    "TPE": ["HKG", "NRT", "MNL"],
    "NRT": ["HND", "KIX", "ICN"],
    "KIX": ["NRT", "ICN", "TPE"],
    "ICN": ["NRT", "KIX", "HKG"],
    "SIN": ["KUL", "BKK", "CGK"],
    "FRA": ["AMS", "CDG", "MUC"],
    "AMS": ["FRA", "BRU", "CDG"],
    "CDG": ["AMS", "LHR", "FRA"],
    "LHR": ["CDG", "AMS", "FRA"],
    "SYD": ["MEL", "BNE"],
    "MEL": ["SYD", "BNE"],
}


def colo_suggest(code: str, present: set[str]) -> str:
    near = COLO_NEAR.get(code, [])
    if not near:
        return ""
    hit = [c for c in near if c in present] or near
    return " / ".join(hit[:3])


def clear() -> None:
    os.system("cls" if os.name == "nt" else "clear")


def ask(text: str, default: str | None = None, secret: bool = False) -> str:
    hint = f" {ui.GREY}[{default}]{ui.RESET}" if default not in (None, "") else ""
    try:
        v = input(f"  {ui.RED}▸{ui.RESET} {text}{hint}: ").strip()
    except (EOFError, KeyboardInterrupt):
        print()
        raise SystemExit(0)
    if not v and default is not None:
        return str(default)
    return v


def ask_num(text: str, default, cast=float, lo=None, hi=None):
    while True:
        v = ask(text, default)
        try:
            n = cast(float(v)) if cast is int else cast(v)
        except (TypeError, ValueError):
            print(f"  {ui.RED}输入无效，请填数字{ui.RESET}")
            continue
        if lo is not None and n < lo:
            print(f"  {ui.RED}不能小于 {lo}{ui.RESET}")
            continue
        if hi is not None and n > hi:
            print(f"  {ui.RED}不能大于 {hi}{ui.RESET}")
            continue
        return n


def ask_yes(text: str, default: bool = False) -> bool:
    d = "Y/n" if default else "y/N"
    v = ask(text, d).strip().lower()
    if not v:
        return default
    return v in ("y", "yes", "是", "1")


def human_count(n: int) -> str:
    if n >= 10000:
        return f"{n:,}（约 {n / 10000:.1f} 万）"
    return f"{n:,}"


def fmt_minutes(seconds: float) -> str:
    m, s = divmod(int(round(seconds)), 60)
    if m >= 60:
        return f"{m // 60} 小时 {m % 60} 分"
    return f"{m} 分 {s:02d} 秒"


def colo_pick(store: Store) -> str:
    colos = store.colos()
    if not colos:
        return ""
    txt = "  ".join(f"{c}×{n}" for c, n in colos[:16])
    print(f"  {ui.GREY}现有地区码（A–Z）：{txt}{ui.RESET}")
    v = ask("按 colo 筛选（输入机房码如 HKG，回车=全部）", "").strip().upper()
    if not v:
        return ""
    present = {c for c, _ in colos}
    if v not in present:
        print(f"  {ui.RED}列表里没有 {v} 的 IP。{ui.RESET}")
        sug = colo_suggest(v, present)
        if sug:
            print(f"  {ui.GREY}建议改选：{sug}{ui.RESET}")
        print(f"  {ui.GREY}可用地区：{' '.join(sorted(present))}{ui.RESET}")
        print(f"  {ui.GREY}地区码由 Cloudflare 按线路实时分配，扫不到某个机房不代表出错。{ui.RESET}")
        time.sleep(2.4)
        return ""
    return v


def colo_counts(records: list[Record]) -> list[tuple[str, int]]:
    cnt: dict[str, int] = {}
    for r in records:
        k = r.colo or "N/A"
        cnt[k] = cnt.get(k, 0) + 1
    return sorted(cnt.items(), key=lambda kv: (kv[0] == "N/A", kv[0]))


def apply_colo(records: list[Record], colo: str) -> list[Record]:
    if not colo:
        return records
    hit = [r for r in records if r.colo.upper() == colo]
    return hit


# ────────────────────────────── 结果展示 ──────────────────────────────
def show_results(records: list[Record], cfg: Config, label: str) -> None:
    if not records:
        clear()
        ui.title(label)
        print(f"  {ui.RED}本轮没有可用 IP。{ui.RESET}")
        print(f"  {ui.GREY}可尝试放宽延迟上限 / 丢包上限，或在设置里换端口。{ui.RESET}")
        input(f"\n  {ui.GREY}回车返回{ui.RESET}")
        return

    mode = {"key": "latency", "colo": ""}

    def scoped() -> list[Record]:
        rows = apply_colo(records, mode["colo"])
        if mode["key"] == "speed":
            return sorted(rows, key=lambda r: (-r.speed, r.latency))
        return sorted(rows, key=lambda r: r.latency)

    def draw() -> list[Record]:
        rows = scoped()
        clear()
        if label:
            ui.title(label)
        best = evaluator.pick_best(rows) if rows else None
        if best is None:
            print(f"  {ui.GOLD}该范围内没有可连通 IP。{ui.RESET}")
            print(f"  {ui.GREY}换个地区码，或先跑一次全量测试把列表攒厚。{ui.RESET}")
            print()
            return rows
        # 最优必须跟着筛选走，不能拿着别的地区冒充
        tag = "按下载速度" if best.speed > 0 else "按延迟"
        scope = f" · colo={mode['colo']}" if mode["colo"] else ""
        print(f"  {ui.GREY}本轮最优 IP（{tag}{scope}）{ui.RESET}")
        ui.big(best.ip)
        line = f"  {ui.GOLD}延迟 {best.latency:.2f} ms{ui.RESET}   "
        line += f"{ui.CYAN}地区 {best.colo}{ui.RESET}   "
        if best.speed > 0:
            line += f"{ui.GREEN}速度 {best.speed:.2f} MB/s{ui.RESET}   "
        line += f"{ui.GREY}丢包 {best.loss * 100:.0f}%{ui.RESET}"
        print(line)
        print()
        return rows

    while True:
        rows = draw()
        head = ["#", "IP 地址", "延迟(ms)", "丢包", "地区码", "速度(MB/s)"]
        data = [
            [str(i + 1), r.ip, f"{r.latency:.2f}", f"{r.loss * 100:.0f}%", r.colo,
             f"{r.speed:.2f}" if r.speed > 0 else "-"]
            for i, r in enumerate(rows)
        ]
        scope = f"· colo={mode['colo']}" if mode["colo"] else ""
        sorttxt = "延迟 ↑" if mode["key"] == "latency" else "速度 ↓"
        print(f"  {ui.GREY}共 {len(rows)} 个可连通 IP {scope} · 排序 {sorttxt}{ui.RESET}")
        ui.table(head, data, ["right", "left", "right", "right", "center", "right"], limit=30)
        print()
        print(f"  {ui.RED}[1]{ui.RESET} 按延迟排序   {ui.RED}[2]{ui.RESET} 按速度排序   "
              f"{ui.RED}[3]{ui.RESET} 按 colo 筛选   {ui.RED}[4]{ui.RESET} 清除筛选   "
              f"{ui.RED}[0]{ui.RESET} 返回")
        key = ask("选择操作", "0").strip().lower()
        if key == "all":
            ui.table(head, data, ["right", "left", "right", "right", "center", "right"], limit=None)
            print()
            input(f"  {ui.GREY}回车返回{ui.RESET}")
        elif key in ("0", "q", ""):
            return
        elif key in ("1", "l"):
            mode["key"] = "latency"
        elif key in ("2", "s"):
            if not any(r.speed > 0 for r in records):
                print(f"  {ui.GOLD}本轮没有测速数据，先跑普通/快速测试再按速度排。{ui.RESET}")
                time.sleep(1.2)
            mode["key"] = "speed"
        elif key in ("3", "c"):
            counts = colo_counts(records)
            print(f"  {ui.GREY}可用地区码（A–Z）：" +
                  "  ".join(f"{c}×{n}" for c, n in counts) + f"{ui.RESET}")
            v = ask("输入 colo 机房码（如 HKG / NRT / LAX）", "").strip().upper()
            if not v:
                continue
            present = {c for c, _ in counts}
            if v not in present:
                print(f"  {ui.RED}列表里没有 {v} 的 IP。{ui.RESET}")
                sug = colo_suggest(v, present)
                if sug:
                    print(f"  {ui.GREY}建议改选：{sug}{ui.RESET}")
                print(f"  {ui.GREY}可用地区：{' '.join(sorted(present))}{ui.RESET}")
                time.sleep(2.2)
            else:
                mode["colo"] = v
        elif key in ("4", "a"):
            mode["colo"] = ""


# ────────────────────────────── 三个测试 ──────────────────────────────
def flow_full(pool: IPPool, cfg: Config, store: Store) -> None:
    clear()
    ui.title("全量测试 · 从 CF IP 池按比例抽样")
    ui.info("IP 池", f"{ui.GOLD}{pool.describe()}{ui.RESET}")
    ui.info("当前比例", f"{ui.GOLD}{cfg.ratio:g}%{ui.RESET} ≈ {human_count(pool.ratio_count(cfg.ratio))} 个 IP")
    ui.info("并发 / 超时", f"{cfg.concurrency} 线程 / {cfg.timeout_ms} ms × {cfg.attempts} 次")
    print()
    ratio = ask_num("抽样比例（% ，回车用当前值）", f"{cfg.ratio:g}", float, 0.001, 100)
    cfg.ratio = ratio
    save_config(cfg)

    count = pool.ratio_count(ratio)
    print(f"\n  {ui.GREY}正在抽样估算耗时…{ui.RESET}", end="", flush=True)
    per = evaluator.calibrate(pool, 30, cfg.timeout_ms / 1000, cfg.port)
    est = evaluator.estimate_seconds(count, cfg, per)
    print("\r\033[K", end="")
    ui.info("抽样数量", f"{ui.GOLD}{human_count(count)}{ui.RESET}")
    ui.info("预估耗时", f"{ui.GOLD}{fmt_minutes(est)}{ui.RESET}（实测均值 {per * 1000:.0f} ms/次）")
    print()
    if not ask_yes("开始测试？", True):
        return

    ips = pool.sample(count)
    prog = ui.Progress(len(ips), "延迟测速")
    t0 = time.time()
    print()
    records = evaluator.latency_scan(ips, cfg, prog)
    prog.close()
    print(f"  {ui.GREEN}延迟测速完成{ui.RESET}  可用 {len(records)} / {len(ips)}  用时 {time.time() - t0:.0f}s")

    if records:
        print(f"\n  {ui.GREY}正在补全地区码…{ui.RESET}")
        p2 = ui.Progress(len(records), "地区码")
        print()
        evaluator.colo_fill(records, cfg, p2)
        p2.close()
        store.upsert(records)
        dropped = store.drop_low_speed(cfg.speed_min)
        if dropped:
            print(f"  {ui.GREY}按速度下限 {cfg.speed_min} MB/s 剔除 {dropped} 个{ui.RESET}")

    show_results(records, cfg, f"全量测试结果 · 抽样 {ratio:g}% / {len(ips):,} 个")


def flow_normal(cfg: Config, store: Store) -> None:
    clear()
    ui.title("普通测试 · 基于可连通 IP 列表")
    if not store.items:
        print(f"  {ui.RED}可连通列表为空，先跑一次「全量测试」。{ui.RESET}")
        input(f"\n  {ui.GREY}回车返回{ui.RESET}")
        return
    ui.info("列表规模", f"{ui.GOLD}{len(store.items):,}{ui.RESET} 个 IP")
    print()

    colo = ""
    if ask_yes("是否按 colo 筛选测试范围？", False):
        colo = colo_pick(store)
    pool = [r for r in store.all() if not colo or r.colo.upper() == colo]
    if not pool:
        colos = store.colos()
        print(f"  {ui.RED}列表里没有 {colo} 的 IP。{ui.RESET}")
        sug = colo_suggest(colo, {c for c, _ in colos})
        if sug:
            print(f"  {ui.GREY}建议改选：{sug}{ui.RESET}")
        print(f"  {ui.GREY}现有地区：{' '.join(c for c, _ in colos) or '-'}{ui.RESET}")
        print(f"  {ui.GREY}地区码由 Cloudflare 按线路实时分配，扫不到某个机房不代表出错。{ui.RESET}")
        input(f"\n  {ui.GREY}回车返回{ui.RESET}")
        return
    ui.info("本次范围", f"{len(pool)} 个 IP" + (f"（colo={colo}）" if colo else ""))
    ui.info("测速数量", f"延迟前 {cfg.speed_normal} 名")
    print()
    if not ask_yes("开始测试？", True):
        return

    print()
    prog = ui.Progress(len(pool), "延迟测速")
    fresh = evaluator.latency_scan(pool, cfg, prog)
    prog.close()
    # 未复活的 IP 从列表移除（网络环境变了），其余更新延迟
    alive = {r.ip for r in fresh}
    removed = 0
    for r in pool:
        if r.ip not in alive:
            if r.ip in store.items:
                del store.items[r.ip]
                removed += 1
    for r in fresh:
        old = store.items.get(r.ip)
        if old:
            old.latency, old.loss = r.latency, r.loss
    store.save()
    print(f"  {ui.GREEN}延迟完成{ui.RESET}  可用 {len(fresh)} / {len(pool)}" +
          (f"  移除失效 {removed}" if removed else ""))

    top = sorted(fresh, key=lambda r: r.latency)[: cfg.speed_normal]
    if top:
        print(f"\n  {ui.GREY}正在对延迟前 {len(top)} 名做下载测速（每个 {cfg.speed_seconds:g}s）…{ui.RESET}")
        print()
        p2 = ui.Progress(len(top), "下载测速")
        evaluator.speed_fill(top, cfg, p2)
        p2.close()
        for r in top:
            if r.ip in store.items:
                store.items[r.ip].speed = r.speed
        store.save()
        track = [store.items[r.ip] for r in top if r.speed > 0]
    else:
        track = []

    show_results(fresh, cfg, f"普通测试结果 · 范围 {len(pool)} 个 · 前 {len(top)} 名已测速")


def flow_quick(cfg: Config, store: Store) -> None:
    clear()
    ui.title("快速测试 · 从可连通列表随机抽样")
    if not store.items:
        print(f"  {ui.RED}可连通列表为空，先跑一次「全量测试」。{ui.RESET}")
        input(f"\n  {ui.GREY}回车返回{ui.RESET}")
        return
    colo = ""
    if ask_yes("是否按 colo 筛选测试范围？", False):
        colo = colo_pick(store)
    pool = [r for r in store.all() if not colo or r.colo.upper() == colo]
    if not pool:
        colos = store.colos()
        print(f"  {ui.RED}列表里没有 {colo} 的 IP。{ui.RESET}")
        sug = colo_suggest(colo, {c for c, _ in colos})
        if sug:
            print(f"  {ui.GREY}建议改选：{sug}{ui.RESET}")
        print(f"  {ui.GREY}现有地区：{' '.join(c for c, _ in colos) or '-'}{ui.RESET}")
        print(f"  {ui.GREY}地区码由 Cloudflare 按线路实时分配，扫不到某个机房不代表出错。{ui.RESET}")
        input(f"\n  {ui.GREY}回车返回{ui.RESET}")
        return
    pick = evaluator.sample_from(pool, cfg.quick_count)
    ui.info("本次范围", f"{len(pick)} 个 IP" + (f"（colo={colo}）" if colo else "") +
            (f"，列表不足 {cfg.quick_count} 个，全量使用" if len(pool) <= cfg.quick_count else ""))
    ui.info("测速数量", f"延迟前 {cfg.speed_quick} 名")
    print()
    if not ask_yes("开始测试？", True):
        return

    print()
    prog = ui.Progress(len(pick), "延迟测速")
    fresh = evaluator.latency_scan(pick, cfg, prog)
    prog.close()
    print(f"  {ui.GREEN}延迟完成{ui.RESET}  可用 {len(fresh)} / {len(pick)}")

    top = sorted(fresh, key=lambda r: r.latency)[: cfg.speed_quick]
    if top:
        print(f"\n  {ui.GREY}正在对延迟前 {len(top)} 名做下载测速…{ui.RESET}")
        print()
        p2 = ui.Progress(len(top), "下载测速")
        evaluator.speed_fill(top, cfg, p2)
        p2.close()
        for r in top:
            if r.ip in store.items:
                store.items[r.ip].latency = r.latency
                store.items[r.ip].speed = r.speed
        store.save()
        track = [store.items[r.ip] for r in top if r.speed > 0]
    else:
        track = []

    show_results(fresh, cfg, f"快速测试结果 · 抽样 {len(pick)} 个 · 前 {len(top)} 名已测速")


def view_store(cfg: Config, store: Store) -> None:
    clear()
    if not store.items:
        print(f"  {ui.GREY}列表为空，先跑一次全量测试。{ui.RESET}")
        input(f"\n  {ui.GREY}回车返回{ui.RESET}")
        return
    ui.title("可连通 IP 列表")
    ui.info("数量", f"{len(store.items):,} 个")
    if store.updated:
        ui.info("更新于", time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(store.updated)))
    colos = store.colos()
    ui.info("地区分布", "  ".join(f"{c}×{n}" for c, n in colos[:16]) or "-")
    show_results(store.all(), cfg, "")


def settings(cfg: Config) -> None:
    while True:
        clear()
        ui.title("设置")
        items = [
            ("1", "抽样比例", f"{cfg.ratio:g}%"),
            ("2", "并发线程", str(cfg.concurrency)),
            ("3", "单次超时", f"{cfg.timeout_ms} ms"),
            ("4", "探测次数", f"{cfg.attempts} 次"),
            ("5", "测速端口", str(cfg.port)),
            ("6", "延迟上限", f"{cfg.tl_max} ms"),
            ("7", "丢包上限", f"{cfg.tlr_max:.2f}"),
            ("8", "普通测试测速数", str(cfg.speed_normal)),
            ("9", "快速测试测速数", str(cfg.speed_quick)),
            ("10", "快速测试抽样数", str(cfg.quick_count)),
            ("11", "单 IP 测速时长", f"{cfg.speed_seconds:g} s"),
            ("12", "速度下限", f"{cfg.speed_min:g} MB/s"),
        ]
        for k, name, val in items:
            print(f"  {ui.RED}[{k:>2}]{ui.RESET}  {ui.pad(name, 20)} {ui.GOLD}{val}{ui.RESET}")
        print(f"\n  {ui.RED}[0]{ui.RESET}  返回主菜单")
        k = ask("修改哪一项", "0").strip()
        if k in ("0", "", "q"):
            save_config(cfg)
            return
        if k == "1":
            cfg.ratio = ask_num("抽样比例 %", f"{cfg.ratio:g}", float, 0.001, 100)
        elif k == "2":
            cfg.concurrency = ask_num("并发线程（≤500）", cfg.concurrency, int, 1, 500)
        elif k == "3":
            cfg.timeout_ms = ask_num("单次超时 ms", cfg.timeout_ms, int, 100, 10000)
        elif k == "4":
            cfg.attempts = ask_num("探测次数", cfg.attempts, int, 1, 10)
        elif k == "5":
            cfg.port = ask_num("测速端口", cfg.port, int, 1, 65535)
        elif k == "6":
            cfg.tl_max = ask_num("平均延迟上限 ms", cfg.tl_max, int, 1, 9999)
        elif k == "7":
            cfg.tlr_max = ask_num("丢包率上限 0~1", cfg.tlr_max, float, 0.0, 1.0)
        elif k == "8":
            cfg.speed_normal = ask_num("普通测试测速数量", cfg.speed_normal, int, 1, 200)
        elif k == "9":
            cfg.speed_quick = ask_num("快速测试测速数量", cfg.speed_quick, int, 1, 50)
        elif k == "10":
            cfg.quick_count = ask_num("快速测试抽样数量", cfg.quick_count, int, 1, 100000)
        elif k == "11":
            cfg.speed_seconds = ask_num("单 IP 测速时长 s", f"{cfg.speed_seconds:g}", float, 1, 30)
        elif k == "12":
            cfg.speed_min = ask_num("速度下限 MB/s（0=不限）", f"{cfg.speed_min:g}", float, 0, 100)
        save_config(cfg)


def menu() -> None:
    ui.init()
    pool = IPPool(POOL_FILE)
    cfg = load_config()
    store = Store()

    while True:
        clear()
        print()
        print(f"  {ui.RED}{ui.BOLD}CF 优选测试台{ui.RESET}  {ui.GREY}v1.0  ·  CloudflareSpeedTest 本地版{ui.RESET}")
        print(f"  {ui.GREY}────────────────────────────────────────────────────────────{ui.RESET}")
        print(f"  IP 池 {ui.GOLD}{pool.total:,}{ui.RESET} 个  "
              f"│  可连通 {ui.GOLD}{len(store.items):,}{ui.RESET} 个  "
              f"│  抽样 {ui.GOLD}{cfg.ratio:g}%{ui.RESET}  "
              f"│  并发 {ui.GOLD}{cfg.concurrency}{ui.RESET}")
        print()
        print(f"  {ui.RED}[1]{ui.RESET}  {ui.BOLD}全量测试{ui.RESET}   {ui.GREY}从 IP 池按比例抽样，跑完得到可连通列表{ui.RESET}")
        print(f"  {ui.RED}[2]{ui.RESET}  {ui.BOLD}普通测试{ui.RESET}   {ui.GREY}测可连通列表 + 前 {cfg.speed_normal} 名下载测速{ui.RESET}")
        print(f"  {ui.RED}[3]{ui.RESET}  {ui.BOLD}快速测试{ui.RESET}   {ui.GREY}随机 {cfg.quick_count} 个 + 前 {cfg.speed_quick} 名测速{ui.RESET}")
        print(f"  {ui.RED}[4]{ui.RESET}  查看可连通列表")
        print(f"  {ui.RED}[5]{ui.RESET}  设置")
        print(f"  {ui.RED}[0]{ui.RESET}  退出")
        print()
        k = ask("请选择", "1").strip().lower()
        try:
            if k in ("1", "f"):
                flow_full(pool, cfg, store)
            elif k in ("2", "n"):
                flow_normal(cfg, store)
            elif k in ("3", "q"):
                flow_quick(cfg, store)
            elif k == "4":
                view_store(cfg, store)
            elif k == "5":
                settings(cfg)
            elif k in ("0", "exit"):
                clear()
                print(f"\n  {ui.GREY}再见。{ui.RESET}\n")
                return
        except SystemExit:
            raise
        except KeyboardInterrupt:
            print(f"\n  {ui.GREY}已中断。{ui.RESET}")
            time.sleep(0.6)


if __name__ == "__main__":
    try:
        menu()
    except KeyboardInterrupt:
        print()
