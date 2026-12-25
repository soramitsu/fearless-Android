# IrohaConnect cross-check vectors

`src/test/resources/irohaconnect/web-vectors-taira-v5.json` (data model 5) and `web-vectors-nexus.json` (data model 4) are
generated, not hand-written. For each ledger `generate.sh` runs the browser wallet's own Iroha Connect code
(fearless-wallet-web `feature/iroha-data-model-5` @0d0db39e: `wire.ts`, `transactionReview.ts`, `index.ts`) together with
the app SDK and transaction codec of that ledger's data model, and records:

- links (accepted with every parsed field, or refused with the browser wallet's error code);
- approval preimages, approve/reject/ping/pong frames, direction keys and sealed envelopes;
- 78 (Taira) and 73 (Nexus) transaction payloads (SDK-built, plus hand-encoded variants the SDK builders refuse) with the browser review or
  refusal code;
- four complete sessions between the upstream app SDK and the browser wallet, every frame in order.

`web-vectors-taira.json` is the recording of the Taira ledger that the app pins (data model 4). It was made before the
reset of 22 December 2026 by an earlier version of this generator at fearless-wallet-web @6f1fc6b5, and restored from Git
when https://taira.sora.org answered for that ledger again. Only some keys were renamed to those of the other files.
`generate.sh` does not write it.

The registry's pin decides which recordings a test replays as a wallet. The tests of a session or review on the ledger of
`web-vectors-taira-v5.json` are skipped until the registry pins it; its frames, keys and envelopes are always replayed.

`iroha-v4-taira.b64`, `iroha-v5-taira.b64` and `iroha-v4-nexus.b64` hold one signed XOR transfer of each ledger, the same
in every Fearless app.

`bridge-transfer.json` holds `RecordSccpMessage` payloads from the encoder of https://test.tonswap.org
(`tonswap_web/services/sccp/tairaTransaction.ts`): a transfer to TON Testnet, and the ones a wallet must refuse. It is a
copy of the Mac app's fixture.

The Android tests must agree byte for byte. `stubs/` replaces only the extension plumbing the service imports
(keyring, account listing, build flags); the protocol, review and key derivation code run unmodified.
`hooks.mjs` maps the web's path aliases, strips TypeScript with esbuild, and swaps the SDK's native binding for the
wallet's browser binding of that data model exactly as the web build does. `stubs/ext/recordedWire.ts` gives the key
exchange of the recorded sessions fixed entropy, so that a second run writes the same bytes except the number inside the
one recorded ping, which starts from the clock. The Android test reads that number from the file.

```
WEB=~/dev/fearless/fearless-wallet-web bash generate.sh   # a checkout with its node_modules installed
```

## Live Taira pairing

`live.sh` runs `live-taira-dapp.ts`: the upstream app SDK registers a session with https://taira.sora.org, launches the
widget's same-device `irohaconnect://connect?…` link on an emulator with the debug build, waits for the person to
approve, asks for a transfer and a contract-call signature (each verified against its payload hash), waits 45 s for
the wallet's Connect pings, asks for a raw signature (expects `SIGNING_KEY_REQUIRED`) and closes the session. A Taira
address does not contain its key, so set `ACCOUNT_KEY` when the wallet is not the public `abandon … about` phrase.

```
ADB=~/Library/Android/sdk/platform-tools/adb WEB=~/dev/fearless/fearless-wallet-web bash live.sh evidence.json emulator-5996
```
