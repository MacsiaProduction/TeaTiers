# Private purchase suggestions

The reader needs a dedicated, signed-in Yandex Browser with one open Ozon
order-list tab. The reader runs as the browser owner and implements the
read-only `orders FILTER --details` command. TeaTiers does not sign in, store
cookies, open a public port or use an Ozon seller API. The browser still
needs its usual outbound access to Ozon.

The reader must return a fresh `orders_snapshot` for the currently loaded
list. It must inspect shipment widgets only. See the synthetic contract in
`test_ozon_inbox.py`. A login prompt, an unrecognized page or an interrupted
run stops refresh. A successful empty list clears the previous suggestions.
The source is bounded to 40 visible order details. Older purchases and
later returns outside that window can go undetected.

The source VM keeps only titles and optional public product IDs for likely
tea. A conflicting status suppresses the product. A repeat sighting of the
same SKU cannot establish a second purchase. If the SKU is missing, the
normalized title is a weaker key. Shipping status does not establish current
stock. The app offers a new sample or another pack of a selected tea.
Skipping and marking an existing tea both dismiss the suggestion on that
device. No action overwrites personal notes or adjusts stock.

## Closed deployment

1. Install the updated backup handler on the existing private listener.
   Authenticated devices read `GET latest?ozon`. The client checks on resume.
   Missing input returns an empty list. No proxy rule changes are needed.
2. Place the reviewed `ozon_inbox.py` in `/usr/local/lib/teatiers/` on both
   guests and `ozon_sync.py` in that directory on the Proxmox host. Verify
   the files before execution. Use root-owned, non-writable program files.
   Both guests need the existing QEMU guest agent.
3. Configure the service on the host with root-owned
   `/etc/teatiers/purchases.conf`. Set `SOURCE_VM`, `DESTINATION_VM`,
   `BROWSER_USER` and `READER` (absolute path to the compatible launcher).
   Keep the timer disabled until a supervised run of the service succeeds.
   The reader must have access only to the intended browser instance.
4. Confirm the count on the device. Enable the timer only if the browser
   can keep that tab current. The timer never refreshes a stale browser tab.
   Check the source tab manually when needed. A failure leaves
   `/var/lib/teatiers-purchases/paused` on the host. After resolving the issue,
   clear that marker when the unit is idle and repeat the supervised check.
5. For rollback, stop and disable the timer. Restore the previous handler
   and restart its service. The inbox is a separate private `ozon.json`
   document outside the backup archive list. Existing collection entries
   stay on the device. Keep a current backup before reverting the app.

Purchase records use reserved `PACK`, `REORDER` and `RECEIPT` kinds in
the existing purchase table. They round-trip through v3 backups. Older
clients do not understand those kinds and may expose them as text or lose
them during an edit. Avoid editing new purchases in an older client.
