# Changelog

All notable changes to this project will be documented in this file.

## 4.3.12 (248)

- Payments of TON tokens such as USD₮ carry enough Toncoin to be processed. Before, a USD₮ payment carried too little,
  so it could fail on the network.
- A wallet with less than 0.2 TON can send, and TON tokens with 18 decimals can be sent.
- A TON payment link keeps its memo, amount and token. The memo is shown before you approve, and the wallet asks for one
  when the recipient needs it.
- Solana tokens still load when the main Solana node refuses, and a token you hold can be sent while the list is not
  available. A failed update keeps the last known amount instead of showing zero.
- The wallet says why a Solana token cannot be sent when the token's own rules do not allow it.
- Bitcoin balance and history use another service when one refuses, and longer histories load in full.

## 4.3.12 (247)

- Review the signing permissions each app requests on each network when connecting with WalletConnect.
- If an older connection has incomplete permissions, disconnect and connect again before signing.

## 4.3.11 (246)

- Buy lists supported assets and lets you copy the full wallet address before opening MoonPay.
- Receive shows the new Fearless badge in payment QR codes.
- SORA Taira Testnet works again. The network is back on its ledger from before 22 December 2026, so the wallet shows
  its earlier Taira address (`testuﾛ1…`) again. Your words and other addresses are the same.
- Approve a transfer of XOR from Taira to TON Testnet that test.tonswap.org asks for with Iroha Connect. The wallet shows
  the amount, the TON recipient and the route revision, and refuses every other bridge route.

## 4.3.11 (245)

- Wallet details list Bitcoin, Solana and SORA Nexus accounts with the wallet's other accounts. They were shown under
  "Accounts with a changed secret", although the wallet's own recovery phrase restores them.

## 4.3.11 (244)

- When the result of a payment is unknown, the wallet checks with the network before it signs another one from the same
  account, and tells you when the earlier payment may have gone through.
- Cancel an Ethereum send that is stuck and holds the account.
- A Bitcoin payment that never reached the network, or can never confirm, no longer blocks later Bitcoin payments.
- Every TON transfer expires, including a wallet's first one, so an old signed transfer cannot be sent again later.
- Changing the PIN or the fingerprint unlock survives an interruption, and a PIN attempt counts before it is checked.
- SORA Taira Testnet works again after its restart on 22 December 2026. Your Taira address is new; your words and other
  addresses are the same. An address from before the restart is refused as a recipient.
- A backup holds only the wallet's own accounts, and is refused when the wallet's Ethereum key is missing.
- Amount fields accept only the decimals an asset can send, and the confirmation shows the exact amount.

## 4.3.11 (243)

- Choose TON Mainnet or TON Testnet and keep that network selected when you reopen your wallet.
- Testnet balances and history stay separate from mainnet. Test tokens do not contribute to your wallet value.
- Choose Testnet when connecting to a TON app. Existing connections stay on mainnet.
- Mainnet transfers now reject testnet-only addresses.
- Bitcoin can pay legacy (P2PKH), P2SH, native SegWit (P2WPKH, P2WSH) and Taproot addresses, with fees, dust checks
  and Send Max worked out for the recipient. Receive can share a BIP21 payment request for an amount.
- Bitcoin balances and history cover every used receive and change address, and wrapped SegWit (BIP49) accounts can be
  recovered.
- Solana sends Token-2022 tokens without extensions and checks the mint and token accounts before quoting and signing.
  Solana history reads finalized transactions.
- SORA Taira Testnet and SORA Minamoto Mainnet show balances, Receive and history. Native SORA sends stay paused.
- Ethereum, WalletConnect and Polkaswap transactions that were interrupted can be checked after a restart without
  sending them again.
- Pendulum transactions are signed with the network's metadata hash.
- Refreshed and verified network node lists.

## 4.3.10 (242)

- The app no longer closes at start on screens where the launch animation's size rounds down, such as an unfolded
  Galaxy Z Fold3 (1768 px wide) and 2000 px wide tablets.
- The wallet home's sky card can no longer hit the same rounding fault.

## 4.3.9 (241)

- Google Play can offer the wallet to compatible devices with a landscape-only display.

## 4.3.8 (240)

- Send no longer crashes when you enter an Ethereum, BNB Chain or other EVM recipient.
- Wallets that hold only an Ethereum account open their home screen again.
- TON Connect waits for its network instead of closing the app when that network is missing from the local list.
- The NFT list skips a network that has left the local list instead of closing the app.
- A TON-only wallet opens its home screen before the asset list has loaded.

## 4.3.7 (239)

- Switch node opens the selected network from the chain accounts sheet. Back returns to the previous screen.

## 4.3.6 (238)

- The wallet home now has one searchable asset list with network filters saved per wallet.
- Receive keeps its selected network subscribed for incoming deposits, and balance updates recover more reliably.
- A rapid connection loss now restores the “Connecting…” banner instead of leaving a stale “Connected” message.
- Liquidity removal respects each asset's decimal precision, and unbond fee reviews update together with the reviewed transaction.
- Includes the latest NFT paging and wallet presentation fixes and a signed Liberland fallback node configuration.
- Database schema 84, stored account identities and encrypted wallet records are preserved.

## 4.3.5 (237)

- The Yatagarasu crow now appears on the app icon, welcome screen, PIN screen and wallet home.
- The animated launch leads into the wallet. The home screen adds sunset artwork behind the balance.
- Settings now lets you change the sound and haptic feedback for transfers.
- Includes all of 4.3.4’s crash fixes.

## 4.3.4 (236)

Fixes for the crashes Google Play reported on 12 November 2026 (28 crash clusters over 28 days). Most came from
4.2.0 (229), which most devices still run. 4.3.3 already fixed the largest: the Send network list query,
Java-WebSocket's ping timer, missing Staking constants, the NFT grid and Manage assets row keys, Google Drive
sign-in and parachain staking. 4.3.4 fixes what 4.3.3 still had:

- Fixed: the transaction history closed the app when a later page repeated a transaction already shown (a pending
  transfer that completed, two token transfers in one transaction). One row per transaction now, the newest copy.
  Viction history used the transaction's index within its block as its id, so transfers in different blocks
  collided; it uses the hash.
- Fixed: the asset page closed the app when its history panel could not find the network (`getChain` gives up
  after 60 seconds); the panel shows the history error instead.
- Fixed: Japanese "Manage assets" group rows and Indonesian staking pages (hours) asked for two numbers where the
  app passes one, and Turkish "+ n others" used `%i`, which Java does not know. A test now formats every
  translation with the English text's arguments.
- Fixed: Select reward destination and Confirm payout closed the app when the network stored a destination this
  runtime cannot read (`None`); the destination row stays empty and an error is shown.
- Fixed: an NFT gallery listing the same token or contract twice closed the app.
- Fixed: a second wallet screen opening before the first one closed left the app without navigation, so the next
  tap closed it (229: Welcome > Import). The navigator is now cleared only by the screen that owns it.
- Fixed: choosing a JSON file to import closed the app when the picker returned no file or answered another request.
- Fixed: the home and staking pages' controller-account warning closed the app when one network failed to answer.
- The TON wallet code is parsed before any wallet scan can start, closing the last window of the 229 start-up ANR.

## 4.3.3 (235)

- The sun-lit wallet introduced in 4.3.3 shipped with the winged-sun mark. The subsequent Yatagarasu design first ships in 4.3.5. In that design, the three-legged crow crest is the
  launcher icon, the in-app mark, the default wallet avatar and the QR centre mark; full-page
  screens (PIN, welcome, onboarding, About, launch art) show the crest over the FEARLESS
  wordmark. The welcome page shows the animated crow, and a tap plays its call.
- The remaining surfaces follow the design: recovery, Manage assets, pickers, unavailable
  notices, signing, the recovery phrase, staking, and a new Appearance page in Settings.
  Cards, buttons, input wells, sheets and the bottom bar are lit from one key light.
- Wallet home: the badge is the sun of a new hero, its ring follows the real asset loading,
  the total rolls when it changes, and Send, Receive, Buy and Swap are round actions; Receive
  and Buy pick an asset first. The whole home scrolls as one page at every text size.
- PIN: the keypad is raised, dots fill from the lit side, a wrong PIN shakes twice, and the
  last keypad row stays reachable at 320 dp and 200% text.
- History rows, asset details, Receive, Send and Settings follow the new surfaces. Signing and
  recovery-phrase sheets animate nothing beyond press feedback.
- Launch: the black flash between the system splash and the wallet is gone (night mode is set
  before any Activity exists), and the launch art no longer hops when the wallet takes over.
- Pages run to the bottom edge behind a transparent navigation bar and fade out above the
  bottom bar instead of ending in a straight line.
- Fixed: money shows its currency symbol again ($0.09, not usd0.09).
- Fixed: Settings > Manage assets crashed when scrolled, and the home showed one token of
  a pair that shares a currency id (Acala's tDOT and GLMR, Karura's RMRK and taiKSM,
  Bifrost's vKSM and vsKSM). Each token now has its own row.
- Fixed: Start staking for a pool crashed on every open.
- Fixed: system Back in the liquidity pools and NFT sheets goes back a page instead of
  sticking on Loading.
- Fixed: on Android 13 and later system Back closes the sheets it only pushed down (Send
  confirmation, pool and validator staking sheets, wallet score, error sheets and others).
  A confirmation being submitted stays open; Back on a dApp request declines it.
- Fixed: closing the success sheet after a WalletConnect signature no longer shows the
  answered request again, and a message signature says "Message signed".
- Fixed: a new wallet no longer says "No assets were found" while balances it counts are
  still unread.
- Fixed: the first balance scan opens EVM network connections and waits for their clients.
  Unreachable networks still show an unknown balance rather than zero.
- Fixed: the PIN recovery warning no longer flashes during a normal cold start.
- Fixed: TON signing and pairing open from the wallet tabs, and Google backup reaches its
  password screen after the required PIN check.
- Wallet avatars are whole and centred, and sheets are opaque with rounded tops.
- The database schema stays 84. Keys, the PIN envelope and stored asset identities are
  unchanged; this release includes presentation, navigation and balance-read fixes.

## 4.3.2 (234)

- Security: biometric unlock is tied to the PIN. The PIN is sealed to an Android
  Keystore key that only a strong biometric opens and that a newly enrolled
  fingerprint or face destroys; exports, recovery and PIN changes take the PIN
  itself. After a biometric change, biometric unlock turns off until the next
  PIN entry offers it again.
- Security: the PIN is part of the encryption of every recovery phrase, seed,
  private key and keystore JSON. Existing wallets are sealed after the first PIN
  entry on 4.3.2. "Forgot PIN?" restores access with any one wallet backup.
- Security: a locked wallet signs and approves nothing. WalletConnect and TON
  Connect requests wait for the PIN and open only once the wallet screens are up;
  a request held while the app was closed no longer crashes it at start.
- Security: Polkadot transactions are signed with the network's metadata hash
  where the network checks it, so a node serving false metadata cannot change the
  call that is signed; dApp transactions that name a metadata hash are signed only
  for the network's own hash. Remote configuration is used only when an
  Ed25519-signed manifest lists it.
- Security: copied secrets are marked sensitive and cleared after a minute;
  retained wallet data is no longer shared to other apps as plain text. Secret
  screens ignore touches through other apps' windows, hide their overlays and, on
  Android 14+, are hidden from accessibility services that are not screen
  readers. Derivation paths and import fields stay out of keyboard learning.
- Backup: backing up an existing wallet to Google Drive asks for the PIN, and new
  backup passwords must be strong (12+ characters of three kinds, or 16+). Old
  backups open with their old passwords.
- Open source only: WalletConnect v2 (with Verify), Google Drive sign-in, TON keys
  and the sr25519 library are built in this repository. The Reown SDK, Google Play
  services, Google sign-in, Play Integrity, Firebase, SpongyCastle, EdDSA-Java,
  curve25519-kotlin, libsodium and the prebuilt polkaj jar are gone: the release
  has 308 libraries instead of 441, none older than in 4.3.1.
- Fix: jetton transfers carry a random query_id instead of 0.
- Fix: closing a network connection can no longer close the app when its last
  request finishes at the same moment.
- Fix: opening Export wallet no longer jumps to a Google sign-in in the browser or
  forgets the Drive sign-in; "Backup to Google" signs in when tapped. Bitcoin, Solana
  and Iroha accounts, which the wallet's phrase restores, no longer raise the
  "replaced key pair" warning. Checking a wallet's secrets for these screens no
  longer runs on the main thread, where it could freeze the app.
- Upgrade: keys are unchanged; dApps connected with 4.3.1 stay connected; Google
  Drive needs one new sign-in in the browser.

## 4.3.1

- Staking: Polkadot and Kusama staking returns on their Asset Hubs, where the
  stake moved: bond, nominate, bond more, unbond, rebond, withdraw, reward
  destination, paged payouts, slash warnings and nomination pools. The
  unbonding period follows the account (fast unbonding for nominators the
  runtime does not slash), and estimated rewards come from the eras the Hub
  actually paid. Payouts are offered from the Manage menu on the Hubs, only
  from validators that are still bonded. A DOT or KSM choice saved before the upgrade opens its Hub when the
  wallet uses the same account on the relay and the Hub.
- Staking: enabled by the catalogue value `"staking": "assetHub"` on the Hub
  native assets, which 4.3.0 ignores; relays never offer staking again.
- Signing: every signed extension is checked against the runtime's portable
  metadata; an unknown one is accepted only when it takes no bytes.
- Validators: the validator search keeps its catalogue and selection bound to
  the network and account it was opened for, and recovers after a failed load.
  The validator choice screens offer a retry when the validator list cannot be
  loaded instead of closing the app, Redeem waits for a successful ledger
  refresh instead of closing the app when it fails, and the staking balance
  screen offers a retry when its unbonding list cannot be read. A Hub active
  era that cannot be read no longer closes the staking screens, and the
  Current Validators and pool Selected Validators lists offer a retry when
  they cannot be read. A minimum stake that cannot be read yet is shown as
  loading or offers a retry instead of closing the app.
- Accounts: a network-account JSON export reads the wallet once, and an
  Ethereum export never carries the Substrate seed.

## 4.3.0

- Networks: remove 40 networks that stopped producing blocks or have no
  reachable node (among them Moonbeam, Moonriver, Polygon zkEVM, Polkadex,
  KILT, Phala, Centrifuge, Interlay and both SORA parachains) and every
  disabled catalog entry. Wallet rows for a removed network stay on the device.
- Staking: remove relay-chain staking, nomination pools and crowdloans from
  Polkadot, Kusama and Westend, which hold no staking state since the Asset
  Hub migration. Legacy crowdloan recovery remains.
- Code: remove the unreachable crowdloan contribution screens and partner
  integrations.
- History: drop indexers that no longer answer; those networks show history
  as unsupported.
- Nodes: drop dead and misconfigured nodes, fail over from an unreachable
  Substrate node while Auto select is on, and follow Dwellir's host move.
- Security: port the build 231 signing, secret-screen, backup-exclusion and
  dependency fixes, harden WalletConnect signing and cross-chain
  configuration, and add remote kill switches for dApp signing.
- Sends: bind a send to the reviewed account before signing, and never report
  a transfer the network accepted as failed, so it cannot be sent twice.
- Ethereum: tip the node's priority fee in EIP-1559 transfers instead of paying
  the whole fee cap, and estimate the fee for the amount being sent.
- Backups: encrypt Google backups with the confirmed password, back up the
  wallet and derivation paths the user reviewed, and keep a wallet marked
  unbacked when only an added account's phrase was confirmed.
- WalletConnect: check the dApp-signing pause again after every wait.
- Staking: show the network chooser when the saved choice is no longer
  offered, and compute payouts in exact integer arithmetic.
- Dependencies: Guava 33.7.2 (CVE-2026-102554).

## 4.2.0

- Wallet safety: replace destructive database fallback with a complete,
  fail-closed Room migration path and bounded recovery for incompatible legacy
  wallet records.
- Startup recovery: distinguish retryable secure-storage failures, permanent
  key loss, database failures, and restart-required state before PIN, export,
  signing, or the wallet UI can open.
- Lifecycle stability: discard incompatible saved fragment state at the wallet
  gate and restore security/export warnings through FragmentManager-safe
  constructors.
- WalletConnect stability: defer Reown delegate registration until both clients
  are ready, retry partial initialization safely, and keep startup, session
  lookups, pairing, and actions nonfatal when the optional SDK is unavailable.
- Release safety: add an isolated, source-bound Internal App Sharing candidate
  lane with zero-copy Firebase input, external one-run signing, and adversarial
  artifact verification.
- Transfers: reject Bitcoin and Solana amounts outside the signed 64-bit range
  before any network or broadcast call.

## 4.2.0‑beta.1

- TON: public features available (send/receive, details, explorers)
- Providers: Coinbase provider added; new price service; remote asset sync service
- WalletConnect: migrate integrations to Reown SDK
- Platform: Android toolchain upgrades to meet Play requirements
- CI/CD: NDK r28; native libs verification; Polkadot alignment printing; Jenkins stability
- Fixes: banner closing (FLW‑5177); Ethereum recipient validation; confirmation/warnings UX; UI tweaks
