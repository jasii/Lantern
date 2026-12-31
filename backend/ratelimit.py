"""In-memory limits on password and PIN guessing. Counts reset when the server restarts."""
from __future__ import annotations

import threading
import time

from fastapi import HTTPException

from .db import get_db

_lock = threading.Lock()
_attempts: dict[str, list[float]] = {}

WINDOW_SHORT = 15 * 60
WINDOW_HOUR = 60 * 60
WINDOW_DAY = 24 * 60 * 60


MAX_KEYS = 10_000


def _prune(now: float) -> None:
    """Keep the table small: drop idle keys, and if it is still too big, the least recently used ones. Hold `_lock`."""
    if len(_attempts) <= MAX_KEYS:
        return
    for key in [k for k, v in _attempts.items() if not v or now - v[-1] > WINDOW_DAY]:
        del _attempts[key]
    if len(_attempts) > MAX_KEYS:
        oldest = sorted(_attempts, key=lambda k: _attempts[k][-1] if _attempts[k] else 0.0)
        for key in oldest[: len(_attempts) - MAX_KEYS * 9 // 10]:
            del _attempts[key]


def _too_many(wait: int) -> HTTPException:
    return HTTPException(
        status_code=429,
        detail=f"Too many attempts. Try again in {wait // 60 + 1} minutes.",
        headers={"Retry-After": str(wait)},
    )


def _take(limits: list[tuple[str, int, int]]) -> float:
    """Count one attempt against every (key, max, window) limit, or raise 429 if any is full."""
    now = time.time()
    with _lock:
        _prune(now)
        for key, maximum, window in limits:
            recent = [t for t in _attempts.get(key, []) if now - t < window]
            _attempts[key] = recent
            if len(recent) >= maximum:
                wait = int(window - (now - recent[-maximum])) + 1
                raise _too_many(wait)
        for key, _, _ in limits:
            _attempts[key].append(now)
    return now


def _forgive(key: str, stamp: float) -> None:
    with _lock:
        if stamp in _attempts.get(key, []):
            _attempts[key].remove(stamp)


def _signed_in_before(ip: str, username: str) -> bool:
    with get_db() as db:
        return db.execute(
            "SELECT 1 FROM activity_logs WHERE event_type = 'login_success' AND ip_address = ? AND username = ? COLLATE NOCASE AND timestamp > ?",
            (ip, username, time.time() - 30 * WINDOW_DAY),
        ).fetchone() is not None


def login_names(typed: str) -> list[str]:
    """The names a sign-in counts against: the typed text, and the part before the last "@" (so "Emma@Smith" and
    "Emma" share their tries and the family part gives no fresh ones). Lower case, as the limits ignore case."""
    full = typed.strip()
    names = [full.lower()[:64]]
    if "@" in full:
        before = full[: full.rindex("@")].strip().lower()[:64]
        if before and before not in names:
            names.append(before)
    return names


def _accounts_named(names: list[str]) -> int:
    """How many accounts (of any family, active or not) go by any of these names, ignoring case."""
    marks = ",".join("?" for _ in names)
    with get_db() as db:
        return db.execute(f"SELECT COUNT(*) FROM users WHERE username COLLATE NOCASE IN ({marks})", names).fetchone()[0]


class LoginAttempt:
    """5 failures per address and username in 15 minutes, 30 per username in an hour.

    The username limit holds even if an attacker changes or fakes their address. An address that
    signed in to the account before skips it, so strangers' guesses can't lock the owner out.

    Several families can have someone with the same name, so the limits are keyed by the name alone (never the
    family typed with it: that would give a fresh set of tries per family). When more than one account has the
    name, a success only gives back its own attempt and a past sign-in does not lift the hourly limit; otherwise
    someone could sign in to their own account of that name to wipe their failed guesses at another family's.
    """

    def __init__(self, ip: str, username: str):
        names = login_names(username)
        self.shared = _accounts_named(names) > 1
        self.pairs = [f"login:{ip[:64]}:{n}" for n in names]
        self.names = [f"login:{n}" for n in names]
        limits = [(k, 5, WINDOW_SHORT) for k in self.pairs]
        lifted = not self.shared and _signed_in_before(ip, username.strip())
        if not lifted:
            limits += [(k, 30, WINDOW_HOUR) for k in self.names]
        self.stamp = _take(limits)

    def refund(self) -> None:
        """Give this attempt back without clearing anything else: the password was right, only the family is missing."""
        for key in self.pairs + self.names:
            _forgive(key, self.stamp)

    def succeeded(self) -> None:
        if self.shared:
            for key in self.pairs + self.names:
                _forgive(key, self.stamp)
            return
        with _lock:
            for key in self.pairs:
                _attempts.pop(key, None)
        for key in self.names:
            _forgive(key, self.stamp)


ADDRESS_FAILURES = 30


class AddressFailures:
    """Failed sign-ins from one address over all usernames: 30 in 15 minutes, then 429.

    Make one before the password is hashed (it raises when the address is over the limit), and call
    `failed()` when the sign-in did not work. Successful sign-ins neither count nor reset it, so
    trying many names from one address can't be hidden among successful ones.
    """

    def __init__(self, ip: str):
        self.key = f"login-ip:{ip[:64]}"
        now = time.time()
        with _lock:
            recent = [t for t in _attempts.get(self.key, []) if now - t < WINDOW_SHORT]
            if recent:
                _attempts[self.key] = recent
            else:
                _attempts.pop(self.key, None)
            if len(recent) >= ADDRESS_FAILURES:
                raise _too_many(int(WINDOW_SHORT - (now - recent[-ADDRESS_FAILURES])) + 1)

    def failed(self) -> None:
        now = time.time()
        with _lock:
            _prune(now)
            _attempts.setdefault(self.key, []).append(now)


class PinAttempt:
    """5 wrong PINs per user in 15 minutes, 20 in a day."""

    def __init__(self, user_id: str):
        self.short = f"pin:{user_id}"
        self.day = f"pin-day:{user_id}"
        self.stamp = _take([(self.short, 5, WINDOW_SHORT), (self.day, 20, WINDOW_DAY)])

    def succeeded(self) -> None:
        with _lock:
            _attempts.pop(self.short, None)
        _forgive(self.day, self.stamp)


class ScopedPinAttempt:
    """PIN guesses counted per profile, per home device and per household, whichever are given.

    Per profile: 5 wrong in 15 minutes, 20 a day. Per device: 10 in 15 minutes, 60 a day. Per household:
    15 in 15 minutes, 60 a day, so cycling through a household's profiles doesn't add attempts.
    A right PIN gives its attempt back and clears the profile's short count.
    """

    def __init__(self, user_id: str | None = None, device_id: str | None = None, household_id: str | None = None):
        limits: list[tuple[str, int, int]] = []
        self.short = f"pin:{user_id}" if user_id else None
        self.others: list[str] = []
        if user_id:
            limits += [(self.short, 5, WINDOW_SHORT), (f"pin-day:{user_id}", 20, WINDOW_DAY)]
            self.others.append(f"pin-day:{user_id}")
        if device_id:
            limits += [(f"pin-device:{device_id}", 10, WINDOW_SHORT), (f"pin-device-day:{device_id}", 60, WINDOW_DAY)]
            self.others += [f"pin-device:{device_id}", f"pin-device-day:{device_id}"]
        if household_id:
            limits += [(f"pin-household:{household_id}", 15, WINDOW_SHORT), (f"pin-household-day:{household_id}", 60, WINDOW_DAY)]
            self.others += [f"pin-household:{household_id}", f"pin-household-day:{household_id}"]
        self.stamp = _take(limits)

    def succeeded(self) -> None:
        if self.short:
            with _lock:
                _attempts.pop(self.short, None)
        for key in self.others:
            _forgive(key, self.stamp)


class InviteAttempt:
    """10 failed invite link tries per address in 15 minutes, 100 in a day.

    A link that works gives its attempt back, so only wrong or used links count.
    """

    def __init__(self, ip: str):
        self.short = f"invite:{ip[:64]}"
        self.day = f"invite-day:{ip[:64]}"
        self.stamp = _take([(self.short, 10, WINDOW_SHORT), (self.day, 100, WINDOW_DAY)])

    def succeeded(self) -> None:
        _forgive(self.short, self.stamp)
        _forgive(self.day, self.stamp)


CAST_GUESSES = 300


class CastTokenGuesses:
    """Cast links that match no session, per address: 300 in 15 minutes, then 429 for further unknown links.

    A link that does match a session (even one that has expired or ended) is never counted and never refused here,
    so a household's speakers behind one address can't be locked out by someone else guessing.
    """

    def __init__(self, ip: str):
        self.key = f"cast-token:{ip[:64]}"

    def check(self) -> None:
        now = time.time()
        with _lock:
            recent = [t for t in _attempts.get(self.key, []) if now - t < WINDOW_SHORT]
            if recent:
                _attempts[self.key] = recent
            else:
                _attempts.pop(self.key, None)
            if len(recent) >= CAST_GUESSES:
                raise _too_many(int(WINDOW_SHORT - (now - recent[-CAST_GUESSES])) + 1)

    def failed(self) -> None:
        now = time.time()
        with _lock:
            _prune(now)
            _attempts.setdefault(self.key, []).append(now)
