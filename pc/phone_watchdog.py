"""Observe Telegram backlog without consuming updates; persist one alert attempt per outage."""
import json
from pathlib import Path

MESSAGE = 'Телефон не забирает сообщения. Открой Android Agent → Главная → «Запустить».'


def save(record: Path, value: dict):
    temporary = record.with_suffix(".tmp")
    temporary.write_text(json.dumps(value), encoding="utf-8")
    temporary.replace(record)


def tick(state: Path, tele, api=None):
    from tunnel_publish import credentials, telegram_api
    record = state / "phone-watchdog.json"
    previous = {}
    try:
        if record.exists():
            try:
                previous = json.loads(record.read_text(encoding="utf-8"))
            except ValueError:
                pass
            if not isinstance(previous, dict):
                previous = {}  # a damaged record must not disable the check for good
        # Deliberately ignore AA_TELEGRAM_SETTINGS: only this agent's bot is allowed.
        creds = credentials(state / "telegram.json")
        if api is None:
            api = lambda method, payload: telegram_api(method, payload, creds=lambda: creds)
        response = api("getWebhookInfo", {})
        if response.get("ok") is not True:
            raise ValueError("webhook check rejected")
        count = response["result"]["pending_update_count"]
        if type(count) is not int or count < 0:
            raise ValueError("invalid pending count")
        marker = state / "phone-contact"
        contact = marker.stat().st_mtime_ns if marker.exists() else 0
        alert = count > 0 and previous.get("pending", False) and previous.get("contact") == contact and not previous.get("alerted", False)
        current = {"pending": count > 0, "contact": contact,
                   "alerted": count > 0 and (previous.get("alerted", False) or alert)}
        # Persist before send: an uncertain HTTP result must not send a duplicate alert.
        save(record, current)
        if alert:
            tele.emit("phone_not_polling", n={"pending_update_count": count})
            sent = api("sendMessage", {"chat_id": creds[1], "text": MESSAGE})
            if sent.get("ok") is not True:
                raise ValueError("alert rejected")
    except Exception as error:
        tele.emit("phone_poll_check", ok=False, err_class=type(error).__name__)
        # A failed observation breaks the consecutive-tick condition, but never rearms an alert.
        try:
            previous["pending"] = False
            if record.exists():
                current = json.loads(record.read_text(encoding="utf-8"))
                previous["alerted"] = current.get("alerted", False)
            save(record, previous)
        except (OSError, ValueError, TypeError):
            pass
