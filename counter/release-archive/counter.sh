#!/usr/bin/env bash
set -eu
base_dir="$(cd "$(dirname "$0")" && pwd)"
exec java -jar "$base_dir/counter.jar" --config-directory="$base_dir/config" "$@"
