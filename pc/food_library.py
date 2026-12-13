"""Library of reusable foods (store products, batch-cooked dishes) with exact nutrition, in the brain working directory.

The model sees the whole library every turn and decides what to save or reuse; this module only validates, stores and
finds. An entry becomes its own custom diary card (separate from the merged meal card) whenever it is eaten.
"""
from __future__ import annotations

from contextlib import contextmanager
from datetime import datetime, timezone, timedelta
from decimal import Decimal, InvalidOperation
import json
from pathlib import Path
import re
import sqlite3
import threading

MAX_ENTRIES = 200
LOOKUP_DAYS = 90
FIELDS = ("basis_grams", "calories", "protein", "fat", "carbs")


def normalize(text):
    """Lowercase, letters and digits only, single spaces: '✅ Записать!' -> 'записать'."""
    return " ".join("".join(c if c.isalnum() else " " for c in str(text).lower()).split())


def normalize_lookup(text):
    """Remove parenthesized quantities without losing preparation, brand or fat percentage."""
    text = re.sub(r"\(\s*\d+(?:[.,]\d+)?\s*(?:шт\.?|штук[аи]?|г|гр\.?|кг|мл|g|kg|ml|pcs?)\s*\)", " ", str(text), flags=re.I)
    return " ".join(text.casefold().split())


def _number(value, low, high):
    try:
        number = Decimal(str(value))
    except (InvalidOperation, ValueError):
        raise ValueError("bad number") from None
    if not number.is_finite() or not low <= number <= high:
        raise ValueError("bad number")
    return number


def clean_entry(entry):
    """Validated copy of an entry; ValueError (Russian message) when invalid. Nutrition is per basis_grams."""
    if not isinstance(entry, dict):
        raise ValueError("Некорректная запись библиотеки.")
    name = entry.get("name")
    if not isinstance(name, str) or not 2 <= len(name.strip()) <= 150 or not normalize(name):
        raise ValueError("Название в библиотеке: от 2 до 150 символов.")
    aliases = entry.get("aliases") or []
    if not isinstance(aliases, list) or len(aliases) > 5 or any(not isinstance(a, str) or not 2 <= len(a.strip()) <= 150 for a in aliases):
        raise ValueError("Не больше 5 синонимов по 2-150 символов.")
    nutrition = entry.get("nutrition")
    try:
        values = {key: _number(nutrition[key], Decimal(0), Decimal(10000)) for key in FIELDS}
        if not 0 < values["basis_grams"] <= 5000:
            raise ValueError("bad basis")
    except (KeyError, TypeError, ValueError):
        raise ValueError("Нет корректных КБЖУ для библиотеки.") from None
    if "fiber" in nutrition:
        try:
            if not isinstance(nutrition["fiber"], str) or not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", nutrition["fiber"]):
                raise ValueError("bad fiber")
            _number(nutrition["fiber"], Decimal(0), values["basis_grams"])
        except ValueError:
            raise ValueError("Некорректная клетчатка для библиотеки.") from None
    out = {"name": name.strip(), "aliases": [a.strip() for a in aliases if normalize(a) != normalize(name)],
           "nutrition": {key: str(nutrition[key]) for key in FIELDS}}
    if "fiber" in nutrition:
        out["nutrition"]["fiber"] = nutrition["fiber"]
    if entry.get("fiber_estimated") is not None:
        if not isinstance(entry["fiber_estimated"], bool):
            raise ValueError("Некорректная отметка оценки клетчатки.")
        out["fiber_estimated"] = entry["fiber_estimated"]
    if entry.get("default_grams") not in (None, ""):
        try:
            _number(entry["default_grams"], Decimal("0.01"), Decimal(5000))
            out["default_grams"] = str(entry["default_grams"])
        except ValueError:
            raise ValueError("Вес по умолчанию: от 0 до 5000 г.") from None
    note = entry.get("note")
    if note:
        if not isinstance(note, str):
            raise ValueError("Заметка должна быть текстом.")
        out["note"] = note.strip()[:300]
    return out


class FoodLibrary:
    def __init__(self, path):
        self.path = Path(path)
        self.lock = threading.RLock()
        with self.connection() as db:
            db.execute("CREATE TABLE IF NOT EXISTS foods (key TEXT PRIMARY KEY, entry TEXT NOT NULL, updated TEXT NOT NULL)")
            db.execute("CREATE TABLE IF NOT EXISTS lookups (key TEXT PRIMARY KEY, entry TEXT NOT NULL, updated TEXT NOT NULL)")

    def lookup(self, name):
        """Read fresh lookup facts, independently of explicitly saved reusable foods."""
        key = normalize_lookup(name)
        today = datetime.now(timezone.utc).date()
        with self.lock, self.connection() as db:
            db.execute("DELETE FROM lookups WHERE updated <= ? OR updated > ?",
                       ((today - timedelta(days=LOOKUP_DAYS)).isoformat(), today.isoformat()))
            row = db.execute("SELECT entry FROM lookups WHERE key=?", (key,)).fetchone()
        return json.loads(row[0]) if row else None

    def cache_lookup(self, name, facts):
        """Cache only validated source facts, scaled to 100 g, never carried model fiber."""
        from nutrition import exact_facts
        clean = exact_facts({"found": True, "exact_match": facts.get("source") == "web",
                             "food_type": "generic" if facts.get("source") == "table" else "branded",
                             "source_type": facts.get("source"), "source_url": facts.get("source_url"),
                             **facts["nutrition"]})
        if clean is None:
            raise ValueError("invalid_lookup")
        n = clean["nutrition"]
        factor = Decimal(100) / Decimal(n["basis_grams"])
        clean["nutrition"] = {k: format(Decimal(v) * factor, "f") for k, v in n.items() if k != "basis_grams"}
        clean["nutrition"]["basis_grams"] = "100"
        key = normalize_lookup(name)
        today = datetime.now(timezone.utc).date().isoformat()
        with self.lock, self.connection() as db:
            db.execute("INSERT OR REPLACE INTO lookups VALUES (?,?,?)",
                       (key, json.dumps({**clean, "name": key, "date": today}, ensure_ascii=False), today))
            db.execute("DELETE FROM lookups WHERE key IN (SELECT key FROM lookups ORDER BY updated DESC, rowid DESC LIMIT -1 OFFSET ?)", (MAX_ENTRIES,))

    @contextmanager
    def connection(self):
        db = sqlite3.connect(self.path, timeout=10)
        try:
            with db:
                yield db
        finally:
            db.close()

    def all(self):
        with self.connection() as db:
            rows = db.execute("SELECT entry, updated FROM foods ORDER BY key").fetchall()
        return [{**json.loads(entry), "updated": updated} for entry, updated in rows]

    def find(self, name):
        """Entry whose normalized name equals the normalized query, else one whose alias does; None when absent."""
        wanted = normalize(name)
        if not wanted:
            return None
        entries = self.all()
        for entry in entries:
            if normalize(entry["name"]) == wanted:
                return entry
        for entry in entries:
            if any(normalize(alias) == wanted for alias in entry.get("aliases", [])):
                return entry
        return None

    def save(self, entry):
        """Upsert by normalized name; returns (stored entry, created)."""
        clean = clean_entry(entry)
        key = normalize(clean["name"])
        with self.lock, self.connection() as db:
            exists = db.execute("SELECT 1 FROM foods WHERE key=?", (key,)).fetchone() is not None
            if not exists and db.execute("SELECT count(*) FROM foods").fetchone()[0] >= MAX_ENTRIES:
                raise ValueError(f"В библиотеке уже {MAX_ENTRIES} позиций. Удали ненужные.")
            updated = datetime.now(timezone.utc).strftime("%Y-%m-%d")
            db.execute("INSERT OR REPLACE INTO foods (key, entry, updated) VALUES (?,?,?)",
                       (key, json.dumps(clean, ensure_ascii=False), updated))
        return {**clean, "updated": updated}, not exists

    def delete(self, name):
        """Delete the entry found by name or alias; True when something was removed."""
        with self.lock:
            entry = self.find(name)
            if not entry:
                return False
            with self.connection() as db:
                db.execute("DELETE FROM foods WHERE key=?", (normalize(entry["name"]),))
            return True


def library_lines(entries):
    """Compact prompt lines: name (aliases) | nutrition per basis | default grams | note."""
    lines = []
    for entry in entries:
        n = entry["nutrition"]
        names = entry["name"] + (" (" + ", ".join(entry["aliases"]) + ")" if entry.get("aliases") else "")
        lines.append(f"- {names} | на {n['basis_grams']} г: {n['calories']} ккал, Б {n['protein']} / Ж {n['fat']} / У {n['carbs']}"
                     + (f" / Кл {'≈' if entry.get('fiber_estimated') else ''}{n['fiber']}" if 'fiber' in n else "")
                     + f" | вес по умолчанию: {entry.get('default_grams') or '-'} | {entry.get('note') or '-'}")
    return lines
