#!/usr/bin/env bash
set -euo pipefail
out=$1
engine=$2
mkdir -p "$(dirname "$out")"
cd "$engine/peer-go"
# Build both generators from the exact x/mobile version in the engine's go.mod.
tool_dir="$(dirname "$out")/go-tools"
mkdir -p "$tool_dir"
GOBIN="$tool_dir" go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
export PATH="$tool_dir:$PATH"
gomobile bind -trimpath -target=android -androidapi 26 -javapkg=com.localswarm -o "$out" ./mobile
