"""
notifier.py – Zero-dependency phone push notifications via ntfy.sh or Discord webhooks.
"""

import json
import ssl
import urllib.request
from datetime import datetime

import config


def _ascii_header(text: str) -> str:
    """Keep HTTP header values strictly ASCII/latin-1 safe."""
    cleaned = "".join(ch if 32 <= ord(ch) <= 126 else "" for ch in str(text or ""))
    return " ".join(cleaned.split()).strip() or "SnapStreak"


def send_phone_notification(
    title: str,
    message: str,
    success: bool = True,
    target: str | None = None,
) -> dict:
    """
    Send a push notification to the user's phone via ntfy.sh topic/URL or Discord webhook.
    Never raises — always returns a structured result dict.
    """
    try:
        cfg = config.load()
        if target is None:
            if not cfg.get("notify_enabled", True):
                return {"ok": False, "skipped": True, "reason": "notifications disabled"}
            resolved = str(cfg.get("notify_target") or "").strip()
        else:
            resolved = str(target).strip()

        if not resolved:
            return {"ok": False, "skipped": True, "reason": "no notify_target configured"}

        ctx = ssl.create_default_context()

        # Discord webhook support
        if resolved.startswith("https://discord.com/api/webhooks/") or resolved.startswith(
            "https://discordapp.com/api/webhooks/"
        ):
            payload = json.dumps({"content": f"**{title}**\n{message}"}).encode("utf-8")
            req = urllib.request.Request(
                resolved,
                data=payload,
                method="POST",
                headers={
                    "Content-Type": "application/json",
                    "User-Agent": "SnapStreak/5.4.0",
                },
            )
            with urllib.request.urlopen(req, timeout=10, context=ctx) as resp:
                return {"ok": 200 <= resp.status < 300, "status": resp.status, "channel": "discord"}

        # Default: ntfy.sh topic name or custom ntfy URL
        if resolved.startswith("http://") or resolved.startswith("https://"):
            url = resolved
        else:
            url = f"https://ntfy.sh/{resolved.lstrip('/')}"

        req = urllib.request.Request(
            url,
            data=str(message or "").encode("utf-8"),
            method="POST",
            headers={
                "Title": _ascii_header(title),
                "Priority": "default" if success else "high",
                "Tags": "fire,white_check_mark" if success else "warning,x",
                "User-Agent": "SnapStreak/5.4.0",
            },
        )
        with urllib.request.urlopen(req, timeout=10, context=ctx) as resp:
            return {"ok": 200 <= resp.status < 300, "status": resp.status, "channel": "ntfy", "url": url}
    except Exception as ex:
        return {"ok": False, "error": str(ex)}


def notify_streak_result(
    results: dict | None,
    friends: list[str] | None = None,
    streak_mode: str = "ai_steps",
    trigger: str = "scheduled",
) -> dict:
    """Inspect a streak execution result dict and push a summary to the user's phone."""
    ts = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    friends_list = friends or []
    targets_label = ", ".join(friends_list) if friends_list else "configured targets"

    if not isinstance(results, dict) or not results:
        failed = True
        detail = "Empty result returned by automation."
    elif "error" in results:
        failed = True
        detail = str(results["error"])
    else:
        bad = [
            f"{k}: {v}"
            for k, v in results.items()
            if isinstance(v, str) and (v.startswith("error:") or v == "stopped")
        ]
        failed = len(bad) > 0
        detail = "; ".join(bad) if bad else ", ".join(f"{k}: {v}" for k, v in results.items())

    if failed:
        title = "SnapStreak Failed"
        body = (
            f"Streak run FAILED ({trigger}, mode={streak_mode})\n"
            f"Targets: {targets_label}\n"
            f"Reason: {detail}\n"
            f"Time: {ts}"
        )
    else:
        title = "SnapStreak Succeeded"
        body = (
            f"Streak run SUCCEEDED ({trigger}, mode={streak_mode})\n"
            f"Sent to: {targets_label}\n"
            f"Result: {detail}\n"
            f"Time: {ts}"
        )

    return send_phone_notification(title=title, message=body, success=not failed)
