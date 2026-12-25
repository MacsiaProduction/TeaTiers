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
        if not isinstance(data, dict) or data.get("formatVersion") != 2 or not data.get("teas"):
            raise ValueError()
        for field in ("boards", "tiers", "catalogRefs", "teas", "placements", "flavors", "purchases", "photos"):
            rows = data.get(field)
            if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
                raise ValueError()
        expected = {"backup.json"}
        for row in data["photos"]:
            if row.get("bundledFileName"):
                expected.add("photos/" + row["bundledFileName"])
            elif not str(row.get("uri") or "").startswith("https://"):
                raise ValueError()
        if expected != names or z.testzip() is not None:
            raise ValueError()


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

    def save(self, token, body, length, checksum):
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
            validate(tmp)
            self.device(token)
            existing = self.versions(owner)
            if existing and existing[0].name.endswith("-" + checksum + ".zip"):
                return
            seq = int(existing[0].name.split("-")[0]) + 1 if existing else 1
            tmp.replace(folder / f"{seq:020d}-{checksum}.zip")
            fd = os.open(folder, os.O_RDONLY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
            for stale in existing[6:]:
                stale.unlink()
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
        action = self.command, self.path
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
                vault.save(token, self.rfile, length, sha)
                return self.respond(201, sha=sha)
            if action == ("GET", BASE + "latest"):
                versions = vault.versions(owner)
                if versions:
                    with versions[0].open("rb") as stream:
                        return self.respond(200, sha=versions[0].stem.split("-")[1], stream=stream)
            if action == ("DELETE", BASE + "device"):
                vault.revoke(owner, device_id)
                return self.respond(204)
            return self.respond(404)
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
