#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "$0")" && pwd)"
if [[ "$#" == 1 && "$1" == --self-test ]]; then
  exec python3 -I -B "$script_dir/test-iroha-mobile-sdk-release-assets.py"
fi
exec python3 -I -B "$script_dir/verify-iroha-mobile-sdk-assets.py" "$@"
