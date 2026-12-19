#!/usr/bin/env python3
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('owned_config', ROOT / 'scripts/verify-owned-remote-config.py')
VERIFY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFY)
SIGNING = VERIFY.SIGNING
# A synthetic test key; the production key never leaves ~/.fearless-release.
TEST_SEED = bytes(range(32))


class OwnedConfigTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / 'config').mkdir()
        (self.root / 'remote-config').mkdir()
        self.key = self.root / 'signing.key'
        self.key.write_bytes(TEST_SEED)
        self.key.chmod(0o600)
        public = SIGNING.ED25519.public_key(TEST_SEED)
        (self.root / 'config/remote-config-signing-key.json').write_text(json.dumps(
            {'algorithm': 'ed25519', 'publicKey': public.hex(), 'keyId': SIGNING.key_id(public)}))
        self.trust(public.hex(), SIGNING.key_id(public))
        self.bundle([])
        self.entries = []
        self.put('icon.svg', b'<svg/>')
        self.put('chains.json', json.dumps({'icon': VERIFY.PREFIX + 'icon.svg'}).encode())
        self.save()

    def trust(self, public_hex, key_id):
        path = self.root / VERIFY.TRUST_SOURCE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('const val REMOTE_CONFIG_PUBLIC_KEY_HEX = "' + public_hex + '"\nconst val KEY_ID = "' + key_id + '"\n')

    def bundle(self, paths):
        path = self.root / VERIFY.SNAPSHOT_GRADLE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('def remoteConfigSnapshotFiles = [\n' + ''.join("    '" + p + "',\n" for p in paths) + ']\n')

    def tearDown(self):
        self.tmp.cleanup()

    def put(self, path, data):
        (self.root / 'remote-config' / path).write_bytes(data)
        self.entries = [entry for entry in self.entries if entry['path'] != path]
        digest = hashlib.sha256(data).hexdigest()
        self.entries.append({'path': path, 'repository': 'soramitsu/fixture', 'commit': 'a' * 40, 'sourcePath': path, 'upstreamSha256': digest, 'ownedSha256': digest})

    def save(self):
        (self.root / 'config/remote-config-imports.json').write_text(json.dumps({'schemaVersion': 1, 'ownership': 'Android application', 'sources': self.entries, 'changes': []}))
        SIGNING.sign(self.root, self.key)

    def rejected(self):
        with self.assertRaises((ValueError, OSError)):
            VERIFY.verify(self.root)

    def test_closed_inventory(self):
        self.assertEqual(2, VERIFY.verify(self.root))

    def test_modified_bytes(self):
        (self.root / 'remote-config/icon.svg').write_text('changed')
        self.rejected()

    def test_unlisted_file(self):
        (self.root / 'remote-config/extra').write_text('extra')
        self.rejected()

    def test_missing_file(self):
        (self.root / 'remote-config/icon.svg').unlink()
        self.rejected()

    def test_duplicate_entry(self):
        self.entries.append(self.entries[0].copy())
        self.save()
        self.rejected()

    def test_broken_case_sensitive_url(self):
        self.put('chains.json', json.dumps({'icon': VERIFY.PREFIX + 'ICON.svg'}).encode())
        self.save()
        self.rejected()

    def test_url_traversal(self):
        self.put('chains.json', json.dumps({'icon': VERIFY.PREFIX + '%2e%2e/config/remote-config-imports.json'}).encode())
        self.save()
        self.rejected()

    def test_legacy_host(self):
        self.put('chains.json', b'{"icon":"https://raw.githubusercontent.com/soramitsu/shared-features-utils/master/icon.svg"}')
        self.save()
        self.rejected()

    def test_symlink(self):
        (self.root / 'remote-config/icon.svg').unlink()
        (self.root / 'remote-config/icon.svg').symlink_to(self.root / 'remote-config/chains.json')
        self.rejected()

    def test_symlinked_manifest(self):
        path = self.root / 'config/remote-config-imports.json'
        data = path.read_bytes()
        path.unlink()
        (self.root / 'manifest.json').write_bytes(data)
        path.symlink_to(self.root / 'manifest.json')
        self.rejected()

    def test_invalid_json(self):
        self.put('chains.json', b'{')
        self.save()
        self.rejected()

    def test_missing_consumer_asset(self):
        (self.root / 'build.gradle').write_text('url = "' + VERIFY.PREFIX + 'missing.svg"')
        self.rejected()

    def test_valid_consumer_asset(self):
        (self.root / 'build.gradle').write_text('url = "' + VERIFY.PREFIX + 'icon.svg"')
        self.assertEqual(2, VERIFY.verify(self.root))

    def test_legacy_runtime_consumer_rejected(self):
        path = self.root / 'core-db/src/main/java/Seeds.kt'
        path.parent.mkdir(parents=True)
        path.write_text('val icon = "https://raw.githubusercontent.com/soramitsu/shared-features-utils/master/icon.svg"')
        self.rejected()

    def test_historical_source_exception_does_not_allow_active_asset_url(self):
        path = self.root / 'runtime/src/main/assets/canonical-asset-groups.v1.json'
        path.parent.mkdir(parents=True)
        old = 'https://raw.githubusercontent.com/soramitsu/shared-features-utils/master/chains/v13/chains.json'
        path.write_text(json.dumps({'registry': {'source': old}}))
        self.assertEqual(2, VERIFY.verify(self.root))
        path.write_text(json.dumps({'registry': {'source': old}, 'icon': old}))
        self.rejected()

    def put_feature_toggle(self, document):
        (self.root / 'remote-config/production/appConfigs').mkdir(parents=True, exist_ok=True)
        self.put('production/appConfigs/feature_toggle', json.dumps(document).encode())
        self.save()

    def test_boolean_feature_switches(self):
        self.put_feature_toggle({'dapp_enabled': False, 'ton_dapp_signing_enabled': True, 'mutation_authorization': 'token'})
        self.assertEqual(3, VERIFY.verify(self.root))

    def test_string_feature_switch(self):
        self.put_feature_toggle({'evm_dapp_signing_enabled': 'false'})
        self.rejected()

    def test_number_feature_switch(self):
        self.put_feature_toggle({'polkadot_dapp_signing_enabled': 0})
        self.rejected()

    def test_feature_toggle_not_an_object(self):
        self.put_feature_toggle([{'solana_send_enabled': False}])
        self.rejected()

    def put_catalogue(self, chains):
        (self.root / 'remote-config/production/chains/v13').mkdir(parents=True, exist_ok=True)
        self.put('production/chains/v13/chains.json', json.dumps(chains).encode())
        self.save()

    def hub(self, staking=VERIFY.HUB_STAKING, **changes):
        chain_id = '68d56f15f85d3136970ec16946040bc1752654e906147f7e43e9d539d7c3de2f'
        relay, native = VERIFY.STAKING_HUBS[chain_id]
        asset = {'id': native, 'isUtility': True, 'staking': staking}
        asset.update(changes.pop('asset', {}))
        chain = {'chainId': chain_id, 'parentId': relay, 'options': ['utilityFeePayment'], 'assets': [asset]}
        chain.update(changes)
        return chain

    def test_hub_native_staking_switch(self):
        self.put_catalogue([self.hub(), self.hub(staking=None)])
        self.assertEqual(3, VERIFY.verify(self.root))

    def test_hub_switch_on_foreign_asset(self):
        self.put_catalogue([self.hub(asset={'id': 'foreign', 'isUtility': False})])
        self.rejected()

    def test_hub_switch_with_currency(self):
        self.put_catalogue([self.hub(asset={'currencyId': '1984'})])
        self.rejected()

    def test_hub_switch_under_another_relay(self):
        self.put_catalogue([self.hub(parentId='b0a8d493285c2df73290dfb7e61f870f17b41801197a149ca93654499ea3dafe')])
        self.rejected()

    def test_hub_switch_on_unrelated_chain(self):
        self.put_catalogue([self.hub(chainId='unrelated')])
        self.rejected()

    def test_relay_era_staking_values_on_migrated_networks(self):
        for staking in ('relaychain', 'parachain', 'AssetHub'):
            self.put_catalogue([self.hub(staking=staking)])
            self.rejected()
        relay = {'chainId': '91b171bb158e2d3848fa23a9f1c25182fb8e20313b2c1eb49219da7a70ce90c3', 'assets': [{'id': 'dot', 'staking': 'relaychain'}]}
        self.put_catalogue([relay])
        self.rejected()

    def test_pool_and_crowdloan_options_on_migrated_networks(self):
        for option in ('poolStaking', 'crowdloans'):
            self.put_catalogue([self.hub(options=[option])])
            self.rejected()
            self.put_catalogue([{'chainId': 'b0a8d493285c2df73290dfb7e61f870f17b41801197a149ca93654499ea3dafe', 'options': [option], 'assets': []}])
            self.rejected()

    def test_other_networks_keep_their_staking(self):
        self.put_catalogue([{'chainId': 'ternoa', 'options': ['poolStaking'], 'assets': [{'id': 'caps', 'staking': 'relaychain'}]}])
        self.assertEqual(3, VERIFY.verify(self.root))

    def test_catalogue_not_an_array(self):
        self.put_catalogue({'chains': []})
        self.rejected()

    def test_repository_catalogues_switch_only_polkadot_and_kusama_hub_natives(self):
        for path in ('production/chains/v13/chains.json', 'development/chains/v13/chains_dev_prod.json', 'development/chains/v13/chains_dev.json'):
            chains = json.loads((ROOT / 'remote-config' / path).read_text())
            switched = sorted((chain['name'], asset['symbol']) for chain in chains for asset in chain.get('assets') or [] if asset.get('staking') == VERIFY.HUB_STAKING)
            self.assertEqual([('Kusama AssetHub', 'ksm'), ('Polkadot AssetHub', 'dot')], switched, path)

    def test_signed_manifest_lists_configuration_but_not_images(self):
        manifest = SIGNING.verify(self.root)
        self.assertEqual({'chains.json'}, set(manifest['files']))

    def test_unsigned_configuration_change(self):
        self.put('chains.json', b'[]')
        (self.root / 'config/remote-config-imports.json').write_text(json.dumps({'schemaVersion': 1, 'ownership': 'Android application', 'sources': self.entries, 'changes': []}))
        self.rejected()
        SIGNING.sign(self.root, self.key)
        self.assertEqual(2, VERIFY.verify(self.root))

    def test_tampered_signature(self):
        path = self.root / 'remote-config' / SIGNING.MANIFEST
        envelope = json.loads(path.read_text())
        envelope['signature'] = ('0' if envelope['signature'][0] != '0' else '1') + envelope['signature'][1:]
        path.write_text(json.dumps(envelope))
        self.rejected()

    def test_missing_signed_manifest(self):
        (self.root / 'remote-config' / SIGNING.MANIFEST).unlink()
        self.rejected()

    def test_app_embeds_another_key(self):
        self.trust('ab' * 32, 'ab' * 8)
        self.rejected()

    def test_manifest_signed_by_another_key(self):
        other = self.root / 'other.key'
        other.write_bytes(bytes(32))
        other.chmod(0o600)
        public = SIGNING.ED25519.public_key(bytes(32))
        (self.root / 'config/remote-config-signing-key.json').write_text(json.dumps(
            {'algorithm': 'ed25519', 'publicKey': public.hex(), 'keyId': SIGNING.key_id(public)}))
        self.rejected()

    def test_fetched_configuration_needs_a_bundled_snapshot(self):
        (self.root / 'build.gradle').write_text('url = "' + VERIFY.PREFIX + 'chains.json"')
        self.rejected()
        self.bundle(['chains.json'])
        self.assertEqual(2, VERIFY.verify(self.root))

    def test_snapshot_cannot_bundle_unsigned_files(self):
        self.bundle(['icon.svg'])
        self.rejected()

    def test_manifest_url_is_a_known_consumer(self):
        (self.root / 'build.gradle').write_text('url = "' + VERIFY.PREFIX + SIGNING.MANIFEST + '"')
        self.assertEqual(2, VERIFY.verify(self.root))

    def test_repository_bundles_every_fetched_configuration(self):
        signed = set(SIGNING.verify(ROOT)['files'])
        self.assertTrue(VERIFY.bundled_snapshot(ROOT) <= signed)
        self.assertIn('production/chains/v13/chains.json', VERIFY.bundled_snapshot(ROOT))

    def test_retired_crowdloan_provider_configs_are_not_packaged(self):
        self.assertFalse(any(path.startswith('production/crowdloan/') for path in VERIFY.bundled_snapshot(ROOT)))

    def test_imported_repository(self):
        self.assertGreater(VERIFY.verify(ROOT), 600)

    def test_v13_catalog_rpc_urls(self):
        catalogs = (
            'production/chains/v13/chains.json',
            'development/chains/v13/chains_dev.json',
            'development/chains/v13/chains_dev_prod.json',
        )
        for catalog in catalogs:
            chains = json.loads((ROOT / 'remote-config' / catalog).read_text())
            for chain in chains:
                if chain.get('disabled'):
                    continue
                with self.subTest(catalog=catalog, chain=chain['name']):
                    urls = [node['url'] for node in chain['nodes']]
                    self.assertTrue(urls)
                    self.assertEqual(len(urls), len(set(urls)))
                    for url in urls:
                        endpoint = urlsplit(url)
                        self.assertIn(endpoint.scheme, ('wss', 'https'), url)
                        self.assertTrue(endpoint.hostname, url)

            with self.subTest(catalog=catalog, chainId='8217'):
                kaia, = [chain for chain in chains if chain['chainId'] == '8217']
                self.assertFalse(kaia.get('disabled'))
                hosts = {urlsplit(node['url']).hostname for node in kaia['nodes']}
                self.assertIn('public-en.node.kaia.io', hosts)
                self.assertNotIn('alpha-hardworking-orb.kaia-mainnet.quiknode.pro', hosts)
                self.assertNotIn('kaia.blockpi.network', hosts)

    def test_disabled_chain_asset_urls_must_still_resolve(self):
        chain = {'disabled': True, 'assets': [{'icon': VERIFY.PREFIX + 'missing.svg'}]}
        self.put('chains.json', json.dumps([chain]).encode())
        self.save()
        self.rejected()

    def test_stalled_zetachain_athens_stays_disabled_in_android_catalogs(self):
        remote = 'remote-config/'
        production = json.loads((ROOT / (remote + 'production/chains/v13/chains.json')).read_text())
        self.assertNotIn('7001', {row['chainId'] for row in production})
        for path in (
            remote + 'development/chains/v13/chains_dev.json',
            remote + 'development/chains/v13/chains_dev_prod.json',
            'runtime/src/main/assets/local_chains.json',
        ):
            with self.subTest(path=path):
                rows = json.loads((ROOT / path).read_text())
                athens, = (row for row in rows if row['chainId'] == '7001')
                self.assertIs(athens['disabled'], True)
                self.assertTrue(athens['assets'])

    def test_ton_connect_uses_the_public_bridge(self):
        catalogs = {
            'production/chains/v13/chains.json': {'-239'},
            'development/chains/v13/chains_dev.json': {'-239', '-3'},
            'development/chains/v13/chains_dev_prod.json': {'-239', '-3'},
        }
        for path, chain_ids in catalogs.items():
            with self.subTest(path=path):
                rows = json.loads((ROOT / 'remote-config' / path).read_text())
                bridges = {row['chainId']: row.get('tonBridgeUrl') for row in rows if row['chainId'] in chain_ids}
                self.assertEqual(bridges, dict.fromkeys(chain_ids, 'https://connect.ton.org/bridge'))

    def test_ethereum_xor_uses_current_hashi_token(self):
        catalogs = (
            'remote-config/production/chains/v13/chains.json',
            'remote-config/development/chains/v13/chains_dev.json',
            'remote-config/development/chains/v13/chains_dev_prod.json',
            'runtime/src/main/assets/local_chains.json',
        )
        for path in catalogs:
            with self.subTest(path=path):
                chains = json.loads((ROOT / path).read_text())
                ethereum, = (chain for chain in chains if chain['chainId'] == '1')
                xor = [asset for asset in ethereum['assets'] if asset['symbol'].lower() == 'xor']
                self.assertEqual(
                    [(asset['id'], asset['ethereumType'], asset['precision']) for asset in xor],
                    [('0x1D03EbBd6bE00B805702dDe42313dcF44aC1a6Eb', 'erc20', 18)],
                )

    def test_lcdot_general_key_matches_five_byte_currency_id(self):
        for environment in ('production', 'development'):
            data = json.loads((ROOT / 'remote-config' / environment / 'xcm/v2/xcm_token_locations.json').read_text())
            matches = [asset for chain in data for asset in chain['assets'] if asset['symbol'] == 'lcDOT' and 'v3' in asset['versions']]
            self.assertEqual(1, len(matches))
            key = next(interior['generalKeyV3'] for interior in matches[0]['interiors'] if 'generalKeyV3' in interior)
            self.assertEqual(5, key['length'])
            self.assertEqual(bytes.fromhex('040d000000'), bytes.fromhex(key['data'][2:])[:key['length']])



if __name__ == '__main__':
    unittest.main()
