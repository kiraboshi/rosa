#!/usr/bin/env bash
# Install only on the unsigned accelerated build runner.
set -euo pipefail

cd "${RUNNER_TEMP:?}"
fetch_sdk() {
    local url=$1 digest=$2 archive=${1##*/}
    curl --fail --silent --show-error --location --retry 3 --output "$archive" "$url"
    echo "$digest  $archive" | sha256sum --check -
    tar -xf "$archive"
    rm -f "$archive"
}

fetch_sdk https://github.com/snapdragon-toolchain/hexagon-sdk/releases/download/v6.7.0.0/hexagon-sdk-v6.7.0.0-amd64-lnx.tar.xz \
    00725fc449916d7b9af2c2a3c6b54d61f3c872d5dbc1d3ca3fd2f839b1d5dc70
fetch_sdk https://sdk.lunarg.com/sdk/download/1.4.370.0/linux/vulkansdk-linux-x86_64-1.4.370.0.tar.xz \
    bb620dd5874ca198e07aebaff9a5824af6dc15074927dc93c43dc525bf42fdc4

hexagon="$RUNNER_TEMP/6.7.0.0"
tools="$hexagon/tools/HEXAGON_Tools/21.0.04"
vulkan="$RUNNER_TEMP/1.4.370.0/x86_64"
"$tools/Tools/bin/hexagon-clang" --version
"$vulkan/bin/glslc" --version
test -f "$vulkan/include/vulkan/vulkan.hpp"
test -f "$vulkan/share/cmake/SPIRV-Headers/SPIRV-HeadersConfig.cmake"
{
    echo "HEXAGON_SDK_ROOT=$hexagon"
    echo "HEXAGON_TOOLS_ROOT=$tools"
    echo "VULKAN_SDK=$vulkan"
} >> "${GITHUB_ENV:?}"
