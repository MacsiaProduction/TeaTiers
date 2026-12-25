import concurrent.futures
import hashlib
import http.client
import io
import json
import tempfile
import threading
import unittest
import zipfile
from http.server import HTTPServer
from unittest.mock import patch

from ionos_pairing import issue_teatiers
from backup_service import BASE, CODE_SECONDS, Handler, Vault


def archive(note, photo=True):
    data = dict(formatVersion=2, teas=[dict(id="t", type="RED", notes=note)],
                boards=[], tiers=[], catalogRefs=[], placements=[], flavors=[], purchases=[],
                photos=[dict(id="p", teaId="t", bundledFileName="p.jpg")])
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
        for i in range(10):
            data = archive(str(i))
            self.store.save(key, io.BytesIO(data), len(data), hashlib.sha256(data).hexdigest())
        self.assertEqual(7, len(self.store.versions("owner")))
        for invalid in [archive("bad", False), b"invalid"]:
            with self.assertRaises((ValueError, zipfile.BadZipFile)):
                self.store.save(key, io.BytesIO(invalid), len(invalid), hashlib.sha256(invalid).hexdigest())
        self.assertEqual(data, self.store.versions("owner")[0].read_bytes())

    def test_api_round_trip_and_revocation(self):
        server = HTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        server.vault = self.store
        worker = threading.Thread(target=lambda: server.serve_forever(0.02), daemon=True)
        worker.start()
        self.addCleanup(worker.join)
        self.addCleanup(server.shutdown)

        def call(method, path, key, status, data=b"", sha=None):
            client = http.client.HTTPConnection(*server.server_address, timeout=5)
            try:
                headers = {"Authorization": "Bearer " + key}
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
        call("GET", "latest", first, 404)
        call("PUT", "latest", first, 201, data, expected)
        call("PUT", "latest", second, 400, data, "0" * 64)
        call("GET", "latest", other, 401)
        call("DELETE", "device", first, 204)
        call("GET", "latest", first, 401)
        call("PUT", "latest", first, 401, data, expected)
        self.assertEqual(data, call("GET", "latest", second, 200))
        with patch("time.time", return_value=4000000000):
            self.assertEqual(data, call("GET", "latest", second, 200))


if __name__ == "__main__":
    unittest.main()
