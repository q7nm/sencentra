#!/usr/bin/env bash
set -euo pipefail

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
if [[ "$(uname -s)" != Linux || "$(uname -m)" != x86_64 ]]; then
    echo "Linux x86_64 is required." >&2
    exit 1
fi
if [[ "$(id -u)" == 0 ]]; then
    echo "Run without sudo (rootless Podman)." >&2
    exit 1
fi
command -v podman >/dev/null || { echo "Install Podman first." >&2; exit 1; }
command -v pasta >/dev/null || { echo "Install pasta (Fedora: sudo dnf install passt)." >&2; exit 1; }

cache="${SENCENTRA_WINDOWS_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/sencentra-windows-podman}"
mkdir -p -- "$cache"
cache="$(cd -- "$cache" && pwd -P)"
case "$cache/" in "$root/"*) echo "Cache must be outside the repository." >&2; exit 1;; esac
image="${SENCENTRA_WINDOWS_IMAGE:-localhost/sencentra-windows-builder:java25}"
podman build --userns=private --network=pasta --tag "$image" --file "$root/packaging/windows/Containerfile" "$root/packaging/windows"
# xvfb-run waits for SIGUSR1 from Xvfb; it must not be PID 1.
podman run --rm --init --network=pasta --userns=keep-id --user "$(id -u):$(id -g)" \
    --cap-drop=ALL --security-opt=no-new-privileges \
    --volume "$root:/workspace:Z" --volume "$cache:/cache:Z" \
    --workdir /workspace --env HOME=/cache \
    "$image" "$@"
