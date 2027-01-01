"""Checks made before the server starts taking requests."""
from __future__ import annotations

from . import config, db


def refuse_placeholder_password() -> None:
    """The first start makes the admin account from ADMIN_PASSWORD, so it must not be one everybody can look up.

    A server that already has accounts only gets a warning: the password is whatever its admin made it since.
    """
    if config.ADMIN_PASSWORD.strip() not in config.PLACEHOLDER_PASSWORDS:
        return
    if db.DB_PATH.is_file():
        with db.get_db() as conn:
            has_users = conn.execute("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'users'").fetchone()
            row = conn.execute("SELECT password_hash FROM users WHERE id = 'usr-admin-1'").fetchone() if has_users else None
            anyone = conn.execute("SELECT 1 FROM users LIMIT 1").fetchone() if has_users else None
        if anyone:
            if row and config.ADMIN_PASSWORD and db.verify_secret(config.ADMIN_PASSWORD, row["password_hash"]):
                print("[warn] The admin still signs in with the example password. Change it in Settings now.")
            return
    raise SystemExit("[error] Set ADMIN_PASSWORD to a password of your own before the first start.")
