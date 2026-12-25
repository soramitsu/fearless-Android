#!/usr/bin/env bash
set -euo pipefail

# The wallet registers MoonPay only when the build has its publishable key, so a release artifact must not be
# built without MOONPAY_PRODUCTION_PUBLIC_KEY. These cases resolve real task graphs as dry runs: the release
# bundle stops before any task runs when the key is missing, and debug builds and the release unit tests do not.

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
  if grep -Fq "$key_diagnostic" "$output"; then
    fail "$label printed the missing-key diagnostic"
  fi
  positive_count=$((positive_count + 1))
}

expect_failure() {
  local label="$1"
  shift
  local output="$tmp_dir/failure-$negative_count.log"

  if "$@" > "$output" 2>&1; then
    fail "$label unexpectedly succeeded"
  fi
  grep -Fq "$key_diagnostic" "$output" || {
    sed -n '1,180p' "$output" >&2
    fail "$label omitted its fail-closed diagnostic"
  }
  negative_count=$((negative_count + 1))
}

cd "$ROOT_DIR"

wallet_module="feature-wallet-impl/src/main/java/jp/co/soramitsu/wallet/impl/di/WalletFeatureModule.kt"
key_diagnostic="MOONPAY_PRODUCTION_PUBLIC_KEY is required whenever the resolved task graph can produce a"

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
  "${release_bundle[@]}" \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with an empty key" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY= \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with a blank key" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY='  ' \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with an empty quoted key" \
  "${release_bundle[@]}" \
  MOONPAY_PRODUCTION_PUBLIC_KEY='""' \
  ./gradlew :app:bundleRelease "${dry_run[@]}"
expect_failure \
  "release bundle with only the test key" \
  "${release_bundle[@]}" \
  MOONPAY_TEST_PUBLIC_KEY=pk_test_ci_stub \
  ./gradlew :app:bundleRelease "${dry_run[@]}"

[[ "$positive_count" == "3" ]] ||
  fail "expected 3 positive cases; got $positive_count"
[[ "$negative_count" == "5" ]] ||
  fail "expected 5 negative cases; got $negative_count"

echo \
  "[android-release-moonpay-key-test] $positive_count positive + $negative_count negative task-graph cases passed"
