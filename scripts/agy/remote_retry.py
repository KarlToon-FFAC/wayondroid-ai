"""Compact Windows interactive TTY proxy that forwards I/O and delegates retries."""
from __future__ import annotations
import argparse, ctypes, msvcrt, queue, shutil, sys, threading, time
import pyte
from winpty import PtyProcess

EVAL_INTERVAL, POLL_INTERVAL = 0.25, 0.01
EXT_KEYS = {
    "H": "\x1b[A", "P": "\x1b[B", "M": "\x1b[C", "K": "\x1b[D", "G": "\x1b[H",
    "O": "\x1b[F", "I": "\x1b[5~", "Q": "\x1b[6~", "R": "\x1b[2~", "S": "\x1b[3~",
}

def parse_args(argv: list[str] | None = None) -> tuple[str, list[str]]:
    raw = list(sys.argv[1:] if argv is None else argv)
    head, child = (raw[: raw.index("--")], raw[raw.index("--") + 1 :]) if "--" in raw else (raw, [])
    parser = argparse.ArgumentParser(description="Interactive Windows TTY proxy for AGY.")
    parser.add_argument("--agy", required=True, help="Path to agy executable.")
    ns = parser.parse_args(head)
    for arg in child:
        flag = arg.partition("=")[0]
        if flag in ("--remote-control", "--no-server"):
            parser.error(f"child arguments after '--' must not include {flag}")
        if arg.startswith("--server="):
            parser.error("child arguments after '--' must use literal --server, not --server=...")
    if "--server" not in child:
        parser.error("child arguments after '--' must include --server")
    return ns.agy, child

def _console_modes(saved: list[tuple[int, int]] | None = None) -> list[tuple[int, int]]:
    k32 = ctypes.windll.kernel32
    if saved is not None:
        for h, m in saved: k32.SetConsoleMode(h, m)
        return []
    out: list[tuple[int, int]] = []
    # Enable VT output (-11, 0x0004) and disable processed input (-10, 0x0001) so Ctrl-C forwards.
    for sid, on, off in ((-11, 0x0004, 0), (-10, 0, 0x0001)):
        h, m = k32.GetStdHandle(sid), ctypes.c_uint32()
        if h and h != -1 and k32.GetConsoleMode(h, ctypes.byref(m)):
            out.append((h, m.value)); k32.SetConsoleMode(h, (m.value | on) & ~off)
    return out

def _read_key() -> str:
    ch = msvcrt.getwch()
    return EXT_KEYS.get(msvcrt.getwch(), "") if ch in ("\x00", "\xe0") else ch

def _load_policy():
    try:
        from retry_policy import RetryPolicy
    except ImportError:
        from .retry_policy import RetryPolicy
    return RetryPolicy()

def _safe_write(proc: PtyProcess, data: str) -> bool:
    try:
        proc.write(data); return True
    except (EOFError, OSError):
        return False

def run_proxy(agy_path: str, child_args: list[str]) -> int:
    policy = _load_policy()
    cols, rows = shutil.get_terminal_size((120, 40))
    screen, out_q = pyte.Screen(cols, rows), queue.Queue()
    stream = pyte.Stream(screen)
    proc = PtyProcess.spawn([agy_path, *child_args], dimensions=(rows, cols))

    def reader() -> None:
        while True:
            try:
                chunk = proc.read(4096)
            except (EOFError, OSError):
                out_q.put(None); return
            if chunk: out_q.put(chunk)
            elif not proc.isalive(): out_q.put(None); return
            else: time.sleep(POLL_INTERVAL)

    threading.Thread(target=reader, daemon=True).start()
    last_act = time.monotonic()
    next_eval, eof, dead_since = last_act + EVAL_INTERVAL, False, None

    def drain_out() -> bool:
        nonlocal eof, last_act
        saw = False
        while True:
            try: item = out_q.get_nowait()
            except queue.Empty: return saw
            if item is None: eof = True; return saw
            sys.stdout.write(item); sys.stdout.flush(); stream.feed(item)
            last_act, saw = time.monotonic(), True
            forward_in()

    def forward_in() -> bool:
        nonlocal last_act
        sent = False
        while msvcrt.kbhit():
            data = _read_key()
            if data and proc.isalive() and _safe_write(proc, data):
                last_act, sent = time.monotonic(), True
        return sent

    saved_modes = _console_modes()
    try:
        while not (eof and out_q.empty()):
            try:
                nc, nr = shutil.get_terminal_size((cols, rows))
                if (nc, nr) != (cols, rows):
                    cols, rows = nc, nr; proc.setwinsize(rows, cols); screen.resize(rows, cols)
                saw_io = drain_out() | forward_in()
                now = time.monotonic()
                if saw_io:
                    next_eval = now + EVAL_INTERVAL
                elif now - last_act >= EVAL_INTERVAL and now >= next_eval and proc.isalive():
                    snap = list(screen.display)
                    action = policy.feed(snap, now)
                    next_eval = time.monotonic() + EVAL_INTERVAL
                    if action and not (drain_out() | forward_in()):
                        now2 = time.monotonic()
                        if (now2 - last_act >= EVAL_INTERVAL and list(screen.display) == snap
                                and proc.isalive() and _safe_write(proc, action)):
                            last_act, next_eval = now2, now2 + EVAL_INTERVAL
                if eof: break
                if not proc.isalive():
                    dead_since = dead_since or time.monotonic()
                    if time.monotonic() - dead_since >= 0.5: drain_out(); break
                time.sleep(POLL_INTERVAL)
            except KeyboardInterrupt:
                if proc.isalive() and _safe_write(proc, "\x03"):
                    last_act = time.monotonic(); next_eval = last_act + EVAL_INTERVAL
    finally:
        _console_modes(saved_modes)
    try: rc = proc.wait()
    except Exception: rc = None
    return proc.exitstatus if isinstance(proc.exitstatus, int) else (rc if isinstance(rc, int) else 0)

def main(argv: list[str] | None = None) -> int:
    return run_proxy(*parse_args(argv))

if __name__ == "__main__":
    raise SystemExit(main())
