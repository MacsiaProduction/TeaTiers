import json
import unittest

import tempfile
from pathlib import Path

from unittest.mock import patch
from ozon_inbox import publish, reduce_orders
from ozon_sync import sync


def row(title="Чай улун", sku="123", status="delivered"):
    return dict(title=title, marketplace_item_id=sku, status_scope="shipment", status=status,
                quantity=3, private="redacted")


def snapshot(*rows):
    return dict(event="orders_snapshot", marketplace="ozon", fresh_navigation=True,
                scope="currently_loaded_order_list", manual_attention=False, orders_read=1, rows=list(rows))


class Purchases(unittest.TestCase):
    def test_duplicates_and_non_tea(self):
        data = snapshot(row(), row(), row("Чайник для чая", "222"), row("Габа", None),
                        row("Чашка чайная", "321"), row("БАД экстракт зелёного чая", "421"))
        self.assertEqual(json.loads(reduce_orders(data)), [
            dict(title="Чай улун", sku="123"), dict(title="Габа", sku=None),
        ])

    def test_conflicting_status_and_unrecognized_pages(self):
        for status in ("cancelled", "returned_or_refunded", "unpaid", "unknown", "in_transit"):
            self.assertEqual(reduce_orders(snapshot(row(), row(status=status))), b"[]")
        for changed in (dict(manual_attention=True), dict(unrecognized_pages=1),
                        dict(fresh_navigation=False), dict(orders_read=0), dict(failure="challenge")):
            with self.assertRaises(ValueError):
                reduce_orders({**snapshot(row()), **changed})

    def test_no_private_links_or_foreign_sku(self):
        self.assertEqual(reduce_orders(snapshot(row("Чай https://example.com"))), b"[]")
        with self.assertRaises(ValueError):
            reduce_orders(snapshot(row(sku="../../1")))

    def test_bad_refresh_keeps_the_previous_private_file(self):
        with tempfile.TemporaryDirectory() as folder:
            vault = Path(folder)
            good = reduce_orders(snapshot(row()))
            publish(vault, good)
            inbox = vault / "ozon.json"
            self.assertEqual(inbox.stat().st_mode & 0o777, 0o600)
            for data in (b"", b"[" + b" " * 65536 + b"]", b'[{"title":"Tea","sku":null,"private":1}]',
                         b'[{"title":"Not a product","sku":"1"}]'):
                with self.assertRaises(ValueError):
                    publish(vault, data)
                self.assertEqual(inbox.read_bytes(), good)
            publish(vault, b"[]")
            self.assertEqual(inbox.read_bytes(), b"[]")

    def test_partial_identity_does_not_duplicate_or_hide_returns(self):
        self.assertEqual(len(json.loads(reduce_orders(snapshot(row(), row(sku=None))))), 1)
        self.assertEqual(reduce_orders(snapshot(row(), row(sku=None, status="returned_or_refunded"))), b"[]")
        self.assertEqual(reduce_orders(snapshot(row(sku=None), row(status="cancelled"))), b"[]")

    @patch("ozon_sync.guest")
    def test_transfer_is_data_only(self, guest):
        payload = reduce_orders(snapshot(row()))
        guest.side_effect = [payload.decode("ascii"), ""]
        sync(201, 202, "browser", Path("/usr/bin/reader"))
        self.assertEqual(guest.call_args.args[-1], payload)
        self.assertNotIn(payload.decode(), guest.call_args.args[1])
        guest.reset_mock()
        guest.side_effect = [ValueError()]
        with self.assertRaises(ValueError):
            sync(201, 202, "browser", Path("/usr/bin/reader"))
        guest.assert_called_once()
