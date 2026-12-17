"""Durable job receipts and fixed emulator execution, with no uncertain write replay."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from decimal import Decimal, InvalidOperation
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import subprocess
import threading
import time
import uuid

import agent_evidence

from barcodes import lookup


SOURCES = {"user", "label", "estimate", "barcode", "existing", "saved", "web", "table", "library"}


def validate_replace(value, plan):
    try:
        if not isinstance(value, dict) or set(value) != {"name", "grams", "kcal", "meal", "date", "job"}:
            raise ValueError()
        if not isinstance(value["name"], str) or not 1 <= len(value["name"]) <= 150 or any(ord(c) < 32 for c in value["name"]):
            raise ValueError()
        if value["meal"] != plan["meal"] or value["date"] != plan["date"] or not re.fullmatch(r"[a-f0-9]{32,64}", value["job"]):
            raise ValueError()
        for key, limit in (("grams", 5000), ("kcal", 10000)):
            if not isinstance(value[key], str) or not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", value[key]) or len(value[key]) > 20:
                raise ValueError()
            number = Decimal(value[key])
            if not 0 <= number <= limit or (key == "grams" and number == 0):
                raise ValueError()
    except (KeyError, TypeError, InvalidOperation, ValueError):
        raise ValueError("Некорректная заменяемая запись.") from None


def replacement_notice(value, deleted=False):
    if deleted:
        return f"Новая запись добавлена и проверена. Старую запись удалил и сверил по дневнику: {value['name']}."
    meal = {"breakfast": "завтрак", "lunch": "обед", "dinner": "ужин", "other": "перекус"}[value["meal"]]
    return (f"Новая запись добавлена и проверена. Старую удали: {value['name']}, "
            f"{value['grams']} г, {value['kcal']} ккал ({meal})")


def validate_plan(plan):
    if "dish_name" in plan and (not isinstance(plan["dish_name"], str) or not 2 <= len(plan["dish_name"].strip()) <= 150
                                or any(ord(c) < 32 for c in plan["dish_name"])):
        raise ValueError("Некорректное название блюда.")
    if "replaces" in plan and type(plan["replaces"]) is not bool:
        raise ValueError("Некорректное исправление.")
    if "replace" in plan:
        validate_replace(plan["replace"], plan)
    if plan.get("question"):
        raise ValueError(str(plan["question"])[:500])
    if plan.get("meal") not in {"breakfast", "lunch", "dinner", "other"}:
        raise ValueError("Не определён приём пищи. Ничего не записано.")
    items = plan.get("items")
    if not isinstance(items, list) or not 1 <= len(items) <= 10:
        raise ValueError("Еду не удалось определить. Ничего не записано.")
    for item in items:
        if item.get("barcode"):
            item.update(lookup(item["barcode"]))
        if not isinstance(item.get("query"), str) or not 2 <= len(item["query"].strip()) <= 150:
            raise ValueError("Не определено название еды. Ничего не записано.")
        try:
            if item.get("source") is not None and item["source"] not in SOURCES:
                raise ValueError()
            if not isinstance(item.get("separate", False), bool):
                raise ValueError()
            queries = item.get('search_queries', [])
            if not isinstance(queries, list) or len(queries) > 5 or any(not isinstance(q, str) or not 2 <= len(q) <= 150 for q in queries):
                raise ValueError()
            if item.get("source") in {"existing", "saved"}:
                if item.get("barcode") or item.get("nutrition"):
                    raise ValueError()
                if item.get('grams'):
                    grams = Decimal(item['grams'])
                    if not grams.is_finite() or not 0 < grams <= 5000:
                        raise ValueError()
                else:
                    count = Decimal(item.get('count', '1'))
                    if not count.is_finite() or not 0 < count <= 100 or item.get('unit', 'servings') not in {'pieces', 'servings'}:
                        raise ValueError()
                continue
            grams = Decimal(item["grams"])
            n = item["nutrition"]
            values = {key: Decimal(n[key]) for key in ("basis_grams", "calories", "protein", "fat", "carbs")}
            if not grams.is_finite() or not 0 < grams <= 5000 or not 0 < values["basis_grams"] <= 5000:
                raise ValueError()
            if "fiber" in n:
                fiber = Decimal(n["fiber"]) if isinstance(n["fiber"], str) and re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", n["fiber"]) else None
                if fiber is None or not fiber.is_finite() or not 0 <= fiber <= values["basis_grams"]:
                    raise ValueError()
            if "fiber_estimated" in item and not isinstance(item["fiber_estimated"], bool):
                raise ValueError()
            if any(not x.is_finite() or not 0 <= x <= 10000 for x in values.values()):
                raise ValueError()
        except (KeyError, TypeError, InvalidOperation, ValueError):
            raise ValueError("Нет корректных КБЖУ и веса своей еды. Ничего не записано.") from None
    return plan


class Emulator:
    def __init__(self, tools, serial="emulator-5556", workspace=None):
        self.workspace = workspace
        self.adb = Path(tools) / "sdk/platform-tools/adb.exe"
        self.serial = serial

    def run(self, *args, data=None, timeout=30):
        result = subprocess.run([str(self.adb), "-s", self.serial, *args], input=data,
            capture_output=True, timeout=timeout, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if result.returncode:
            raise RuntimeError("Не удалось связаться с эмулятором FatSecret.")
        return result.stdout

    def log(self, plan):
        if self.run("shell", "getprop", "ro.kernel.qemu").strip() != b"1":
            raise ValueError("Исполнитель настроен только на эмулятор.")
        execution_id = plan.setdefault("_execution_id", uuid.uuid4().hex)
        self.run("shell", "run-as", "com.oleg.androidagent", "sh", "-c", "'mkdir -p files && cat > files/custom-request.json'",
                 data=json.dumps(plan, ensure_ascii=False).encode())
        self.instrument("custom-meal")
        output = self.run("exec-out", "run-as", "com.oleg.androidagent", "cat", "files/custom-result.json")
        try:
            result = json.loads(output)
        except ValueError:
            raise RuntimeError("Исполнитель не вернул подтверждение. Проверь дневник; повторять запрос автоматически нельзя.") from None
        evidence = result.pop("evidence", None)
        if evidence and self.workspace is not None:
            try:
                agent_evidence.save(evidence, self.workspace)
            except (ValueError, TypeError, OSError):
                pass  # Diagnostics never change a diary outcome.
        if result.get("execution_id") != execution_id:
            raise RuntimeError("Нельзя подтвердить результат текущего запроса. Проверь дневник; повтор запрещён.")
        if result.get("status") == "uncertain" and result.get("can_reconcile"):
            self.instrument("custom-reconcile")
            checked = json.loads(self.run("exec-out", "run-as", "com.oleg.androidagent", "cat", "files/custom-result.json"))
            if checked.get("execution_id") == execution_id and checked.get("status") == "complete":
                return checked
        return result

    def instrument(self, phase):
        if phase not in {"custom-meal", "custom-reconcile", "custom-dry-run", "owner-search", "existing-preview", "portion-dry-run", "diary-sections", "diary-collapsed-regression", "diary-detail-setup", "diary-list-restore", "diary-expand-first", "diary-scan-repro", "diary-summary-metadata", "custom-cancel-dry-run", "phone-direct-dry-run", "phone-deferred-dry-run"}:
            raise ValueError("Unsupported fixed executor phase")
        current = self.run("shell", "settings", "get", "secure", "enabled_accessibility_services").decode().strip()
        others = [s for s in current.split(":") if s and s != "null" and not s.startswith("com.oleg.androidagent/")]
        component = "com.oleg.androidagent/.FatAccessibilityService"
        process = subprocess.Popen([str(self.adb), "-s", self.serial, "shell", "am", "instrument", "-r", "-w", "-e", "phase", phase,
            "com.oleg.androidagent.test/com.oleg.androidagent.DeviceSmoke"], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            time.sleep(2)
            self.run("shell", "settings", "put", "secure", "enabled_accessibility_services", ":".join(others) or "null")
            time.sleep(.4)
            self.run("shell", "settings", "put", "secure", "enabled_accessibility_services", ":".join(others + [component]))
            self.run("shell", "settings", "put", "secure", "accessibility_enabled", "1")
            stdout, _ = process.communicate(timeout=420)
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=10)
        return stdout


class MealJobs:
    def __init__(self, path, processor):
        self.path = Path(path)
        self.processor = processor
        self.lock = threading.Lock()
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="custom-meal")
        with self.connection() as db:
            db.execute("CREATE TABLE IF NOT EXISTS jobs (id TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, state TEXT NOT NULL, result TEXT NOT NULL)")
            db.execute("CREATE TABLE IF NOT EXISTS phone_claims (job_id TEXT PRIMARY KEY, token TEXT NOT NULL)")
            db.execute("UPDATE jobs SET state='uncertain', result=? WHERE state IN ('queued','running')",
                       (json.dumps({"message": "ПК перезапустился во время обработки. Проверь дневник; автоматического повтора не будет."}),))
            for key, raw in db.execute("SELECT id,result FROM jobs WHERE state='executing' AND id NOT IN (SELECT job_id FROM phone_claims)").fetchall():
                result = json.loads(raw)
                result['message'] = 'Связь с исполнением на телефоне прервалась. Проверь дневник; автоматического повтора нет.'
                db.execute("UPDATE jobs SET state='uncertain',result=? WHERE id=?", (json.dumps(result, ensure_ascii=False), key))

    @contextmanager
    def connection(self):
        db = sqlite3.connect(self.path, timeout=10)
        try:
            with db:
                yield db
        finally:
            db.close()

    def get(self, key):
        with self.connection() as db:
            row = db.execute("SELECT state,result FROM jobs WHERE id=?", (key,)).fetchone()
        if row is None:
            return None
        result = {**json.loads(row[1]), "status": row[0]}
        if row[0] == "failed" and not result.get("reply"):
            result["message"] = "Последний запрос завершился ошибкой.\n" + result.get("message", "Запись не выполнена.")
        return result

    def claim_phone(self, key, token=None):
        if token is not None and (not isinstance(token, str) or not re.fullmatch(r'[a-f0-9-]{36}', token)):
            raise ValueError('invalid_claim_token')
        with self.lock, self.connection() as db:
            row = db.execute('SELECT state,result,(SELECT token FROM phone_claims WHERE job_id=jobs.id) FROM jobs WHERE id=?', (key,)).fetchone()
            if row is None:
                raise ValueError('unknown_job')
            data = json.loads(row[1])
            if data.get('target') != 'phone':
                raise ValueError('wrong_executor')
            if row[0] == 'executing' and token is not None and row[2] == token:
                return {'status': 'claimed'}
            if row[0] != 'prepared':
                return {'status': 'already_started', 'message': 'Этот запрос уже начинал выполняться. Автоматический повтор запрещён.'}
            result = {'target': 'phone', 'message': 'Запись выполняется на телефоне.'}
            if data.get('plan', {}).get('replace'):
                result['replace'] = data['plan']['replace']
            if token is not None:
                db.execute('INSERT INTO phone_claims (job_id,token) VALUES (?,?)', (key, token))
            db.execute("UPDATE jobs SET state='executing',result=? WHERE id=?", (json.dumps(result, ensure_ascii=False), key))
        return {'status': 'claimed'}

    def finish_phone(self, key, result):
        if not isinstance(result, dict) or result.get('status') not in {'complete', 'failed', 'uncertain'}:
            raise ValueError('invalid_receipt')
        if set(result) - {'status', 'receipts', 'message', 'notes', 'sources', 'stage', 'ui_state', 'phone_pending', 'attempt', 'replace_deleted'}:
            raise ValueError('invalid_receipt')
        if type(result.get('attempt', 0)) is not int or not 0 <= result.get('attempt', 0) <= 10000:
            raise ValueError('invalid_receipt')
        if type(result.get('phone_pending', False)) is not bool:
            raise ValueError('invalid_receipt')
        if result.get('phone_pending') and (result['status'] not in {'failed', 'uncertain'} or (result.get('stage') not in {'before_commit', 'open_screen'} and not (result['status'] == 'uncertain' and result.get('stage') == 'after_commit'))):
            raise ValueError('invalid_receipt')
        if 'replace_deleted' in result and type(result['replace_deleted']) is not bool:
            raise ValueError('invalid_receipt')
        receipts = result.get('receipts', [])
        if not isinstance(receipts, list) or len(receipts) > 10:
            raise ValueError('invalid_receipt')
        for row in receipts:
            if not isinstance(row, dict) or not isinstance(row.get('preview'), str) or not 1 <= len(row['preview']) <= 3000:
                raise ValueError('invalid_receipt')
        if result['status'] == 'complete' and not receipts:
            raise ValueError('empty_receipt')
        data = {**result, 'target': 'phone'}
        with self.lock, self.connection() as db:
            old = db.execute('SELECT state,result FROM jobs WHERE id=?', (key,)).fetchone()
            if old is None or json.loads(old[1]).get('target') != 'phone':
                raise ValueError('wrong_executor')
            previous = json.loads(old[1])
            if previous.get('replace'):
                data['replace'] = previous['replace']
                if result['status'] == 'complete':
                    notice = replacement_notice(previous['replace'], result.get('replace_deleted') is True)
                    if notice not in data.get('notes', ''):
                        data['notes'] = (notice + "\n" + data.get('notes', '')).strip()
            # A later phone attempt continues only its unwritten remainder under the original claim.
            if 'attempt' in previous and result.get('attempt', 0) < previous['attempt']:
                return {'status': 'accepted'}
            continuing = (previous.get('phone_pending') and result.get('attempt', 0) > previous.get('attempt', 0))
            if continuing and receipts[:len(previous.get('receipts', []))] != previous.get('receipts', []):
                raise ValueError('receipt_conflict')
            if old[0] not in {'executing', 'uncertain'} and not continuing:
                if json.loads(old[1]) == data:
                    return {'status': 'accepted'}
                raise ValueError('receipt_conflict')
            db.execute('UPDATE jobs SET state=?,result=? WHERE id=?', (result['status'], json.dumps(data, ensure_ascii=False), key))
        return {'status': 'accepted'}

    def submit(self, key, payload):
        if not isinstance(key, str) or not re.fullmatch(r"[a-f0-9]{32,64}", key):
            raise ValueError("invalid_request_id")
        fingerprint = hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
        with self.lock, self.connection() as db:
            old = db.execute("SELECT fingerprint FROM jobs WHERE id=?", (key,)).fetchone()
            if old:
                if old[0] != fingerprint:
                    raise ValueError("request_id_conflict")
                return self.get(key)
            if db.execute("SELECT count(*) FROM jobs WHERE state IN ('queued','running')").fetchone()[0] >= 8:
                raise ValueError("queue_full")
            db.execute("INSERT INTO jobs VALUES (?,?,?,?)", (key, fingerprint, "queued", "{}"))
        self.pool.submit(self.work, key, payload)
        return {"status": "queued"}

    def work(self, key, payload):
        with self.connection() as db:
            db.execute("UPDATE jobs SET state='running' WHERE id=?", (key,))
        try:
            result = self.processor({**payload, "_execution_id": key})
            state = result.get("status", "complete")
            if state not in {"complete", "failed", "uncertain", "prepared"}:
                raise RuntimeError("Неизвестное состояние записи. Проверь дневник.")
        except ValueError as error:
            state, result = "failed", {"message": str(error)[:700]}
        except Exception as error:
            # The executor may already have clicked Save. Never infer that retry is safe.
            state, result = "uncertain", {"message": str(error)[:700] or "Проверь дневник. Автоматического повтора нет."}
        with self.connection() as db:
            db.execute("UPDATE jobs SET state=?,result=? WHERE id=?", (state, json.dumps(result, ensure_ascii=False), key))

    def close(self):
        self.pool.shutdown(wait=True)
