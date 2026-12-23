# Sourced by generate.sh and live.sh: extracts the web sources at one commit into $work, next to the harness.
# Needs $here, $web, $commit and $work.
svc=src/extension/background/extension-base/src/services/iroha-connect-service
mkdir -p "$work/ext/svc" "$work/src/util" "$work/src/consts"
for file in wire.ts transactionReview.ts index.ts types.ts; do git -C "$web" show "${commit}:${svc}/${file}" > "$work/ext/svc/$file"; done
for file in iroha.ts irohaKeyring.ts slip10Ed25519.ts irohaSdk.ts irohaSdkBrowserBinding.ts irohaSdkBrowserBindingV5.ts universalWalletRegistryContract.ts; do
  git -C "$web" show "${commit}:src/util/${file}" > "$work/src/util/$file"
done
git -C "$web" show "${commit}:src/consts/universalWallet.ts" > "$work/src/consts/universalWallet.ts"
cp -R "$here/stubs/ext" "$work/ext/stubs"
cp -R "$here/stubs/src/." "$work/src/"
cp "$here/hooks.mjs" "$here/register.mjs" "$work/"
ln -s "$web/node_modules" "$work/node_modules"
