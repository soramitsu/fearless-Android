# Iroha Production Send Readiness (Android)

Status: **BLOCKED / fail closed**. This is not an implemented production-send
claim. SORA Nexus remains `enabledByDefault = false`, and
`TransferServiceProvider` still injects `UnavailableIrohaTransferSigner` unless
a caller explicitly supplies a test signer. The staged bridge is not an app or
production runtime dependency.

Both pinned ledgers have data model 4. SORA Taira started again on 22 December
2026 with data model 5: an account ID commits to its key instead of containing
it, and a signed transaction names the key in a field of its own
(`authority_witness`). By 25 December 2026 https://taira.sora.org answered for
the earlier ledger again, and the reset ledger is under
`reset.sorafs.taira.sora.org`. The app pins the ledger of the public host and
keeps the code for data model 5, for that ledger and for the planned migration
of SORA Nexus (Minamoto). The tests that need a pinned ledger of data model 5
are skipped until then. `UniversalWalletRegistry.IrohaNetwork.dataModel` pins the
format of each ledger together with its genesis. The app reads an address,
quotes or signs only while the node reports both.

After a ledger restarts or migrates:

1. Read `/v1/accounts/capabilities` (genesis, prefix) and
   `/v1/node/capabilities` (`data_model_version`) from the pinned Torii root.
2. Change `networkId` and `dataModel` in the registry together. Set
   `balancesOrigin` to the earlier genesis when the ledger kept its balances,
   so that a payment left open before the change still holds the next one.
3. Regenerate the IrohaConnect vectors and the signed transfer
   (`feature-irohaconnect-impl/src/test/vector-generator`), and update the
   hashes in `scripts/check-iroha-android-wire.py` and its two Java probes.
4. Copy `fixtures/account/{id_commitment,rekey}_vectors.json` of the ledger's
   Iroha revision into `common/src/test/resources/iroha/`.

## Pinned upstream evidence

The pinned integration target is the official Hyperledger Iroha release
[`v2.0.0-rc.2.1-fearless-mobile-sdk.3`](https://github.com/hyperledger-iroha/iroha/releases/tag/v2.0.0-rc.2.1-fearless-mobile-sdk.3),
published on 2026-07-26. Its only Android SDK delivery is:

- artifact: `iroha-mobile-sdk-android-v2.0.0-rc.2.1-fearless-mobile-sdk.3.zip`
- SHA-256: `24bb47552977cc2610512f59b8bccfd0b047b179302ed972600a66ddc1a01de6`
- release-manifest size: `116992564` bytes
- contents: raw `core-jvm`, `client-android`, and `offline-wallet-android`
  artifacts, a local Maven repository, and native
  `libconnect_norito_bridge.so` slices

The archive is larger than the repository's `100000000`-byte mandatory review
threshold. Its structural and dependency review is now complete for the narrow
`core-jvm` transfer path. `scripts/materialize-iroha-core-jvm.sh` verifies the
exact outer size and SHA-256, applies bounded outer and nested ZIP validation,
and atomically extracts only this coordinate into ignored build output:

```text
org.hyperledger.iroha.sdk:core-jvm:2.0.0-rc.2.1-fearless-mobile-sdk.3
```

The materialized core JAR SHA-256 is
`33f449700948641c73eeaa4e4a8ab9e39d3d6a642a50b6b7d8c30a9f6aff19ce`.
The adversarial materializer suite covers 68 cross-platform negative scenarios
plus 2 macOS filesystem-alias cases (70 on macOS). It rejects
client/offline AARs, native bridges, unsafe paths and types, duplicate or
encrypted entries, unsupported methods, CRC errors, bombs, races, unsafe
output roots, incomplete checksums, and extra artifacts. No SDK binary is
vendored, and ordinary builds never download the archive implicitly.

## Staged core bridge

`iroha-sdk-bridge` is a Java-only, test-stage boundary around the reviewed core
JAR. Its public API exposes no SDK, Kotlin, or provider types. The core JAR is a
non-transitive implementation dependency, Kotlin stays at 2.1.10, and the
three-file runtime graph is locked, checksum-pinned, and scanned for native
content before Java compilation. A separate Kotlin 2.1 smoke module proves the
SDK's Kotlin 2.3 metadata does not enter a Kotlin compile classpath. App debug
and release runtime graphs are resolved and checked to exclude both staged
modules and `org.hyperledger.iroha.sdk`.

The pinned SDK writes data model 4, the model of the pinned Taira ledger. The
bridge stays as evidence about that SDK only.

The bridge is deliberately Taira-only. It requires canonical Taira I105 input,
binds the authority controller to the derived Ed25519 key, creates a wire-framed
transfer with the upstream builder, signs the upstream Iroha prehash, emits
versioned Norito, and computes the release-tag entrypoint hash. Nexus, multisig,
non-Ed25519, key mismatch, malformed amount, legacy asset aliases, and
noncanonical inputs fail closed. Golden, tamper, concurrency, cleanup, and
wrong-network tests run only after explicit materialization:

```bash
bash scripts/verify-staged-iroha-core-bridge.sh --download
```

The SDK-neutral signing request now carries a closed, immutable metadata value.
Ordinary wallet transfers use empty transaction metadata. The only non-empty
shape is the exact four-string Android wallet-smoke metadata contract:

```json
{
  "evidence_role": "wallet-smoke",
  "route_governance_action_hash": "sha256:<64 lowercase hex>",
  "wallet_platform": "android",
  "wallet_commit": "<40 lowercase git hex>"
}
```

The wallet-side factory snapshots input, enforces the exact key set, and rejects
non-string, missing, extra, wrong-case, noncanonical, control-character,
Unicode-confusable, and all-zero sentinel values. Wallet-smoke metadata is
Nexus-only: construction requires `network=nexus` and
`chainId=sora:nexus:global`. The operator-only
`transferWalletSmokeEvidence` seam additionally requires the canonical SORA
Nexus Minamoto endpoint from `UniversalWalletRegistry.nexus`, then passes the
immutable value to the generic signer request. It cannot silently fall back to
Taira or an operator-supplied Torii endpoint, and rejects either route before
accessing the selected account or mnemonic root material.

The staged Java bridge is deliberately Taira-only and is not the Nexus metadata
serializer. It rejects every non-empty transaction metadata map before clock
access, Ed25519 key construction, signing, or submission, including the valid
Nexus wallet-smoke contract. Its Kotlin-consumer test pins the immutable
cross-language snapshot and that early rejection. The bridge never signs Nexus
metadata into a Taira transaction.

The pinned SDK's `JsonValue` is a Kotlin value class without a stable
Java-callable string factory. A reviewed Nexus codec adapter therefore remains
a production blocker; no reflective constructor is used by the Taira bridge.
Upstream must publish a reviewed Java-callable factory, or the Kotlin toolchain
and isolation design must be separately reviewed, before production DI can be
enabled. The explicit wallet-smoke request path does not enable production send:
production DI still selects `UnavailableIrohaTransferSigner`, Nexus remains
disabled by default, and the staged bridge remains outside the app runtime graph.

The deterministic release-tag fixture uses canonical asset definition
`61CtjvNd9T3THAR65GsMVHr82Bjc`; it is test data, not a production mapping
target. A 2026-07-11 read of the currently deployed Taira asset-definition
registry reported native XOR as `6TEAJqbb8oEPmLncoNiMRbLEK6tw`. Production
must resolve the authoritative live ID, precision, and fee policy at the
reviewed registry boundary. Neither identifier may be hard-coded as the
production answer.

The exact 565-byte Java golden decoded and re-encoded in the original local
native host check. Payload prehash and Ed25519 signature parity passed. Separate source
inspection at release-tag commit `4f8cfbdd17aa6a3b049e619f23ec02501e5297b6`
shows that the Rust entrypoint uses a variant-0 `u32`, minimal ULEB128 length,
and the bare signed transaction. Both paths produce
`2332d0004eb24d97fd965fe68f6f31b0e51339764b4dd80f3ea50a3b6f7e5003`,
which the staged bridge's independently reviewed compact hasher now matches.

The pinned Java SDK's `SignedTransactionHasher` is defective: it writes the
bare transaction length as a fixed little-endian `u64` and produces
`2b5e69a0a3d333756f4ac2a54bf7eaff88a2c87484d89e6e7da98abea659662d`.
Production bridge source is forbidden from importing that hasher, while tests
pin its wrong result so an accidental regression is visible. The local native
host's exact build provenance has not been demonstrated. Its match is
diagnostic evidence only; it is neither release-tag binary provenance,
deployed-device proof, nor a funded live Torii receipt. Live Taira receipt
parity remains a release blocker.

The independent standard-library verifier recomputes Blake2b-256 plus the
Iroha prehash marker from the shared 565-byte fixture. Its self-test covers 29
malformed, drifted, fixed-`u64`, and overlong cases plus 11 ULEB128 boundaries;
the same fixture is consumed by the Java golden test.

## Check a current SDK build separately

The corrected reference vector for SDK 3 uses compact framing around the
older bare signed envelope. Data models 4 and 5
use the external tag and compact **payload** as the transaction identity.
The Ed25519 signature covers the marked payload digest. Changing the signature
alone must invalidate authorization while preserving that identity.

On data model 5 the envelope ends with the authority's key. It is outside the
signature and the identity, and inside the size that a per-byte fee is charged for.

The app test `IrohaNativeTransferCodecTest` reproduces two public test fixtures.
The independent JDK 21 consumer `scripts/IrohaSdkWireParity.java` asks a candidate
SDK to build each transfer from the public keys, ledger identity, clock, amount
and fee. It compares payload bytes, versioned envelopes and both SDK entrypoint
hash methods, checks the signature with SunEC, and rejects malformed envelopes.
It operates entirely offline. An SDK writes one data model, so run it with
`taira` or `nexus` and an SDK of data model 4, or with `taira-reset` and one of
data model 5. The `taira-reset` run has not been done yet.

From the Android repository root, use a separately built and reviewed candidate
SDK runtime classpath in `SDK_CP` and the absolute directory containing its
matching host `connect_norito_bridge` in `IROHA_NATIVE_LIBRARY_PATH`. This
native validator is required for account admission in the current upstream
source. Keep the host library and SDK outside the app and staged bridge.

```bash
./gradlew :feature-irohaconnect-impl:testDebugUnitTest --tests '*IrohaNativeTransferCodecTest'
java -Djava.library.path="${IROHA_NATIVE_LIBRARY_PATH:?}" -cp "${SDK_CP:?}" scripts/IrohaSdkWireParity.java "${LEDGER:?taira, nexus or taira-reset}"
```

The SDK 3 release blocker stays in effect until a fixed publication and its
source, artifact, device and settlement evidence have been reviewed.

## Verify the Android app codec on an isolated emulator

Use JDK 21, Python 3.9 or later and an Android SDK with platform 36 and
platform tools in `ANDROID_HOME`. Build the debug APK in this checkout.
The probe checks Gradle lockfiles and verification metadata before using the
cached Android Gradle plugin compiler and runtime dependencies. Use a
disposable Android 16 emulator with airplane mode on, Wi-Fi disabled and no
default network. Supply its serial and AVD name explicitly. Choose a new
receipt file and retain it alongside the source and APK hashes.

```bash
./gradlew :app:assembleDebug
python3 -B scripts/test-iroha-android-wire.py
python3 -B scripts/check-iroha-android-wire.py \
  --serial "${EMULATOR_SERIAL:?}" --avd "${EMULATOR_AVD:?}" --output "${RECEIPT:?}"
```

The probe recomputes both intent hashes from the compact payload fields and
compares each public envelope byte for byte on the JVM, in the debug APK and
in an isolated R8 build of the codec. Both ART runs use the debug APK for
library dependencies. Each run checks the quoted fee, the frame size and
rejection of an altered proof, future creation time, expired approval, changed
fee, wrong ledger and wrong data model. The probe uses public signatures, checks copied hashes
and removes the scratch directory. It installs no packages and sends no
transactions.

The JSON receipt records the source revision, inputs, generated artifacts,
emulator build and results. This check covers the app codec only. SDK
qualification, full release app testing, signer review and live settlement
remain separate requirements.

## Enforced blocker

The machine-readable state is
`config/iroha-production-send-readiness.json`. The blocker code is
`android_staged_bridge_production_gates_required`. Run:

```bash
bash scripts/test-iroha-production-send-readiness-audit.sh
bash scripts/audit-iroha-production-send-readiness.sh
```

The audit fails if the manifest changes without review, Nexus becomes enabled
by default, the unavailable signer is replaced or bypassed, the staged SDK
leaks into production, a native/AAR binary is added, the bridge loses its
canonical asset/key/secret-risk guards, the negative signer tests disappear,
or this evidence loses its exact tag/digest/size markers.

Validating the upstream archive with
`check-iroha-mobile-sdk-release-assets.sh` proves artifact integrity only. It
does **not** make Iroha send production-ready.

## Remaining production blockers

- The release archive has no bundled LICENSE/NOTICE, SBOM, provenance, or
  `core-jvm` sources JAR, and the release tag is not cryptographically signed.
  Source/license/provenance publication and review remain required.
- The staged app codec checks the selected ledger's `xor#universal` alias,
  asset definition and precision at its pinned Torii endpoint. It resolves
  `root_fees_v1` and checks the reviewed charge limit. On data model 5 it also
  reads whether the ledger holds the sender's key (`controller.status` of
  `GET /v1/accounts/{id}`). An account's first transaction writes the key and
  pays 143 gas more, so its fee is 0.01715 XOR instead of 0.01, and the node
  refuses a lower limit. A production SDK adapter must pass the same live checks
  on device.
- The staged bridge uses Bouncy Castle's Ed25519 byte-array signing API. It
  clears the caller buffer immediately after taking a snapshot and wipes the
  working seed on every exit. The readiness audit rejects reintroducing the
  provider's private key wrapper. Provider scratch space, JVM copies and the
  full application signing lifecycle still need review.
- Production DI still uses `UnavailableIrohaTransferSigner`. A future wallet
  adapter must derive locally, pass canonical identifiers/amounts, compare the
  local source hash with Torii's receipt, and pass Android release R8/device
  tests.
- The pinned SDK has a confirmed fixed-`u64` transaction-hasher defect. The
  staged compact hasher matches inspected release-tag Rust framing and the
  original local native-host diagnostic, but the host binary's build provenance
  is unproven. A fixed upstream SDK must be published and reviewed, and the
  Android result must match a funded live Taira Torii receipt. The local
  diagnostic is not deployment or live-network evidence.
- The original Taira assessment recorded version `2.0.0-rc.2.0` at commit
  prefix `039af2d`. The staged SDK release tag points at
  `4f8cfbdd17aa6a3b049e619f23ec02501e5297b6`. Wire, hash, registry, and fee
  compatibility across that revision gap has not been proven.
- Nexus stays disabled, and neither network may be enabled for production send
  until funded Taira and Nexus broadcasts are independently recorded.
