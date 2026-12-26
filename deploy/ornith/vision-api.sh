#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
root=$(dirname "$PWD")
model=$root/Ornith-1.5-9B-Q4_K_M.gguf
proj=${VISION_PROJECTOR:-/run/media/$(id -un)/Data/TeaTiers-Ornith/mmproj-Ornith-1.5-9B-BF16.gguf}
bin=$root/runtime-b12774/llama-b12774
[[ -s $proj && -s $model && -x $bin/llama-server ]]
gpu=/sys/class/drm/card1/device
used=$(cat "$gpu/mem_info_vram_used")
[[ $used =~ ^[0-9]+$ && $used -lt 4200000000 ]]
# AMDGPU reports EBUSY for gpu_busy_percent while runtime-suspended.
# Let Vulkan resume the idle device without changing power policy.
if [[ $(cat "$gpu/power/runtime_status") != suspended ]]; then
    busy=$(cat "$gpu/gpu_busy_percent")
    [[ $busy =~ ^[0-9]+$ && $busy -lt 30 ]]
fi
[[ $(awk '/^MemAvailable:/{print $2}' /proc/meminfo) -gt 2200000 ]]
echo "626f9f90627402a6bf4a999111d0fbd69b5fcca7aa8ba089d69e5f10e8858e1d  $proj" | sha256sum -c -
exec env -i HOME="$HOME" PATH=/usr/bin:/bin XDG_RUNTIME_DIR="/run/user/$UID" LD_LIBRARY_PATH="$bin" "$bin/llama-server" \
    --host 127.0.0.1 --port 18967 --model "$model" --mmproj "$proj" \
    --load-mode none --ctx-size 8192 --parallel 1 --device Vulkan0 --gpu-layers all --threads 3 --threads-batch 4 \
    --sleep-idle-seconds 180 --image-max-tokens 1024 --no-webui --jinja --chat-template-kwargs '{"enable_thinking":false}' --no-warmup "$@"
