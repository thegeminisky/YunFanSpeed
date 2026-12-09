"""终端渲染：配色、框线表格、大字 IP、进度条。"""
from __future__ import annotations

import ctypes
import os
import shutil
import sys
import time
import unicodedata

RESET = "\033[0m"
BOLD = "\033[1m"
DIM = "\033[2m"
RED = "\033[38;5;203m"
GOLD = "\033[38;5;179m"
GREEN = "\033[38;5;108m"
CYAN = "\033[38;5;109m"
GREY = "\033[38;5;244m"

WIDE = {"W", "F"}


def init() -> None:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    if os.name == "nt":
        try:
            k = ctypes.windll.kernel32
            k.SetConsoleMode(k.GetStdHandle(-11), 7)
        except Exception:
            pass
        try:
            k.SetConsoleTitleW("CF 优选测试台 · CloudflareSpeedTest")
        except Exception:
            pass


def width(s: str) -> int:
    w = 0
    for ch in s:
        w += 2 if unicodedata.east_asian_width(ch) in WIDE else 1
    return w


def pad(s: str, w: int, align: str = "left") -> str:
    gap = max(0, w - width(s))
    if align == "right":
        return " " * gap + s
    if align == "center":
        left = gap // 2
        return " " * left + s + " " * (gap - left)
    return s + " " * gap


def cols() -> int:
    return max(60, min(shutil.get_terminal_size((100, 30)).columns, 118))


def rule(ch: str = "─") -> str:
    return GREY + ch * min(cols() - 2, 104) + RESET


def title(text: str) -> None:
    print()
    print(f"{RED}{BOLD}  {text}{RESET}")
    print(rule())


def info(k: str, v: str) -> None:
    print(f"  {GREY}{k}{RESET}  {v}")


def boxed(lines: list[str], color: str = GREY) -> None:
    w = max(width(x) for x in lines) + 4
    print(f"  {color}╭{'─' * w}╮{RESET}")
    for x in lines:
        print(f"  {color}│{RESET}  {x}{' ' * (w - 2 - width(x))}{color}│{RESET}")
    print(f"  {color}╰{'─' * w}╯{RESET}")


DIGITS = {
    "0": ("████", "█  █", "█  █", "█  █", "████"),
    "1": ("  █ ", " ██ ", "  █ ", "  █ ", " ███"),
    "2": ("████", "   █", "████", "█   ", "████"),
    "3": ("████", "   █", "████", "   █", "████"),
    "4": ("█  █", "█  █", "████", "   █", "   █"),
    "5": ("████", "█   ", "████", "   █", "████"),
    "6": ("████", "█   ", "████", "█  █", "████"),
    "7": ("████", "   █", "  █ ", "  █ ", "  █ "),
    "8": ("████", "█  █", "████", "█  █", "████"),
    "9": ("████", "█  █", "████", "   █", "████"),
    ".": ("    ", "    ", "    ", " ██ ", " ██ "),
    ":": ("    ", " ██ ", "    ", " ██ ", "    "),
    "-": ("    ", "    ", "████", "    ", "    "),
    " ": ("    ", "    ", "    ", "    ", "    "),
    "m": ("    ", "█ ██", "██ █", "█  █", "█  █"),
    "s": ("    ", " ███", "█   ", " ██ ", "███ "),
}


def big(text: str, color: str = RED) -> None:
    rows = ["", "", "", "", ""]
    for ch in text:
        pat = DIGITS.get(ch, DIGITS[" "])
        for i in range(5):
            rows[i] += pat[i] + " "
    print()
    for r in rows:
        print(f"  {color}{BOLD}{r}{RESET}")
    print()


def bar(done: int, total: int, ok: int, started: float, extra: str = "") -> str:
    total = max(1, total)
    span = min(cols() - 34, 44)
    filled = int(span * done / total)
    elapsed = max(0.001, time.time() - started)
    rate = done / elapsed
    eta = (total - done) / rate if rate > 0.01 else 0
    pct = done * 100.0 / total
    line = (
        f"  {GREY}[{RESET}{RED}{'█' * filled}{GREY}{'░' * (span - filled)}{RESET}{GREY}]{RESET} "
        f"{BOLD}{pct:5.1f}%{RESET}  {done:>7}/{total:<7} "
        f"{GREEN}可用 {ok}{RESET}  {GREY}剩余 {eta / 60:4.1f} 分{RESET}  {extra}"
    )
    return line


class Progress:
    def __init__(self, total: int, label: str = ""):
        self.total = total
        self.done = 0
        self.ok = 0
        self.t0 = time.time()
        self.label = label
        self._last = 0.0

    def add(self, ok: bool = True, count: int = 1) -> None:
        self.done += count
        if ok:
            self.ok += count
        self.render()

    def render(self, force: bool = False) -> None:
        now = time.time()
        if not force and now - self._last < 0.08:
            return
        self._last = now
        sys.stdout.write("\r\033[K" + bar(self.done, self.total, self.ok, self.t0, self.label))
        sys.stdout.flush()

    def close(self) -> None:
        self.render(force=True)
        sys.stdout.write("\n")
        sys.stdout.flush()


def table(headers: list[str], rows: list[list[str]], aligns: list[str],
          limit: int | None = None) -> None:
    widths = [width(h) for h in headers]
    for r in rows:
        for i, c in enumerate(r):
            widths[i] = max(widths[i], width(c))
    def fmt(cells: list[str], color: str = "") -> str:
        out = []
        for i, c in enumerate(cells):
            out.append(pad(c, widths[i], aligns[i]))
        line = "  " + ("  ".join(out))
        return f"{color}{line}{RESET}"
    print(f"{GREY}  " + "  ".join(pad(h, widths[i], aligns[i]) for i, h in enumerate(headers)) + RESET)
    print("  " + GREY + "  ".join("─" * w for w in widths) + RESET)
    for r in rows[:limit] if limit else rows:
        print(fmt(r))
    if limit and len(rows) > limit:
        print(f"{GREY}  … 还有 {len(rows) - limit} 条，输入 all 显示全部{RESET}")
