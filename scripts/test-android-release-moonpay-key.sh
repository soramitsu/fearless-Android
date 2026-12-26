#!/usr/bin/env bash
set -euo pipefail

# The wallet registers MoonPay only when the build has its publishable key, so a release artifact must not be
# built without MOONPAY_PRODUCTION_PUBLIC_KEY, nor with a value that is not a live publishable key (pk_live_...).
# These cases resolve real task graphs as dry runs: the release bundle stops before any task runs when the key
# is missing, a placeholder, a test key or another kind of key. Debug builds and the release unit tests do not stop.

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$ROOT_DIR/build/test-tmp"
tmp_dir="$(
  mktemp -d "$ROOT_DIR/build/test-tmp/android-release-moonpay-key.XXXXXX"
)"
trap 'rm -rf "$tmp_dir"' EXIT

fail() {
  echo "[android-release-moonpay-key-test][error] $*" >&2
  exit 1
}

require_text() {
  local path="$1"
  local text="$2"
  grep -Fq -- "$text" "$path" ||
    fail "$path is missing required MoonPay key contract text: $text"
}

expect_success() {
  local label="$1"
  shift
  local output="$tmp_dir/success-$positive_count.log"

  "$@" > "$output" 2>&1 || {
    sed -n '1,180p' "$output" >&2
    fail "$label was refused"
  }
  if grep -Fq -e "$key_diagnostic" -e "$kind_diagnostic" "$output"; then
    fail "$label printed a key diagnostic"
  fi
  positive_count=$((positive_count + 1))
}

# expect_failure <label> <text the refusal must hold> <second text, or ""> <command...>
expect_failure() {
  local label="$1"
  local expected="$2"
  local expected_kind="$3"
  shift 3
  local output="$tmp_dir/failure-$negative_count.log"

  if "$@" > "$output" 2>&1; then
    fail "$label unexpectedly succeeded"
  fi
  grep -Fq "$expected" "$output" || {
    sed -n '1,180p' "$output" >&2
    fail "$label omitted its fail-closed diagnostic"
  }
  if [[ -n "$expected_kind" ]]; then
    grep -Fq "$expected_kind" "$output" ||
      fail "$label did not say what the value looks like: $expected_kind"
  fi
  if grep -Fq "$refused_value_marker" "$output"; then
    fail "$label printed the refused value"
  fi
  negative_count=$((negative_count + 1))
}

cd "$ROOT_DIR"

wallet_module="feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/di/WalletFeatureModule.kt"
key_diagnostic="MOONPAY_PRODUCTION_PUBLIC_KEY is required whenever the resolved task graph can produce a"
kind_diagnostic="MOONPAY_PRODUCTION_PUBLIC_KEY must be a live publishable key (pk_live_...) whenever the"
# Every refused value below holds this text, and no refusal may print it.
refused_value_marker="refused_value_marker"

# The app half of the rule: without a key the provider is not registered, so nothing can ask for its link.
require_text "$wallet_module" \
  ').takeIf { BuildConfig.MOONPAY_PUBLIC_KEY.isNotBlank() }.orEmpty()'
# The build half: debug reads the test key, release the production key, and the release guard reads the
# value that the release variant compiles in.
require_text feature-wallet-impl/build.gradle \
  '("MOONPAY_TEST_PUBLIC_KEY")'
require_text feature-wallet-impl/build.gradle \
  '("MOONPAY_PRODUCTION_PUBLIC_KEY")'
require_text app/build.gradle \
  '.buildConfigFields["MOONPAY_PUBLIC_KEY"]?.value?.toString()'
require_text app/build.gradle \
  "$key_diagnostic"
require_text app/build.gradle \
  "release artifact: without it the app would offer no Buy."
require_text app/build.gradle \
  "$kind_diagnostic"
require_text app/build.gradle \
  'def liveKey = releaseBuyKey ==~ /pk_live_[^\s"\\\p{Cntrl}]+/ && releaseBuyKey.length() <= 256'
require_text app/build.gradle \
  '        validateReleaseBuyKey()'
# The workflow stubs must stay non-blank, or the guard would stop every release task graph there.
require_text .github/workflows/android-ci.yml \
  "MOONPAY_TEST_PUBLIC_KEY: pk_test_ci_stub"
require_text .github/workflows/android-ci.yml \
  "MOONPAY_PRODUCTION_PUBLIC_KEY: pk_live_ci_stub"

# Gradle reads local.properties before the environment, so a key set there would hide every case below.
if [[ -f local.properties ]] &&
  grep -Eq '^[[:space:]]*MOONPAY_(TEST|PRODUCTION)_PUBLIC_KEY[[:space:]]*[=:]' local.properties; then
  fail "local.properties sets a MoonPay key; run this test in a checkout that takes the keys from the environment"
fi

source_commit=1111111111111111111111111111111111111111
without_keys=(
  env
  -u MOONPAY_TEST_PUBLIC_KEY
  -u MOONPAY_PRODUCTION_PUBLIC_KEY
  -u RELEASE_COMMIT
  CI=true
)
release_bundle=(
  env
  -u MOONPAY_TEST_PUBLIC_KEY
  -u MOONPAY_PRODUCTION_PUBLIC_KEY
  -u CI_KEYSTORE_PATH
  -u CI_KEYSTORE_PASS
  -u CI_KEYSTORE_KEY_ALIAS
  -u CI_KEYSTORE_KEY_PASS
  CI=true
  ANDROID_UNSIGNED_RELEASE_BUILD=true
  RELEASE_COMMIT="$source_commit"
)
dry_run=(--dry-run --no-daemon --console=plain)

positive_count=0
negative_count=0

expect_success \
  "debug build without a key" \
  "${without_keys[@]}" \
  ./gradlew :app:assembleDebug "${dry_run[@]}"
expect_success \
  "release unit tests without a key" \
  "${without_keys[@]}" \
  ./gradlew :feature-wallet-impl:testReleaseUnitTest "${dry_run[@]}"
expect_success \
  "release bundle with the workflow stub" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY=pk_live_ci_stub \
  ./gradlew :app:bundleRelease "${dry_run[@]}"

expect_failure \
  "release bundle without a key" \
  "$key_diagnostic" "" \
  "${release_bundle[@]}" \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with an empty key" \
  "$key_diagnostic" "" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY= \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with a blank key" \
  "$key_diagnostic" "" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY='  ' \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with an empty quoted key" \
  "$key_diagnostic" "" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY='""' \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with only the test key" \
  "$key_diagnostic" "" \
  "${release_bundle[@]}" \
  MOONPAY_TEST_PUBLIC_KEY=pk_test_ci_stub \
  ./gradlew :app:bundleRelease "${dry_run[@]}"

# A value is there, but it is not a live publishable key. The refusal says what it looks like.
expect_failure \
  "release bundle with a placeholder" \
  "$kind_diagnostic" "The value given looks like a placeholder." \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY=stub_refused_value_marker \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with a test key as the production key" \
  "$kind_diagnostic" "The value given looks like a test key (pk_test_)." \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY=pk_test_refused_value_marker \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with a server-side key" \
  "$kind_diagnostic" "The value given looks like a secret key (sk_), which must never be in the app." \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY=sk_live_refused_value_marker \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with a live key that has a space" \
  "$kind_diagnostic" "The value given looks like a live key that is cut short, too long, or has a space" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY='pk_live_refused_value_marker with_a_space' \
  ./gradlew :app:bundleRelease "${dry_run[@]}"

[[ "$positive_count" == "3" ]] ||
  fail "expected 3 positive cases; got $positive_count"
[[ "$negative_count" == "9" ]] ||
  fail "expected 9 negative cases; got $negative_count"

echo \
  "[android-release-moonpay-key-test] $positive_count positive + $negative_count negative task-graph cases passed"
