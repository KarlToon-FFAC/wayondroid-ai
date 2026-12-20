# AGY Remote Retry Proxy

Compact Windows interactive TTY proxy for `agy` built on `pywinpty` and `pyte`.
It forwards live ANSI terminal output and interactive keyboard input while
delegating bounded retry decisions to `RetryPolicy` in the adjacent
`retry_policy.py` module.

## Environment and Install

Pre-installed environment on this machine:

```powershell
D:\git\.tools\agy-native\retry-env\Scripts\python.exe
```

To set up the environment on another Windows machine:

```powershell
python -m venv .tools\agy-native\retry-env
.tools\agy-native\retry-env\Scripts\python.exe -m pip install -r scripts\agy\requirements.txt
```

Pinned dependencies are listed in `requirements.txt` (`pywinpty==3.1.2`,
`pyte==0.8.2`).

## Usage

Attach each conversation to the single shared AGY remote control daemon with
`--server` instead of starting a new remote control instance per shell:

```powershell
D:\git\.tools\agy-native\retry-env\Scripts\python.exe scripts\agy\remote_retry.py `
  --agy D:\git\.tools\agy-native\agy.exe `
  -- --server --dangerously-skip-permissions --model gemini-helium-xhigh --effort xhigh -i "<prompt>"
```

All flags after `--` are passed through to `agy`. Literal `--server` is
required; `--server=...`, `--remote-control`, and `--no-server` (including `=`
forms) are rejected to prevent overriding or spawning new instances.

### Model Defaults and Fallback

Verify model IDs and flags with `agy models` and `agy --help` before launching:

- Default (routine tasks): `--model gemini-helium-xhigh --effort xhigh`
- Complex reasoning tasks: `--model claude-sonnet-5-5-medium --effort medium`
- Fallback (only when Sonnet quota is explicitly exhausted): `--model gemini-4-neon-medium --effort medium` (report the switch and reason)

## Behavior and Safety

- Forwards live ANSI output and resizes the PTY and `pyte` screen when the
  console window changes size.
- Forwards Windows console keyboard input via `msvcrt` (including Enter,
  arrow/navigation keys, Ctrl+C, and `/exit`) and restores console modes on
  exit.
- Evaluates `list(screen.display)` with `RetryPolicy.feed(screen, now)` every
  `0.25s` while idle (no output or input).
- Uses bounded retries (`RetryPolicy` defaults: `max_attempts=3`,
  `stable_seconds=1.0`, `backoff_seconds=(5.0, 15.0, 30.0)`) only for a
  stable, focused model-unavailable `Retry` confirmation with no active
  countdown.
- Sends a non-empty action returned by `RetryPolicy.feed` only if the child is
  still alive and idle, no new output or input arrived, and the rendered
  screen snapshot is unchanged.
- Does not write logs or automatically trust, approve, or confirm login,
  permission, command, quota, or billing prompts.
