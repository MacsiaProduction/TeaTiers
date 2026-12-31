# Private vision readiness

The optional timer runs on the OCR host. It checks a generated tea label twice a day
through the existing private mTLS connection. The probe requires the running
`teatiers-ocr-sidecar` container and the same TLS mounts as a normal scan.
The command `python -B -m ornith` exits unsuccessfully if the remote model cannot
return a usable title. It never uses the Android collection.

Install the matching service and timer in the system unit directory. Reload systemd
and start the service once. Verify its result and the timestamp of
`/var/lib/teatiers-vision-probe/success` before enabling the timer. Only a successful
run refreshes the timestamp. Check the timer state, service result and receipt age
together. A socket check alone cannot show whether the model loads.

On the GPU host, monitor model and projector readability under the gateway account,
the runtime executable and the resource thresholds in `vision-api.sh`. Count a running
vision worker as active even when the worker itself uses much of the VRAM. Keep
the projector on persistent storage and set `VISION_PROJECTOR` for the service.
The launcher still checks the pinned digest before starting the worker.

## GPU selection

The launcher targets a single RX 9070 XT. It finds the AMD render node by PCI
vendor and device IDs (1002:7550), reads the capacity counters from that device,
and gives Mesa its current PCI slot via `DRI_PRIME=pci-…!`. Before starting
inference it checks that the same runtime lists only the RX 9070 XT as Vulkan0.
A missing or ambiguous card, a busy GPU, or an unexpected Vulkan device list
leaves recognition to RapidOCR. Neither DRM card numbers nor the default Vulkan
order are stable across boots.

Use the same render node for capacity monitoring. After a hardware or driver
change run the synthetic probe and verify the worker's render node and VRAM use.
The gateway reads the launcher again at the next cold start.

## Zabbix checks

Use numeric unsigned dependent items in the existing private host inventory.
The following names are relative to the local collector. Leave the existing
TCP and service checks enabled.

| Item | Success condition | Alert condition |
|---|---|---|
| `ornith_files` | Both model files have their installed sizes, the service account can read them and the launcher, and the runtime is executable | Two failed samples in four minutes |
| `ornith_capacity` | A vision worker is active, or the launcher's VRAM, GPU utilization and available RAM checks pass | Sustained shortage for an hour |
| `ornith_probe` | Timer active, last service result successful, root-owned success receipt at most 26 hours old | Two failed samples in four minutes |

Gate missing-data alerts on successful delivery from the host. A missing metric
for four minutes with a healthy collector warrants investigation. Keep host IDs,
the notification routing map, and API credentials in the private monitoring setup.
