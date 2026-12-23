#!/usr/bin/env bash
# Live pairing against https://taira.sora.org: the upstream iroha-js 0.0.3 app SDK registers a Connect session and
# plays the dApp; the Fearless debug build on an emulator joins through the same-device irohaconnect:// link, and a
# person approves the session and each signature on the device. Every signature is verified against its payload hash.
# Nothing is submitted to the chain.
#
#   WEB=~/dev/fearless/fearless-wallet-web bash live.sh <evidence.json> <adb serial> [web-commit]
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
web="${WEB:?set WEB to a fearless-wallet-web checkout}"
evidence="$(cd "$(dirname "${1:?evidence path}")" && pwd)/$(basename "$1")"
serial="${2:?adb serial}"
commit="${3:-0d0db39e8653f4c4cc8f7b26056ac3ba25c09308}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
source "$here/harness.sh"
cp "$here/live-taira-dapp.ts" "$work/"
(cd "$work" && ADB="${ADB:-adb}" node --no-warnings --no-experimental-strip-types --conditions=browser --import ./register.mjs live-taira-dapp.ts "$evidence" "$serial")
