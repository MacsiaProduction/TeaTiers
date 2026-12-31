"""Reduce a read-only order-list snapshot to a private, product-level tea inbox."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unicodedata

TERMS = "чай,чаи,чая,улун,пуэр,габа,дянь,дахунпао,матча,сенча,те гуань,tea,gaba,oolong,茶"
TEA = re.compile(r"\b(?:чай|чаи|чая|улун\w*|пуэр\w*|габа|дянь\s*хун|дахунпао|матча|сенча|те гуань инь|tea|gaba|oolong)\b|茶")
OTHER = re.compile(r"для (?:заваривания )?(?:чая|пуэра|матча)|чайник|ситеч|заварник|пиал|кружк|посуда|сервиз|ложк|чашк|фильтр|подставк|банка|ароматизатор|шампун|крем|экстракт|капсул|таблет|бад\b|со вкусом|с ароматом чая|кофе|термос|свеч|диффузор|пакеты|гайван|чабан|конфет|шоколад|леденц|паста|маск[аи]|мыло|пенк[аи]|духи|парфюм|гель|масло|порошок для|поднос|наклейк|аксессуар")


def product(title, sku):
    title = " ".join(unicodedata.normalize("NFC", title).split())
    if sku is not None and not re.fullmatch(r"[1-9][0-9]{0,18}", sku):
        raise ValueError("Invalid product identifier")
    if not title or len(title) > 200 or any(unicodedata.category(c).startswith("C") for c in title):
        return None
    name = title.casefold().replace("ё", "е")
    if not TEA.search(name) or OTHER.search(name) or re.search(r"https?://|@|\d{10}", name):
        return None
    return dict(title=title, sku=sku)


def reduce_orders(snapshot):
    if (snapshot.get("event") != "orders_snapshot" or snapshot.get("marketplace") != "ozon"
            or snapshot.get("scope") != "currently_loaded_order_list"
            or snapshot.get("fresh_navigation") is not True or snapshot.get("manual_attention") is not False
            or snapshot.get("failure") or snapshot.get("unavailable_pages") or snapshot.get("unrecognized_pages")
            or snapshot.get("unrecognized_shipments") or not isinstance(snapshot.get("rows"), list)
            or not 1 <= snapshot.get("orders_read", 0) <= 40):
        raise ValueError("Incomplete or unavailable order list")
    products = {}
    excluded = set()
    excluded_names = set()
    missing_sku = set()
    for row in snapshot["rows"]:
        sku = row.get("marketplace_item_id")
        name = " ".join(unicodedata.normalize("NFC", row["title"]).casefold().replace("ё", "е").split())
        key = sku or name
        if row.get("status_scope") != "shipment" or row.get("status") != "delivered":
            excluded.add(key)
            excluded_names.add(name)
            if not sku:
                missing_sku.add(name)
            continue
        item = product(row["title"], sku)
        if item:
            products[key] = (name, item)
    # No order ids in the source. Never convert duplicate sightings into quantities.
    identified = {name for name, item in products.values() if item["sku"]}
    result = [item for key, (name, item) in products.items()
              if key not in excluded and name not in missing_sku
              and (item["sku"] or (name not in excluded_names and name not in identified))]
    payload = json.dumps(result, ensure_ascii=True, separators=(",", ":")).encode()
    if len(result) > 200 or len(payload) > 65536:
        raise ValueError("Snapshot too large")
    return payload


def publish(vault, payload):
    """Replace only the owner inbox. Never open a backup or create the vault."""
    if vault.is_symlink() or not vault.is_dir() or vault.stat().st_mode & 0o077:
        raise PermissionError("Expected a private vault")
    if len(payload) > 65536:
        raise ValueError("Oversized inbox")
    rows = json.loads(payload)
    if not isinstance(rows, list) or len(rows) > 200:
        raise ValueError("Invalid inbox")
    for row in rows:
        if not isinstance(row, dict) or set(row) != {"title", "sku"}:
            raise ValueError("Invalid product keys")
        if product(row["title"], row["sku"]) != row:
            raise ValueError("Invalid product")
    with tempfile.NamedTemporaryFile(dir=vault, delete=False) as out:
        path = Path(out.name)
        try:
            if os.getuid() == 0:
                os.fchown(out.fileno(), vault.stat().st_uid, vault.stat().st_gid)
            out.write(payload)
            out.flush()
            os.fsync(out.fileno())
            os.replace(path, vault / "ozon.json")
        finally:
            path.unlink(missing_ok=True)


def collect(reader):
    # The reader only attaches to an existing order-list tab. Never retry a challenge.
    run = subprocess.run([reader, "orders", TERMS, "--details"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                         timeout=600, check=True)
    return reduce_orders(json.loads(run.stdout))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--reader", type=Path)
    source.add_argument("--receive", action="store_true")
    parser.add_argument("--vault", type=Path)
    args = parser.parse_args()
    if args.receive and not args.vault:
        parser.error("--receive needs --vault")
    try:
        payload = collect(args.reader) if args.reader else sys.stdin.buffer.read(65537)
        if args.vault:
            publish(args.vault, payload)
        else:
            sys.stdout.buffer.write(payload)
    except (IndexError, ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        sys.exit("Order list unavailable. Check the browser before retrying.")
