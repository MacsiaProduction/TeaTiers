#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
root=$(dirname "$PWD")
model=$root/Ornith-1.5-9B-Q4_K_M.gguf
proj=${VISION_PROJECTOR:-/run/media/$(id -un)/Data/TeaTiers-Ornith/mmproj-Ornith-1.5-9B-BF16.gguf}
bin=$root/runtime-b12774/llama-b12774
[[ -s $proj && -s $model && -x $bin/llama-server ]] || exit 1
# DRM card numbers and Vulkan indices can change independently after a reboot.
# Locate the physical adapter first, then restrict both Vulkan calls to that PCI slot.
candidates=()
for dev in /sys/class/drm/renderD*/device; do
    [[ -r $dev/vendor && -r $dev/device ]] || continue
    [[ $(<"$dev/vendor") == 0x1002 && $(<"$dev/device") == 0x7550 ]] || continue
    candidates+=("$(readlink -f "$dev")")
done
if (( ${#candidates[@]} != 1 )); then
    echo "Expected one AMD 1002:7550 render device" >&2
    exit 1
fi
gpu=${candidates[0]}
slot=${gpu##*/}
[[ $slot =~ ^[[:xdigit:]]{4}:[[:xdigit:]]{2}:[[:xdigit:]]{2}\.[0-7]$ ]] || exit 1
used=$(cat "$gpu/mem_info_vram_used")
[[ $used =~ ^[0-9]+$ && $used -lt 4200000000 ]] || exit 1
# AMDGPU reports EBUSY for gpu_busy_percent while runtime-suspended.
# Let Vulkan resume the idle device without changing power policy.
if [[ $(cat "$gpu/power/runtime_status") != suspended ]]; then
    busy=$(cat "$gpu/gpu_busy_percent")
    [[ $busy =~ ^[0-9]+$ && $busy -lt 30 ]] || exit 1
fi
[[ $(awk '/^MemAvailable:/{print $2}' /proc/meminfo) -gt 2200000 ]] || exit 1
echo "626f9f90627402a6bf4a999111d0fbd69b5fcca7aa8ba089d69e5f10e8858e1d  $proj" | sha256sum -c -
worker=(env -i HOME="$HOME" PATH=/usr/bin:/bin XDG_RUNTIME_DIR="/run/user/$UID"
    LD_LIBRARY_PATH="$bin" "DRI_PRIME=pci-${slot//[:.]/_}!" "$bin/llama-server")
# The PCI ID is shared by several models. Reject a different SKU or an ignored Mesa filter.
devices=$("${worker[@]}" --list-devices)
if [[ $(grep -cE '^[[:space:]]*Vulkan[0-9]+:' <<< "$devices") != 1 ]] ||
    ! grep -Eq '^[[:space:]]*Vulkan0: AMD Radeon RX 9070 XT([[:space:]]|$)' <<< "$devices"; then
    echo "Expected only the RX 9070 XT as Vulkan0" >&2
    exit 1
fi
exec "${worker[@]}" \
    --host 127.0.0.1 --port 18967 --model "$model" --mmproj "$proj" \
    --load-mode none --ctx-size 8192 --parallel 1 --device Vulkan0 --gpu-layers all --threads 3 --threads-batch 4 \
    --sleep-idle-seconds 180 --image-max-tokens 1024 --no-webui --jinja --chat-template-kwargs '{"enable_thinking":false}' --no-warmup "$@"
