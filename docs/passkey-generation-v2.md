# Immutable passkey backup generation v2

`FPBKGEN2` replaces [`FPBKGEN1`](passkey-generation-v1.md) and its
`FPBKWRP1` wrapper. Version 1 wrote three
values in the clear: the Google account name (an email address), the wallet ID
and the server storage key. The server derives the storage key as
`storage:` + base64url(SHA-256(walletId ‖ 0x00 ‖ lowercase(accountName))). So
anyone holding a copy of a v1 file could read the email directly, or test
guesses against the storage key.

Version 2 removes all three values from the bytes:

- The account name is in no byte and no cryptographic binding.
- The storage key and wallet ID are bound by the envelope AAD and the wrapper
  context, but they are not stored.
- A reader takes them from its authenticated owner head
  (`expectedWallet`), the same place it already takes the generation context
  and digest.

Passkey backup is disabled in both apps
(`PASSKEY_BACKUP_ENABLED = false` on Android,
`isPasskeyBackupEnabled = false` on iOS). No user has a v1 generation, so v2
refuses v1 files and has no upgrade path.

## Generation file

Integers are big-endian. Text is UTF-8 with a `uint32` byte-length prefix.

| Field, in byte order | Encoding and constraint |
| --- | --- |
| Magic, version | ASCII `FPBKGEN2`, then `uint32(2)` |
| Context | Owner subject, backup namespace, generation ID, parent revision, parent digest marker and digest, key epoch, Google account binding. All are unchanged from v1. |
| Creation time | `uint64` milliseconds |
| Envelope schema | `uint32(1)` |
| Encrypted envelope | Length-prefixed `FPBKAEAD` bytes |
| Wrappers | `uint32` count from 1 through 32. Each entry is a length-prefixed credential ID, then a length-prefixed `FPBKWRP2` record of exactly 136 bytes. Entries are in strictly increasing credential-ID order. |

The file contains no storage key, wallet ID or account name. No trailing bytes
are allowed. The file is at most 512 KiB.

## Envelope AAD

```
ASCII "FPBKAAD2" | uint32 schema | uint64 createdAtMillis
  | text storageKey | text walletId
```

## Wrapper

The wrapper context is built by the reader and is never stored:

```
ASCII "FPBKWRAP2" | uint32(2) | text rpId "fearlesswallet.io" | text ownerSubject
  | text storageKey | text walletId | uint64 createdAtMillis | uint32 schema
  | text credentialId | uint64 keyEpoch
```

The key derivation and wrapping are:

```
PRK = HMAC-SHA256(hkdfSalt, prfOutput)
KEK = HMAC-SHA256(PRK, "FPBK-PRF-KEK-v2" ‖ context ‖ prfSalt ‖ 0x01)
AAD = "FPBK-WRAP-AAD-v2" ‖ context ‖ prfSalt ‖ hkdfSalt
record = "FPBKWRP2" | uint32(2) | prfSalt[32] | hkdfSalt[32] | nonce[12] | AES-256-GCM(KEK, backupKey)[48]
```

## Reading

`decode(bytes, expectedContext, expectedSha256, expectedWallet)` does the
following:

1. Checks the digest and the exact layout.
2. Rebuilds the envelope metadata from `expectedWallet` and the stored creation
   time and schema.
3. Rebuilds each wrapper's context.

A wrong storage key or wallet ID still parses. It then fails at key unwrap and
at envelope decryption, before any plaintext reaches the wallet verifier.

The local journal checks layout and digest with
`requireCanonical(bytes, expectedContext, expectedSha256)`, which needs no
wallet.

## Still visible in a copy

A copy of the file still shows:

- the random owner, namespace and generation IDs;
- the parent revision and key epoch;
- the creation time;
- the credential IDs;
- the salts, nonces and ciphertexts;
- the Google account binding.

The binding is SHA-256 of a domain string and the stable Google subject. If
someone already knows a subject, the binding lets them confirm it; it never
reveals an email.

## Vector

The vector comes from an independent Node writer (`formal/supplements/generation-file-v2/vector.mjs`
in the Fearless workspace). It first rebuilds the committed v1 vector byte
for byte, then writes the v2 vector:

- 527 bytes;
- SHA-256 `ca21af5ce35bba33ed6b523dfafc0b9b5f28a04391727c037c3f25773066b36b`;
- wrapper record SHA-256 `bdb20b73eaff40af14e544951eb0a15419fcba375a6555a5f916af3915225f2a`.

Both apps load the same [`passkey-generation-v2.json`](../core-backup/src/test/resources/passkey-generation-v2.json). All of its values are
synthetic test data.
