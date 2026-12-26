#!/usr/bin/env bash
set -euo pipefail

ROOT="${1:-$(cd "$(dirname "$0")/.." && pwd)}"

fail() {
  echo "[moonpay-client-policy][error] $*" >&2
  exit 1
}

require_file() {
  [[ -f "$ROOT/$1" ]] || fail "Required policy input is missing: $1"
}

is_android_policy_input() {
  local path="$1"

  case "$path" in
    third_party/*|*/build/*|.gradle/*|.git/*|node_modules/*)
      return 1
      ;;
    */src/test/*|*/src/androidTest/*|*/src/testFixtures/*)
      return 1
      ;;
    scripts/verify-android-moonpay-client-secret-policy.sh|\
      scripts/test-android-moonpay-client-secret-policy.sh)
      return 1
      ;;
    .github/workflows/*.yml|.github/workflows/*.yaml|\
      scripts/*.sh|\
      build.gradle|build.gradle.kts|settings.gradle|settings.gradle.kts|\
      gradle.properties|*.gradle|*.gradle.kts|*.properties|*.toml|\
      buildSrc/*|gradle/*|versioning/*|config/*|*/src/*)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

scan_forbidden_pattern() {
  local description="$1"
  local pattern="$2"
  local scope="${3:-all}"
  local exact_pinned_path="${4:-}"
  local path
  local found=false

  for path in "${policy_inputs[@]}"; do
    # The source-pinned passkey HKDF candidate needs HmacSHA256 but has no MoonPay
    # signing role. The complete source bytes are pinned below. Other checks
    # still scan it, including MoonPay secret identifiers and obfuscation.
    [[ "$path" == "$exact_pinned_path" && -n "$exact_pinned_path" ]] && continue
    [[ "$scope" == "text" && "$path" == "$pinned_runtime_hmac_path" ]] && continue
    [[ "$scope" == "text" && "$path" == "$pinned_file_backup_path" ]] && continue
    if [[ "$scope" == "text" ]] &&
      LC_ALL=C grep -IiqE "$pattern" "$ROOT/$path"; then
      echo "[moonpay-client-policy][error] forbidden $description in $path" >&2
      found=true
    elif [[ "$scope" == "all" ]] &&
      LC_ALL=C grep -aiqE "$pattern" "$ROOT/$path"; then
      echo "[moonpay-client-policy][error] forbidden $description in $path" >&2
      found=true
    fi
  done

  [[ "$found" == "false" ]] ||
    fail "MoonPay client signing material must remain absent."
}

scan_forbidden_obfuscated_pattern() {
  local description="$1"
  local pattern="$2"
  local path
  local found=false

  for path in "${policy_inputs[@]}"; do
    [[ "$path" == "$provider_path" ]] && continue

    if [[ "$path" == "feature-wallet-impl/build.gradle" ]]; then
      if LC_ALL=C sed -E \
        '/^[[:space:]]*buildConfigField "String", "MOONPAY_PUBLIC_KEY", readOptionalSecretInQuotes\("MOONPAY_(TEST|PRODUCTION)_PUBLIC_KEY"\)[[:space:]]*$/d' \
        "$ROOT/$path" |
        LC_ALL=C grep -aiE "$pattern" >/dev/null; then
        echo "[moonpay-client-policy][error] forbidden $description in $path" >&2
        found=true
      fi
    elif [[ "$path" == .github/workflows/* ]]; then
      if LC_ALL=C sed '/android-moonpay-client-secret-policy\.sh/d' \
        "$ROOT/$path" |
        LC_ALL=C grep -aiE "$pattern" >/dev/null; then
        echo "[moonpay-client-policy][error] forbidden $description in $path" >&2
        found=true
      fi
    elif LC_ALL=C grep -aiqE "$pattern" "$ROOT/$path"; then
      echo "[moonpay-client-policy][error] forbidden $description in $path" >&2
      found=true
    fi
  done

  [[ "$found" == "false" ]] ||
    fail "MoonPay client signing material must remain absent."
}

hash_stdin() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum | awk '{print $1}'
  else
    shasum -a 256 | awk '{print $1}'
  fi
}

require_file "feature-wallet-impl/build.gradle"
require_file "feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/di/WalletFeatureModule.kt"
require_file "feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/data/buyToken/MoonPayProvider.kt"
require_file "common/src/main/java/jp/co/soramitsu/common/utils/CryptoUtils.kt"
pinned_prf_wrapper_path="core-backup/src/main/java/jp/co/soramitsu/backup/passkey/PasskeyBackupCredentialKeyWrapper.kt"
require_file "$pinned_prf_wrapper_path"
pinned_runtime_hmac_path="runtime-utils/src/main/java/jp/co/soramitsu/fearless_utils/encrypt/Ext.kt"
require_file "$pinned_runtime_hmac_path"
pinned_file_backup_path="core-backup/src/main/java/jp/co/soramitsu/backup/file/WalletBackupFile.kt"
require_file "$pinned_file_backup_path"

git -C "$ROOT" rev-parse --is-inside-work-tree >/dev/null 2>&1 ||
  fail "The policy root must be a Git worktree so only tracked inputs are audited."

provider_path="feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/data/buyToken/MoonPayProvider.kt"
provider_sha256="$(hash_stdin < "$ROOT/$provider_path")"
# Re-pinned for coverage bug #17 (1251c180c): the redirect may also be exactly ExternalProvider.REDIRECT_URL_BASE
# (fearless://buy-success). The widget URL stays unsigned, with the publishable key only and no walletAddress.
# Re-pinned for the EEA purchase check before checkout. The URL builder and key handling are unchanged.
[[ "$provider_sha256" == \
  "771555d969751462c06ac99e243fceab29f6223b1721bdbaa633d80a2aa3f4d9" ]] ||
  fail "$provider_path differs from the reviewed publishable-key/manual-wallet implementation."
# Re-pinned for FPBKGEN2 (05b432b9d): the record no longer stores its context, and the HKDF info and AAD domains are v2.
# HMAC still derives only the passkey key-encryption key.
pinned_prf_wrapper_sha256="$(hash_stdin < "$ROOT/$pinned_prf_wrapper_path")"
[[ "$pinned_prf_wrapper_sha256" == \
  "6a5a7f05009ae082730f9621df2e6a72558372c5290f4db496247b18746a4067" ]] ||
  fail "$pinned_prf_wrapper_path differs from the exact pinned client-side passkey HKDF candidate."

# The unchanged imported byte-array crypto API has no MoonPay role. Only its
# exact reviewed bytes may bypass the generic HMAC spelling check.
[[ "$(hash_stdin < "$ROOT/$pinned_runtime_hmac_path")" == "5a4af026fb2674bdcf1f8a71330c102b7f01fed295d6aaf4828faae9d764c3a6" ]] ||
  fail "$pinned_runtime_hmac_path differs from the exact reviewed runtime crypto import."

# The wallet backup file derives its own encryption key from the user's passphrase or
# YubiKey (PBKDF2 and HKDF). It has no MoonPay role, and is exempt only at these bytes.
[[ "$(hash_stdin < "$ROOT/$pinned_file_backup_path")" == "7432f5235adfcc7c205ac153e5163ac9ccab93b0c396b4b1c5fdc1e8b81ce75b" ]] ||
  fail "$pinned_file_backup_path differs from the exact reviewed backup key derivation."

policy_inputs=()
while IFS= read -r -d '' path; do
  is_android_policy_input "$path" || continue
  [[ -e "$ROOT/$path" || -L "$ROOT/$path" ]] || continue
  [[ -f "$ROOT/$path" && ! -L "$ROOT/$path" ]] ||
    fail "Tracked Android policy input is missing or unsafe: $path"
  policy_inputs+=("$path")
done < <(git -C "$ROOT" ls-files -z)

(( ${#policy_inputs[@]} > 0 )) ||
  fail "No tracked Android source, build, script, or workflow inputs were found."

scan_forbidden_pattern \
  "MoonPay signing-credential identifier" \
  'MOONPAY_([A-Z0-9_]*_)?(SECRET|API_SECRET|PRIVATE_KEY|SIGNING_KEY|HMAC_KEY)|moonpay[A-Za-z0-9_]*(Secret|PrivateKey|SigningKey|HmacKey|Signer)|((Secret|PrivateKey|SigningKey|HmacKey|Signer)[A-Za-z0-9_]*)moonpay'

scan_forbidden_pattern \
  "MoonPay client signing operation" \
  'moonpay[A-Za-z0-9_]*(hmac|signature|private|secret|sign|signer|signing)|((hmac|signature|private|secret|sign|signer|signing)[A-Za-z0-9_]*)moonpay'

scan_forbidden_pattern \
  "generic HMAC helper formerly used by MoonPay" \
  'fun[[:space:]]+String\.hmacSHA256|HmacSHA256' \
  text \
  "$pinned_prf_wrapper_path"

scan_forbidden_obfuscated_pattern \
  "split or encoded MoonPay client signer" \
  'm[^[:alnum:]]*o[^[:alnum:]]*o[^[:alnum:]]*n[^[:alnum:]]*p[^[:alnum:]]*a[^[:alnum:]]*y.{0,160}(s[^[:alnum:]]*e[^[:alnum:]]*c[^[:alnum:]]*r[^[:alnum:]]*e[^[:alnum:]]*t|p[^[:alnum:]]*r[^[:alnum:]]*i[^[:alnum:]]*v[^[:alnum:]]*a[^[:alnum:]]*t[^[:alnum:]]*e|h[^[:alnum:]]*m[^[:alnum:]]*a[^[:alnum:]]*c|s[^[:alnum:]]*i[^[:alnum:]]*g[^[:alnum:]]*n)|bW9vbnBheQ|TU9PTlBBWQ|6[dD]6[fF]6[fF]6[eE]7[0P]6[1A]7[9Y]|SG1hY1NIQTI1Ng'

wallet_module="$ROOT/feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/di/WalletFeatureModule.kt"
provider_dir="feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/data/buyToken"
expected_provider_files="$(
  printf '%s\n' \
    "$provider_dir/CoinbaseProvider.kt" \
    "$provider_dir/ExternalProvider.kt" \
    "$provider_dir/MoonPayProvider.kt" \
    "$provider_dir/RampProvider.kt"
)"
actual_provider_files="$(
  while IFS= read -r provider_file; do
    [[ -f "$ROOT/$provider_file" && ! -L "$ROOT/$provider_file" ]] &&
      printf '%s\n' "$provider_file"
  done < <(git -C "$ROOT" ls-files "$provider_dir") |
    LC_ALL=C sort
)"
[[ "$actual_provider_files" == "$expected_provider_files" ]] ||
  fail "The buy-provider implementation inventory differs from the exact approved set."

provider_block="$(
  awk '
    /fun provideBuyTokenIntegration\(\)/ { capture=1 }
    capture { print }
    capture && /^    }$/ { exit }
  ' "$wallet_module"
)"
[[ -n "$provider_block" ]] ||
  fail "The exact buy-provider registry block is missing."
provider_block_sha256="$(
  printf '%s' "$provider_block" |
    LC_ALL=C tr -d '[:space:]' |
    hash_stdin
)"
# Re-pinned when Ramp left the list (it rejects the app's host token) and again when Coinbase did (its page needs a
# sessionToken that only a server can request). Both files stay approved; registering either needs a new review.
# Re-pinned again when the list began to leave MoonPay out of a build that has no publishable key: MoonPay's link
# cannot be built without one. The key check is part of the pinned block, so taking it out needs a new review.
[[ "$provider_block_sha256" == \
  "556c59aa314645893a0f73df5f682cc25c1094875033f48d72e4bd61c9d25819" ]] ||
  fail "The buy-provider registry differs from the exact MoonPay-only list with its key check."

echo \
  "[moonpay-client-policy] PASS: the exact reviewed public MoonPay flow and ${#policy_inputs[@]} tracked shipping source/build/workflow inputs contain no client signing material."
