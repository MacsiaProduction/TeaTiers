#!/usr/bin/env python3
"""Stream a private VM's device vault into the existing restic job via QEMU guest agent."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import zipfile

CHUNK = 393216  # base64 stays below QGA's output cap
STAGE = r"""
import hashlib, os, shutil, sqlite3, tarfile, tempfile
from pathlib import Path
from contextlib import closing
root = Path('/var/lib/teatiers-device-backup/vault')
assert (root/'access.sqlite').is_file()
os.umask(0o077)
stage = Path(tempfile.mkdtemp(prefix='tea-export-', dir='/var/tmp'))
try:
    with closing(sqlite3.connect((root/'access.sqlite').as_uri()+'?mode=ro', uri=True)) as src, closing(sqlite3.connect(stage/'access.sqlite')) as dst:
        src.backup(dst)
    # Pin immutable files while retention may rotate the vault. A raced link fails the job.
    for path in sorted(root.glob('*/*.zip')):
        if path.is_symlink() or path.parent.is_symlink():
            raise ValueError()
        os.link(path, stage/path.name)
    archive = stage/'vault.tar'
    with tarfile.open(archive, 'x') as out:
        for path in [stage/'access.sqlite', *sorted(stage.glob('*.zip'))]:
            out.add(path, arcname=path.name, recursive=False)
    with archive.open('rb') as f:
        print(stage, archive.stat().st_size, hashlib.file_digest(f, 'sha256').hexdigest())
except BaseException:
    shutil.rmtree(stage)
    raise
"""


def export(vmid):
    def guest(command):
        result = subprocess.run(
            ["qm", "guest", "exec", str(vmid), "--pass-stdin", "1", "--timeout", "240", "--", "bash", "-se"],
            input=("set -eo pipefail\n" + command + "\n").encode(), capture_output=True, check=True,
        )
        response = json.loads(result.stdout)
        if response.get("exitcode") != 0 or response.get("out-truncated"):
            raise RuntimeError("guest export failed")
        return response.get("out-data", "").strip()

    stage, size, expected = guest("python3 -I - <<'PY'\n" + STAGE + "\nPY").split()
    if not re.fullmatch(r"/var/tmp/tea-export-[a-zA-Z0-9_]{8}", stage):
        raise ValueError("unexpected staging path")
    try:
        sha = hashlib.sha256()
        for i in range((int(size) + CHUNK - 1) // CHUNK):
            raw = guest(f"dd if={stage}/vault.tar bs={CHUNK} skip={i} count=1 status=none | base64 -w0")
            data = base64.b64decode(raw, validate=True)
            sha.update(data)
            sys.stdout.buffer.write(data)
        if sha.hexdigest() != expected:
            raise RuntimeError("incomplete export")
    finally:
        guest(f"python3 -I -c \"import shutil; shutil.rmtree('{stage}')\"")


def verify():
    # Verify a restic dump in an isolated directory; never reinstate old device grants.
    count = 0
    with tempfile.TemporaryDirectory() as work, tarfile.open(fileobj=sys.stdin.buffer, mode="r|") as archive:
        registry = Path(work) / "access.sqlite"
        for member in archive:
            if not member.isfile() or not re.fullmatch(r"access\.sqlite|[0-9]{20}-[0-9a-f]{64}\.zip", member.name):
                raise ValueError("unexpected archive member")
            path = Path(work) / member.name
            with archive.extractfile(member) as src, path.open("xb") as dst:
                import shutil
                shutil.copyfileobj(src, dst)
            if path != registry:
                with path.open("rb") as f, zipfile.ZipFile(path) as z:
                    if hashlib.file_digest(f, "sha256").hexdigest() != path.stem.split("-")[1] or z.testzip():
                        raise ValueError("damaged backup")
                    if json.loads(z.read("backup.json"))["formatVersion"] not in (2, 3):
                        raise ValueError("unsupported format")
                count += 1
                path.unlink()
        with sqlite3.connect(registry.as_uri() + "?mode=ro", uri=True) as db:
            if db.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("registry integrity")
            db.execute("SELECT id FROM devices LIMIT 0")
            db.execute("SELECT hash FROM consumed LIMIT 0")
    print(f"Verified registry and {count} archives")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    args = parser.add_mutually_exclusive_group(required=True)
    args.add_argument("--vmid", type=int)
    args.add_argument("--verify", action="store_true")
    options = parser.parse_args()
    if options.verify:
        verify()
    else:
        export(options.vmid)
