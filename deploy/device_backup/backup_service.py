"""Private TeaTiers backup endpoint. Run behind the TLS allowlist on loopback only."""
import argparse
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import sqlite3
import tempfile
import time
import zipfile
import zlib
from contextlib import closing
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

MIB = 1024 * 1024
LIMIT = 200 * MIB
BASE = "/api/v1/backups/"
CODE_SECONDS = 600


def digest(value):
    return hashlib.sha256(value.encode("ascii")).hexdigest()


# Required fields shared by Android v2 and v3. Optional nullable fields may be absent.
REQUIRED = {
    "boards": ("id name", "position"),
    "tiers": ("id boardId label", "position"),
    "catalogRefs": ("type", "id"),
    "teas": ("id type", ""),
    "placements": ("id boardId teaId", "position"),
    "flavors": ("teaId dimension", "position intensity"),
    "purchases": ("id teaId kind value", "position"),
    "photos": ("id teaId source", "position"),
}


def check_journal(data, teas):
    version = data.get("formatVersion")
    if type(version) is not int or version not in (2, 3):
        raise ValueError()
    entries = data.get("tastings", [] if version == 2 else None)
    if not isinstance(entries, list) or (version == 2 and entries):
        raise ValueError()
    seen = set()
    for entry in entries:
        if not isinstance(entry, dict):
            raise ValueError()
        for field, limit in (("id", 100), ("brewing", 400), ("note", 4000)):
            text = entry.get(field)
            if not isinstance(text, str) or len(text.encode("utf-16-le")) > limit * 2:
                raise ValueError()
        if (not entry["id"].strip() or entry["id"] in seen or
                not isinstance(entry.get("teaId"), str) or entry["teaId"] not in teas or
                type(entry.get("rating")) is not int or not 1 <= entry["rating"] <= 5 or
                type(entry.get("tastedAt")) is not int or not 0 < entry["tastedAt"] < 2**63):
            raise ValueError()
        seen.add(entry["id"])
    for row in data["teas"]:
        status, initial, left, paid = (row.get(k) for k in ("status", "initialMg", "remainingMg", "paidKopecks"))
        if version == 2 and any(v is not None for v in (status, initial, left, paid)):
            raise ValueError()
        for n in (initial, left, paid):
            if n is not None and (type(n) is not int or not 0 <= n <= 999999999):
                raise ValueError()
        if (initial == 0 or (initial is not None and left is not None and left > initial)
                or status not in (None, "WANTED", "AVAILABLE", "FINISHED")
                or (status == "WANTED" and (left is not None or paid is not None))
                or (status == "FINISHED" and left != 0) or (status == "AVAILABLE" and left == 0)):
            raise ValueError()


def check_rows(data):
    for table, (strings, numbers) in REQUIRED.items():
        rows = data.get(table)
        if not isinstance(rows, list):
            raise ValueError()
        seen = set()
        for row in rows:
            if not isinstance(row, dict) or any(not isinstance(row.get(k), str) for k in strings.split()):
                raise ValueError()
            for field in numbers.split():
                bits = 63 if field == "id" else 31
                if type(row.get(field)) is not int or not -(1 << bits) <= row[field] < (1 << bits):
                    raise ValueError()
            key = row["id"] if table != "flavors" else (row["teaId"], row["dimension"])
            if key in seen:
                raise ValueError()
            seen.add(key)
    teas = {r["id"] for r in data["teas"]}
    check_journal(data, teas)
    boards = {r["id"] for r in data["boards"]}
    for table in ("placements", "flavors", "purchases", "photos"):
        if any(r["teaId"] not in teas for r in data[table]):
            raise ValueError()
    for table in ("placements", "tiers"):
        if any(r["boardId"] not in boards for r in data[table]):
            raise ValueError()
    if len({(r["boardId"], r["teaId"]) for r in data["placements"]}) != len(data["placements"]):
        raise ValueError()


def metadata(file):
    with zipfile.ZipFile(file) as z:
        data = json.loads(z.read("backup.json"))
    stat = file.stat()
    return dict(id=file.stem, savedAt=stat.st_mtime_ns // 1000000, size=stat.st_size,
                teas=len(data["teas"]), notes=sum(bool(t.get("notes")) for t in data["teas"]),
                photos=len(data["photos"]), boards=len(data["boards"]))


def validate(file):
    with zipfile.ZipFile(file) as z:
        records = z.infolist()
        names = {r.filename for r in records}
        if not (1 <= len(records) <= 1001 and len(names) == len(records) and "backup.json" in names):
            raise ValueError()
        if sum(r.file_size for r in records) > 256 * MIB:
            raise ValueError()
        for r in records:
            if r.filename == "backup.json":
                if r.file_size > 16 * MIB:
                    raise ValueError()
            elif not re.fullmatch(r"photos/[A-Za-z0-9_-]+\.[A-Za-z0-9]{1,5}", r.filename) or not 0 < r.file_size <= 20 * MIB:
                raise ValueError()
            if r.flag_bits & 1 or r.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError()
        data = json.loads(z.read("backup.json"))
        if not isinstance(data, dict) or not data.get("teas"):
            raise ValueError()
        check_rows(data)
        expected = {"backup.json"}
        for row in data["photos"]:
            if row.get("bundledFileName"):
                expected.add("photos/" + row["bundledFileName"])
            elif not str(row.get("uri") or "").startswith("https://"):
                raise ValueError()
        if expected != names:
            raise ValueError()
        # A ZIP's timestamps and export time are not collection changes. Photo bytes are.
        data.pop("exportedAtEpochMs", None)
        data.pop("appVersion", None)
        content = hashlib.sha256(json.dumps(data, sort_keys=True, allow_nan=False).encode())
        for name in sorted(names - {"backup.json"}):
            with z.open(name) as photo:
                content.update(hashlib.file_digest(photo, "sha256").digest())
        return content.digest()


class Conflict(Exception):
    pass


class Vault:
    """An owner is assigned by the trusted local issuer, never by an HTTP client."""

    def __init__(self, path, pairing_key):
        if len(pairing_key) != 32:
            raise ValueError('Missing pairing key')
        self.key = pairing_key
        self.root = Path(path)
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        if self.root.is_symlink() or self.root.stat().st_mode & 0o077:
            raise PermissionError("Expected a private backup directory")
        self.registry = self.root / "access.sqlite"
        with closing(self.connect()) as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS consumed (
                    hash TEXT PRIMARY KEY, expires INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS devices (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL,
                    hash TEXT UNIQUE NOT NULL, created INTEGER NOT NULL
                );
            """)

    def connect(self):
        return sqlite3.connect(self.registry, timeout=10)

    def activate(self, code):
        if not re.fullmatch(r"[A-Z2-7]{32}", code):
            raise PermissionError()
        raw = base64.b32decode(code)
        issued = int.from_bytes(raw[:4], "big")
        now = int(time.time())
        expected = hmac.digest(self.key, b"TeaTiers/pair/v1:" + raw[:8], "sha256")[:12]
        if not hmac.compare_digest(expected, raw[8:]) or not issued - 30 <= now < issued + CODE_SECONDS:
            raise PermissionError()
        token = secrets.token_urlsafe(32)
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            db.execute("DELETE FROM consumed WHERE expires<=?", (now,))
            inserted = db.execute("INSERT OR IGNORE INTO consumed VALUES(?,?)",
                                  (digest(code), issued + CODE_SECONDS))
            if inserted.rowcount != 1:
                raise PermissionError()
            db.execute("INSERT INTO devices(owner,hash,created) VALUES('owner',?,?)",
                       (digest(token), now))
        return token

    def device(self, token):
        if not re.fullmatch(r"[A-Za-z0-9_-]{43}", token):
            raise PermissionError()
        with closing(self.connect()) as db:
            row = db.execute("SELECT owner,id FROM devices WHERE hash=?", (digest(token),)).fetchone()
        if row is None:
            raise PermissionError()
        return row

    def revoke(self, owner, device_id):
        with closing(self.connect()) as db, db:
            db.execute("DELETE FROM devices WHERE owner=? AND id=?", (owner, device_id))

    def versions(self, owner):
        return sorted((self.root / digest(owner)).glob("*.zip"), reverse=True)

    def save(self, token, body, length, checksum, expected):
        owner, _ = self.device(token)
        if not 0 < length <= LIMIT or not re.fullmatch("[a-f0-9]{64}", checksum):
            raise ValueError()
        folder = self.root / digest(owner)
        folder.mkdir(exist_ok=True, mode=0o700)
        if shutil.disk_usage(folder).free < length + 3 * 1024**3:
            raise OSError("Backup volume low")
        with tempfile.NamedTemporaryFile(dir=folder, delete=False) as out:
            tmp = Path(out.name)
        try:
            sha = hashlib.sha256()
            with tmp.open("wb") as out:
                while length:
                    block = body.read(min(length, MIB))
                    if not block:
                        raise ValueError()
                    sha.update(block)
                    length -= len(block)
                    out.write(block)
                out.flush()
                os.fsync(out.fileno())
            if not hmac.compare_digest(sha.hexdigest(), checksum):
                raise ValueError()
            fingerprint = validate(tmp)
            self.device(token)
            existing = self.versions(owner)
            current = existing[0] if existing else None
            if current and fingerprint == validate(current):
                with current.open("rb") as f:
                    if hashlib.file_digest(f, "sha256").hexdigest() == current.stem.split("-")[1]:
                        return current
            if expected != (current.stem if current else ""):
                raise Conflict()
            seq = int(existing[0].name.split("-")[0]) + 1 if existing else 1
            saved = folder / f"{seq:020d}-{checksum}.zip"
            tmp.replace(saved)
            fd = os.open(folder, os.O_RDONLY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
            for stale in existing[6:]:
                stale.unlink()
            return saved
        finally:
            tmp.unlink(missing_ok=True)


class Handler(BaseHTTPRequestHandler):
    # The reverse proxy handles TLS. Never log codes, tokens or client-supplied paths.
    def log_message(self, *args):
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(45)

    def respond(self, status, body=b"", sha=None, stream=None):
        self.send_response(status)
        self.send_header("Content-Type", "application/zip" if stream else "text/plain")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(os.fstat(stream.fileno()).st_size if stream else len(body)))
        if sha:
            self.send_header("X-Backup-SHA256", sha)
        self.end_headers()
        if stream:
            shutil.copyfileobj(stream, self.wfile)
        elif body:
            self.wfile.write(body)

    def handle_backup(self):
        vault = self.server.vault
        path, _, query = self.path.partition("?")
        action = self.command, path
        try:
            if self.headers.get("Transfer-Encoding") or len(self.headers.get_all("Content-Length", [])) > 1:
                return self.respond(400)
            auth = self.headers.get_all("Authorization", [])
            if len(auth) != 1 or not auth[0].startswith("Bearer "):
                raise PermissionError()
            token = auth[0][7:]
            if action == ("POST", BASE + "activate"):
                return self.respond(200, vault.activate(token).encode("ascii"))
            owner, device_id = vault.device(token)
            if action == ("PUT", BASE + "latest"):
                length = int(self.headers.get("Content-Length", "0"))
                if length > LIMIT:
                    return self.respond(413)
                sha = self.headers.get("X-Backup-SHA256", "")
                match = self.headers.get("If-Match", "")
                if self.headers.get("If-None-Match") == "*" and not match:
                    expected = ""
                elif re.fullmatch(r'"[0-9]{20}-[a-f0-9]{64}"', match):
                    expected = match[1:-1]
                else:
                    # An older client can safely retry identical content, never replace history.
                    expected = None
                saved = vault.save(token, self.rfile, length, sha, expected)
                return self.respond(201, json.dumps(metadata(saved)).encode(), sha=sha)
            if action == ("GET", BASE + "latest"):
                if query == "ozon" and owner == "owner":
                    inbox = vault.root / "ozon.json"
                    if not inbox.exists():
                        return self.respond(200, b"[]")
                    if inbox.is_symlink() or not inbox.is_file():
                        return self.respond(503)
                    with inbox.open("rb") as source:
                        data = source.read(65537)
                    if len(data) > 65536 or not isinstance(json.loads(data), list):
                        return self.respond(503)
                    return self.respond(200, data)
                versions = vault.versions(owner)
                if query == "history":
                    return self.respond(200, json.dumps([metadata(v) for v in versions]).encode())
                for version in versions:
                    if not query or query == "id=" + version.stem:
                        with version.open("rb") as stream:
                            return self.respond(200, sha=version.stem.split("-")[1], stream=stream)
            if action == ("DELETE", BASE + "device"):
                vault.revoke(owner, device_id)
                return self.respond(204)
            return self.respond(404)
        except Conflict:
            self.respond(412)
        except PermissionError:
            self.respond(401)
        except (ValueError, TypeError, zipfile.BadZipFile, zlib.error, EOFError, RecursionError):
            self.respond(400)
        except (OSError, sqlite3.Error):
            self.respond(503)

    do_GET = do_POST = do_DELETE = do_PUT = handle_backup


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--store", required=True, type=Path)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("serve")
    for action in ("devices", "revoke"):
        cmd = sub.add_parser(action)
        if action == "revoke":
            cmd.add_argument("device", type=int)
    args = parser.parse_args()
    os.umask(0o077)
    key = Path(os.environ["CREDENTIALS_DIRECTORY"]) / "pairing"
    vault = Vault(args.store, key.read_bytes())
    if args.action == "serve":
        with HTTPServer(("127.0.0.1", 18113), Handler) as server:
            server.vault = vault
            server.serve_forever()
    elif args.action == "devices":
        with closing(vault.connect()) as db:
            for row in db.execute("SELECT id,created FROM devices WHERE owner=?", ("owner",)):
                print(*row)
    else:
        vault.revoke("owner", args.device)


if __name__ == "__main__":
    main()
