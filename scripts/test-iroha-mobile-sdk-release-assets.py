"""Offline Android SDK verification tests. No real SDK, credentials or network needed."""
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile


spec = importlib.util.spec_from_file_location(
    "verify", Path(__file__).with_name("verify-iroha-mobile-sdk-assets.py"))
validator = importlib.util.module_from_spec(spec)
spec.loader.exec_module(validator)
TAG = "v0.1.0"
NAME = f"iroha-mobile-sdk-android-{TAG}.zip"
ROOT = NAME[:-4] + "/"
MAVEN = "maven/org/hyperledger/iroha/sdk/"
BRIDGE = "libconnect_norito_bridge.so"
CORE = b"sample core"
INVALID = "0" * 64


def zip_bytes(entries):
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w") as bundle:
        for name, content in entries.items():
            bundle.writestr(name, content)
    return stream.getvalue()


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        self.config = {"platform": "android", "upstream": {"tag": TAG},
                       "stagedIntegration": {"coreJarSha256": validator.digest(CORE)}}
        self.client = {"AndroidManifest.xml": b"<manifest/>", "classes.jar": b"classes"}
        self.raw = {"core-jvm/core-jvm-0.1.0.jar": CORE,
                    MAVEN + "core-jvm/0.1.0/core-jvm-0.1.0.jar": CORE,
                    MAVEN + "core-jvm/0.1.0/core-jvm-0.1.0.pom": b"<pom/>"}
        for abi in ("arm64-v8a", "x86_64"):
            self.client[f"jni/{abi}/{BRIDGE}"] = b"jni"
            self.raw[f"native/{abi}/{BRIDGE}"] = b"native"

    def prepare(self, mode="android", modify=None, replacement=None):
        for artifact, data in (("client-android", zip_bytes(self.client)),
                               ("offline-wallet-android", b"offline")):
            self.raw[f"{artifact}/{artifact}-release.aar"] = data
            self.raw[MAVEN + f"{artifact}/0.1.0/{artifact}-0.1.0.aar"] = data
        content = zip_bytes({ROOT + k: v for k, v in self.raw.items()})
        self.config["artifact"] = {"name": NAME, "sha256": validator.digest(content), "bytes": len(content)}
        if replacement is not None:
            content = replacement
        (self.directory / NAME).write_bytes(content)
        entry = {"name": NAME, "kind": "android-sdk", "path": "dist/mobile-sdk/" + NAME,
                 "bytes": len(content), "sha256": validator.digest(content)}
        manifest = {"version": TAG, "mode": mode, "artifacts": [entry]}
        if modify:
            modify(manifest)
        self.metadata = self.directory / f"mobile-sdk-{mode}-{TAG}.artifacts.json"
        self.metadata.write_text(json.dumps(manifest))
        self.sums = self.directory / f"SHA256SUMS-{mode}-{TAG}.txt"
        self.sums.write_text(f"{validator.digest(content)}  dist/mobile-sdk/{NAME}\n"
                             f"{validator.digest(self.metadata.read_bytes())}  dist/mobile-sdk/{self.metadata.name}\n")

    def verify(self):
        return validator.verify(self.directory, TAG, self.config)

    def test_android(self):
        self.prepare()
        self.assertEqual(self.verify()["archiveSHA256"], self.config["artifact"]["sha256"])

    def test_all(self):
        self.prepare("all")
        self.verify()
        (self.directory / f"SHA256SUMS-android-{TAG}.txt").write_bytes(self.sums.read_bytes())
        with self.assertRaises(FileNotFoundError):
            self.verify()

    def test_wrong_manifest_with_fresh_checksums(self):
        for key, value in (("sha256", INVALID), ("kind", "other"), ("name", NAME + ".bak"),
                           ("path", "archive.zip"), ("bytes", 1), ("bytes", True)):
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                self.prepare(modify=lambda m: m["artifacts"][0].update({key: value}))
                self.verify()

    def test_wrong_release(self):
        for key in ("version", "mode"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.prepare(modify=lambda m: m.update({key: "other"}))
                self.verify()
        self.prepare()
        with self.assertRaisesRegex(ValueError, "unreviewed"):
            validator.verify(self.directory, "v1.0.0", self.config)

    def test_ambiguous_metadata(self):
        self.prepare(modify=lambda m: m["artifacts"].extend(m["artifacts"]))
        with self.assertRaisesRegex(ValueError, "unique"):
            self.verify()
        with self.assertRaisesRegex(ValueError, "duplicate"):
            validator.parse_document(b'{"a":1,"a":2}')

    def test_checksums(self):
        self.prepare()
        good = self.sums.read_text()
        for altered in ("", good + good, good.replace(NAME, NAME + ".extra"),
                        good.replace(NAME, "other-" + NAME), good.splitlines()[0],
                        good.replace(self.metadata.name, "../" + self.metadata.name)):
            with self.subTest(altered=altered), self.assertRaises(ValueError):
                self.sums.write_text(altered)
                self.verify()

    def test_changed_archive(self):
        self.prepare()
        path = self.directory / NAME
        data = path.read_bytes()
        bad = b"!" + data[1:]
        path.write_bytes(bad)
        with self.assertRaisesRegex(ValueError, "archive identity"):
            self.verify()
        self.prepare(replacement=bad)
        with self.assertRaisesRegex(ValueError, "reviewed pin"):
            self.verify()

    def test_symlink(self):
        self.prepare()
        target = self.metadata.rename(self.directory / "other")
        self.metadata.symlink_to(target)
        with self.assertRaisesRegex(ValueError, "regular file"):
            self.verify()

    def test_missing_bridge(self):
        del self.client[f"jni/x86_64/{BRIDGE}"]
        self.prepare()
        with self.assertRaises(KeyError):
            self.verify()

    def test_missing_maven(self):
        del self.raw[MAVEN + "core-jvm/0.1.0/core-jvm-0.1.0.pom"]
        self.prepare()
        with self.assertRaises(KeyError):
            self.verify()

    def test_maven_substitution(self):
        self.raw[MAVEN + "core-jvm/0.1.0/core-jvm-0.1.0.jar"] = b"other"
        self.prepare()
        with self.assertRaisesRegex(ValueError, "Maven core"):
            self.verify()

    def test_core_pin(self):
        self.prepare()
        self.config["stagedIntegration"]["coreJarSha256"] = INVALID
        with self.assertRaisesRegex(ValueError, "reviewed pin"):
            self.verify()


if __name__ == "__main__":
    unittest.main(verbosity=2)
