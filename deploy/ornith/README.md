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
