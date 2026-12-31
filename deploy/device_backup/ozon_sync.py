"""One bounded guest-to-guest sync via the local Proxmox guest agent."""
import argparse
import json
from pathlib import Path
import subprocess
import sys

INBOX = "/usr/local/lib/teatiers/ozon_inbox.py"
VAULT = "/var/lib/teatiers-device-backup/vault"


def guest(vm, command, seconds, payload=None):
    args = ["/usr/sbin/qm", "guest", "exec", str(vm), "--timeout", str(seconds)]
    if payload is not None:
        args += ["--pass-stdin", "1"]
    run = subprocess.run([*args, "--", *command], input=payload, capture_output=True,
                         check=True, timeout=seconds + 15)
    status = json.loads(run.stdout)
    if (status.get("exited") != 1 or status.get("exitcode") != 0
            or status.get("out-truncated") or status.get("err-truncated")):
        raise ValueError("Guest did not finish cleanly")
    return status.get("out-data", "")


def sync(source, destination, user, reader):
    if source == destination or min(source, destination) < 100 or not reader.is_absolute() or user.startswith("-"):
        raise ValueError("Invalid deployment")
    # JSON returned by qm guest exec must round-trip without locale conversion.
    program = ["/usr/bin/python3", "-IB", INBOX]
    payload = guest(source, ["/usr/sbin/runuser", "-u", user, "--", *program,
                             "--reader", str(reader)], 660).encode("ascii")
    if len(payload) > 65536 or not isinstance(json.loads(payload), list):
        raise ValueError("Invalid response")
    guest(destination, [*program, "--receive", "--vault", VAULT], 30, payload)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=int, required=True)
    parser.add_argument("--destination", type=int, required=True)
    parser.add_argument("--user", required=True)
    parser.add_argument("--reader", type=Path, required=True)
    parser.add_argument("--pause-file", type=Path, required=True)
    args = parser.parse_args()
    if args.pause_file.exists():
        sys.exit("Sync paused. Check the browser and the guest agents.")
    try:
        # Leave the pause marker in place after any interruption, even a process kill.
        args.pause_file.touch(mode=0o600, exist_ok=False)
        sync(args.source, args.destination, args.user, args.reader)
        args.pause_file.unlink()
    except (OSError, ValueError, TypeError, AttributeError, subprocess.SubprocessError):
        sys.exit("Sync paused. Check the browser and the guest agents.")
