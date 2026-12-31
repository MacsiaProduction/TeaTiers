"""Exercise the actual launcher with a fake DRM tree and a recording worker."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class TestLauncher(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = root = Path(tmp.name)
        self.launcher = root / "vision" / "vision-api.sh"
        self.launcher.parent.mkdir()
        (root / "drm").mkdir()
        (root / "Ornith-1.5-9B-Q4_K_M.gguf").write_text("model")
        (root / "projector").write_text("projector")
        (root / "meminfo").write_text("MemAvailable: 6000000 kB\n")
        source = Path(__file__).with_name("vision-api.sh").read_text()
        self.launcher.write_text(source.replace("/sys/class/drm", str(root / "drm"))
                                 .replace("/proc/meminfo", str(root / "meminfo"))
                                 .replace("sha256sum -c -", "cat >/dev/null"))
        worker = root / "runtime-b12774" / "llama-b12774" / "llama-server"
        worker.parent.mkdir(parents=True)
        worker.write_text("""#!/bin/bash
echo "$DRI_PRIME $*" >> calls
if [[ $1 == --list-devices ]]; then cat devices; fi
""")
        worker.chmod(0o700)
        self.devices = self.launcher.parent / "devices"
        self.devices.write_text("Available devices:\n  Vulkan0: AMD Radeon RX 9070 XT (RADV GFX1201)\n")
        self.calls = self.launcher.parent / "calls"
        self.card(128, "0000:13:00.0", "0x164e", busy=100)

    def card(self, index, slot, device="0x7550", busy=0):
        gpu = self.root / slot
        (gpu / "power").mkdir(parents=True)
        render = self.root / "drm" / f"renderD{index}"
        render.mkdir()
        (render / "device").symlink_to(gpu, target_is_directory=True)
        for key, value in {"vendor": "0x1002", "device": device, "gpu_busy_percent": str(busy),
                           "mem_info_vram_used": "100", "power/runtime_status": "active"}.items():
            (gpu / key).write_text(value + "\n")
        return gpu

    def launch(self):
        return subprocess.run(["bash", str(self.launcher)], capture_output=True, text=True,
                              env={**os.environ, "VISION_PROJECTOR": str(self.root / "projector")})

    def test_selects_same_pci_slot_for_listing_and_inference(self):
        self.card(131, "0000:0a:00.0")
        result = self.launch()
        self.assertEqual(result.returncode, 0, result.stderr)
        probe, start = self.calls.read_text().splitlines()
        self.assertEqual(probe, "pci-0000_0a_00_0! --list-devices")
        self.assertTrue(start.startswith("pci-0000_0a_00_0! "))
        self.assertIn("--device Vulkan0 ", start)

    def test_missing_or_ambiguous_gpu_never_starts_worker(self):
        self.assertNotEqual(self.launch().returncode, 0)
        self.card(129, "0000:03:00.0")
        self.card(130, "0000:04:00.0")
        self.assertNotEqual(self.launch().returncode, 0)
        self.assertFalse(self.calls.exists())

    def test_busy_or_full_discrete_gpu_blocks_launch(self):
        gpu = self.card(129, "0000:03:00.0", busy=30)
        self.assertNotEqual(self.launch().returncode, 0)
        (gpu / "gpu_busy_percent").write_text("0")
        (gpu / "mem_info_vram_used").write_text("4200000000")
        self.assertNotEqual(self.launch().returncode, 0)
        self.assertFalse(self.calls.exists())

    def test_wrong_model_or_unfiltered_vulkan_never_runs_inference(self):
        self.card(129, "0000:03:00.0")
        for devices in ("Vulkan0: AMD Radeon RX 9070", "Vulkan0: AMD Radeon RX 9070 XT\nVulkan1: integrated"):
            self.devices.write_text(devices)
            self.assertNotEqual(self.launch().returncode, 0)
        self.assertNotIn("--model", self.calls.read_text())
