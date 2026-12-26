#!/usr/bin/env bash
# Regenerates src/test/resources/irohaconnect/web-vectors-{taira-v5,nexus}.json from the browser wallet's Iroha Connect
# implementation (fearless-wallet-web feature/iroha-data-model-5) and the iroha-js 0.0.3 app SDKs it vendors: the one of
# data model 5 for the Taira ledger of 22 December 2026, the X25519 one of data model 4 (`iroha-js-legacy`) for SORA Nexus. Nothing is written to the web checkout.
#
#   WEB=~/dev/fearless/fearless-wallet-web bash generate.sh [web-commit]
#
# Needs Node 22+ and the web checkout's node_modules, installed at that commit (esbuild, the @iroha/iroha-js packages,
# @noble/*).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
web="${WEB:?set WEB to a fearless-wallet-web checkout}"
commit="$(git -C "$web" rev-parse "${1:-0d0db39e8653f4c4cc8f7b26056ac3ba25c09308}")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
source "$here/harness.sh"
cp "$here/gen.ts" "$work/"
for ledger in taira nexus; do
  file="$ledger"; [ "$ledger" = nexus ] || file=taira-v5
  out="$here/../resources/irohaconnect/web-vectors-$file.json"
  (cd "$work" && node --no-warnings --no-experimental-strip-types --conditions=browser --import ./register.mjs gen.ts "$out" "$ledger" "$commit")
done
