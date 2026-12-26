#!/usr/bin/env bash
# Usage: bash run-neuron-capture-test.sh /path/to/host/cmake-build
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../../../../../../.." && pwd)
build=$(cd "${1:?Supply the host CMake build directory}" && pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/neuron-test.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

"${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror \
    -I"$root" -I"$root/include" -I"$root/ggml/include" \
    "$here/test-neuron-capture.cpp" \
    -L"$build/bin" -Wl,-rpath,"$build/bin" -lllama -lggml -lggml-base \
    -o "$tmp/neuron-test"
"$tmp/neuron-test"
