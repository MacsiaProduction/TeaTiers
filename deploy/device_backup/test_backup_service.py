import concurrent.futures
import hashlib
import http.client
import io
import json
from pathlib import Path
import tempfile
import threading
import unittest
import zipfile
from http.server import HTTPServer
from unittest.mock import patch

from ionos_pairing import issue_teatiers
from backup_service import BASE, CODE_SECONDS, Handler, Vault, Conflict, validate


def archive(note, photo=True, stamp=0):
    data = dict(formatVersion=2, exportedAtEpochMs=stamp, teas=[dict(id="t", type="RED", notes=note)],
                boards=[], tiers=[], catalogRefs=[], placements=[], flavors=[], purchases=[],
                photos=[dict(id="p", teaId="t", source="USER", position=0, bundledFileName="p.jpg")])
    result = io.BytesIO()
    with zipfile.ZipFile(result, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("backup.json", json.dumps(data))
        if photo:
            z.writestr("photos/p.jpg", b"fixture")
    return result.getvalue()


class Backups(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.key = b'k' * 32
        self.store = Vault(tmp.name, self.key)

    def issue(self):
        return issue_teatiers(self.key).replace('-', '')

    def test_journal_v3_guard(self):
        src = io.BytesIO(archive("original"))
        with zipfile.ZipFile(src) as z:
            data = json.loads(z.read("backup.json"))
        entry = dict(teaId="t", id="a", tastedAt=1766600000000, rating=5, brewing="90 °C", note="Мёд")
        tea = data["teas"][0]
        tea.update(status="AVAILABLE", initialMg=100000, remainingMg=20000, paidKopecks=45000)
        data.update(formatVersion=3, tastings=[entry])

        def check():
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as z:
                z.writestr("backup.json", json.dumps(data))
                z.writestr("photos/p.jpg", b"fixture")
            return validate(buf)

        self.assertTrue(check())
        for target, key, bad in [(entry, "teaId", "missing"), (entry, "rating", True), (entry, "rating", 6),
                                 (entry, "note", "a" * 4001), (tea, "status", "FINISHED"),
                                 (tea, "remainingMg", 100001), (tea, "paidKopecks", -1),
                                 (data, "tastings", [entry, entry]), (data, "formatVersion", 2)]:
            old = target[key]
            target[key] = bad
            with self.assertRaises(ValueError):
                check()
            target[key] = old

    def test_shared_android_fixture(self):
        fixture = Path(__file__).resolve().parents[2] / "app/src/test/resources/backup-v2.json"
        data = json.loads(fixture.read_text())
        for valid in (True, False):
            if not valid:
                del data["photos"][0]["position"]
            stream = io.BytesIO()
            with zipfile.ZipFile(stream, "w") as z:
                z.writestr("backup.json", json.dumps(data))
                z.writestr("photos/p.jpg", b"fixture")
            if valid:
                validate(stream)
            else:
                with self.assertRaises(ValueError):
                    validate(stream)

    def test_expired_forged_and_reused(self):
        code = self.issue()
        with self.assertRaises(PermissionError):
            self.store.activate(issue_teatiers(b'z' * 32).replace('-', ''))
        self.store.activate(code)
        with self.assertRaises(PermissionError):
            self.store.activate(code)
        with patch("time.time", return_value=100):
            expired = self.issue()
        with patch("time.time", return_value=100 + CODE_SECONDS):
            with self.assertRaises(PermissionError):
                self.store.activate(expired)

    def test_atomic_exchange(self):
        code = self.issue()

        def consume(_):
            try:
                self.store.activate(code)
                return True
            except PermissionError:
                return False

        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            self.assertEqual(1, sum(pool.map(consume, range(4))))

    def test_bad_files_preserve_previous_and_retention(self):
        key = self.store.activate(self.issue())
        head = ""
        for i in range(10):
            data = archive(str(i))
            head = self.store.save(key, io.BytesIO(data), len(data), hashlib.sha256(data).hexdigest(), head).stem
        self.assertEqual(7, len(self.store.versions("owner")))
        for invalid in [archive("bad", False), b"invalid"]:
            with self.assertRaises((ValueError, zipfile.BadZipFile)):
                self.store.save(key, io.BytesIO(invalid), len(invalid), hashlib.sha256(invalid).hexdigest(), head)
        self.assertEqual(data, self.store.versions("owner")[0].read_bytes())

    def test_semantic_dedup_and_conflict(self):
        token = self.store.activate(self.issue())

        def save(data, expected):
            return self.store.save(token, io.BytesIO(data), len(data), hashlib.sha256(data).hexdigest(), expected)

        first = save(archive("original"), "")
        second = save(archive("edit"), first.stem)
        for i in range(8):
            self.assertEqual(second, save(archive("edit", stamp=i), first.stem))
        for stale in (None, "", first.stem):
            with self.assertRaises(Conflict):
                save(archive("stale"), stale)
        self.assertEqual([second, first], self.store.versions("owner"))

    def test_api_round_trip_and_revocation(self):
        server = HTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        server.vault = self.store
        worker = threading.Thread(target=lambda: server.serve_forever(0.02), daemon=True)
        worker.start()
        self.addCleanup(worker.join)
        self.addCleanup(server.shutdown)

        def call(method, path, key, status, data=b"", sha=None, match=""):
            client = http.client.HTTPConnection(*server.server_address, timeout=5)
            try:
                headers = {"Authorization": "Bearer " + key}
                if method == "PUT":
                    if match:
                        headers["If-Match"] = '"' + match + '"'
                    else:
                        headers["If-None-Match"] = "*"
                if sha:
                    headers["X-Backup-SHA256"] = sha
                client.request(method, BASE + path, data, headers)
                result = client.getresponse()
                self.assertEqual(status, result.status)
                body = result.read()
                if status in (200, 201) and path == "latest":
                    self.assertEqual(expected, result.getheader("X-Backup-SHA256"))
                return body
            finally:
                client.close()

        def new_device():
            return call("POST", "activate", self.issue(), 200).decode()

        first, second, other = new_device(), new_device(), "x"*43
        data = archive("заметка 茶")
        expected = hashlib.sha256(data).hexdigest()
        self.assertEqual(call("GET", "latest?ozon", first, 200), b"[]")
        inbox = self.store.root / "ozon.json"
        inbox.write_bytes(b'[{"title":"Tea","sku":null}]')
        self.assertEqual(call("GET", "latest?ozon", first, 200), inbox.read_bytes())
        call("GET", "latest?ozon", other, 401)
        inbox.write_bytes(b" " * 65537)
        call("GET", "latest?ozon", first, 503)
        call("GET", "latest", first, 404)
        result = json.loads(call("PUT", "latest", first, 201, data, expected))
        self.assertEqual([result], json.loads(call("GET", "latest?history", second, 200)))
        self.assertEqual(data, call("GET", "latest?id=" + result["id"], second, 200))
        call("GET", "latest?id=missing", second, 404)
        stale = archive("stale")
        call("PUT", "latest", second, 412, stale, hashlib.sha256(stale).hexdigest())
        call("PUT", "latest", second, 400, data, "0" * 64)
        call("GET", "latest", other, 401)
        call("DELETE", "device", first, 204)
        call("GET", "latest", first, 401)
        call("GET", "latest?ozon", first, 401)
        call("PUT", "latest", first, 401, data, expected)
        self.assertEqual(data, call("GET", "latest", second, 200))
        with patch("time.time", return_value=4000000000):
            self.assertEqual(data, call("GET", "latest", second, 200))


if __name__ == "__main__":
    unittest.main()
