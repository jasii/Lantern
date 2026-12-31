from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends
from pydantic import BaseModel

from .auth import require_admin
from .db import downloads_allowed, get_db, get_setting, log_activity, set_setting

router = APIRouter(prefix="/api/admin/settings", tags=["settings"])


class SettingsBody(BaseModel):
    """Only the ones sent change."""

    allowDownloads: bool | None = None
    recapEnabled: bool | None = None
    recapEveryone: bool | None = None


KEYS = {"allowDownloads": "allow_downloads", "recapEnabled": "recap_enabled", "recapEveryone": "recap_everyone"}


def _settings_out() -> dict[str, bool]:
    with get_db() as db:
        return {
            "allowDownloads": downloads_allowed(db),
            "recapEnabled": get_setting(db, "recap_enabled", "1") == "1",
            "recapEveryone": get_setting(db, "recap_everyone", "1") == "1",
        }


@router.get("")
def get_settings(admin: dict[str, Any] = Depends(require_admin)):
    return _settings_out()


@router.put("")
def put_settings(body: SettingsBody, admin: dict[str, Any] = Depends(require_admin)):
    changes = body.model_dump(exclude_none=True)
    if changes:
        with get_db() as db:
            for name, on in changes.items():
                set_setting(db, KEYS[name], "1" if on else "0")
        log_activity("settings", user_id=admin["id"], username=admin["username"], client_name="Web", details=changes)
    return _settings_out()
