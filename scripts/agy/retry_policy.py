"""Bounded retry policy for rendered pyte terminal screens."""

from __future__ import annotations

import re

_UNAVAILABLE_RE = re.compile(
    r"^(?:[⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏⚠!✕×✖✗●○◦•·*+-]\s*)*(?:error:\s*)?"
    r"(?:gemini(?:\s+[\w.-]+){0,3}\s+)?model\s+(?:is\s+)?(?:currently\s+|temporarily\s+)?unavailable"
    r"(?:\s*[.,]\s*please\s+try\s+again)?\s*[.!…]*$",
    re.I,
)
_COUNTDOWN_RE = re.compile(
    r"\b(?:retrying\s+in|retry\s+in|attempt\s+\d+\s*/\s*\d+|waiting\b|please\s+wait|backing\s+off)\b", re.I
)
_FOCUSED_RETRY_RE = re.compile(r"^\s*[>❯›▸→]\s*Retry\s*$")
_FOCUSED_ANY_RE = re.compile(r"^\s*[>❯›▸→]\s*\S")
_UNFOCUSED_OPT_RE = re.compile(r"^\s*(?:Retry|Cancel|Abort|Exit|Quit|Dismiss|Skip)\s*$", re.I)
_FOOTER_RE = re.compile(r"\benter\b.*\b(?:confirm|select)\b", re.I)
_FORBIDDEN_RE = re.compile(
    r"\b(?:allow|approve|approval|permission|command|execute|run\s+this|trust|login|log\s+in|"
    r"sign\s+in|auth\w*|oauth|token|password|credential|quota|limit\s+reached|billing|credit|"
    r"payment|upgrade|subscribe|switch\s+model|accept|decline|grant|yes|always\s+allow|delete)\b",
    re.I,
)


def _extract_retry_modal(screen: list[str]) -> tuple[str, ...] | None:
    lines = [row.rstrip() for row in screen]
    while lines and not lines[-1].strip():
        lines.pop()
    tail = lines[-12:]
    non_empty = [(i, ln.strip()) for i, ln in enumerate(tail) if ln.strip()]
    if len(non_empty) < 3 or not _FOOTER_RE.search(non_empty[-1][1]):
        return None
    status_idx = max((idx for idx, (_, text) in enumerate(non_empty[:-1]) if _UNAVAILABLE_RE.search(text)), default=None)
    if status_idx is None:
        return None
    status_pos = non_empty[status_idx][0]
    above = [text for _, text in non_empty[max(0, status_idx - 2) : status_idx]]
    if any(_FORBIDDEN_RE.search(ln) for ln in above):
        return None
    modal = [ln.strip() for ln in tail[status_pos : non_empty[-1][0] + 1] if ln.strip()]
    if len(modal) < 3 or any(_COUNTDOWN_RE.search(ln) or _FORBIDDEN_RE.search(ln) for ln in modal):
        return None
    body = modal[1:-1]
    focused = [ln for ln in body if _FOCUSED_ANY_RE.match(ln)]
    if len(focused) != 1 or not _FOCUSED_RETRY_RE.match(focused[0]):
        return None
    if any(not (_FOCUSED_RETRY_RE.match(ln) or _UNFOCUSED_OPT_RE.match(ln)) for ln in body):
        return None
    return tuple(modal)


class RetryPolicy:
    """Returns '\\r' only for a stable, focused model-unavailable Retry confirmation."""

    def __init__(
        self,
        max_attempts: int = 3,
        stable_seconds: float = 1.0,
        backoff_seconds: tuple[float, ...] = (5.0, 15.0, 30.0),
    ) -> None:
        self.max_attempts = max_attempts
        self.stable_seconds = stable_seconds
        self.backoff_seconds = backoff_seconds
        self.attempts = 0
        self._armed = True
        self._seen_sig: tuple[str, ...] | None = None
        self._first_seen: float | None = None
        self._last_sent_at: float | None = None

    def feed(self, screen: list[str], now: float) -> str | None:
        sig = _extract_retry_modal(screen)
        if sig is None:
            self._seen_sig = self._first_seen = None
            self._armed = True
            return None
        if not self._armed or self.attempts >= self.max_attempts:
            return None
        if self._last_sent_at is not None and self.backoff_seconds:
            cooldown = self.backoff_seconds[min(max(self.attempts - 1, 0), len(self.backoff_seconds) - 1)]
            if now - self._last_sent_at < cooldown:
                self._seen_sig = self._first_seen = None
                return None
        if sig != self._seen_sig or self._first_seen is None:
            self._seen_sig, self._first_seen = sig, now
            return None
        if now - self._first_seen < self.stable_seconds:
            return None
        self.attempts += 1
        self._armed = False
        self._seen_sig = self._first_seen = None
        self._last_sent_at = now
        return "\r"
