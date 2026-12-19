#!/usr/bin/env python3
"""Host checks for the isolated Android v4 wire probe. No device or network needed."""
import base64
import hashlib
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

spec = importlib.util.spec_from_file_location("wire", Path(__file__).with_name("check-iroha-android-wire.py"))
wire = importlib.util.module_from_spec(spec)
spec.loader.exec_module(wire)


class AndroidWireTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.source = wire.ROOT / wire.VECTORS / "iroha-v4-taira.b64"
        self.intent = wire.EXPECTED[0].split()[4].rstrip(",")

    def test_independent_intent_uses_compact_payload_only(self):
        self.assertEqual(self.intent, wire.verify_framing(self.source, self.intent))
        fixture = self.tmp / "vector"
        original = base64.b64decode(self.source.read_bytes())
        changed = bytearray(original)
        changed[14] ^= 1
        fixture.write_bytes(base64.b64encode(changed))
        # Deliberately tests identity only. The app separately verifies the signature.
        self.assertEqual(self.intent, wire.verify_framing(fixture, self.intent))
        wrong = bytearray(hashlib.blake2b(bytes(4) + (520).to_bytes(8, "little") + original[143:-2],
                                         digest_size=32).digest())
        wrong[-1] |= 1
        with self.assertRaisesRegex(ValueError, "intent hash"):
            wire.verify_framing(fixture, wrong.hex())
        for index in (0, 1, 3, 5, 13, 141, 142, 143, -1):
            with self.subTest(index=index):
                changed = bytearray(original)
                changed[index] ^= 1
                fixture.write_bytes(base64.b64encode(changed))
                with self.assertRaises(ValueError):
                    wire.verify_framing(fixture, self.intent)

    def test_unpinned_or_changed_libraries_stop_the_build(self):
        jar = self.tmp / "group/name/1.0/hash/name-1.0.jar"
        jar.parent.mkdir(parents=True)
        jar.write_bytes(b"expected")
        pins = ET.fromstring(f'<verification><component group="group" name="name" version="1.0">'
                             f'<artifact name="{jar.name}"><sha256 value="{wire.digest(jar)}"/>'
                             '</artifact></component></verification>')
        lock = "group:name:1.0=releaseRuntimeClasspath\n"
        self.assertEqual(jar, wire.dependency("group:name", self.tmp, lock, pins))
        for bad in ["", lock * 2, lock.replace("releaseRuntime", "debugRuntime")]:
            with self.assertRaises(ValueError):
                wire.dependency("group:name", self.tmp, bad, pins)
        compiler_lock = lock.replace("releaseRuntimeClasspath", "classpath")
        self.assertEqual(jar, wire.dependency("group:name", self.tmp, compiler_lock, pins, "classpath"))
        with self.assertRaises(ValueError):
            wire.dependency("group:name", self.tmp, compiler_lock, pins)
        jar.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Unverified"):
            wire.dependency("group:name", self.tmp, lock, pins)

    def test_rejects_non_emulators_online_devices_and_wrong_avds_before_push(self):
        for replies in [["0"], ["1", "other"], ["1", "wallet", "0"], ["1", "wallet", "1", "1"],
                        ["1", "wallet", "1", "0", "Active default network: 101"]]:
            with patch.object(wire, "run", side_effect=replies) as runner, self.assertRaises(ValueError):
                wire.on_device(self.tmp, ["adb"], "wallet")
            self.assertFalse(any("push" in call.args for call in runner.call_args_list))

    def test_rejects_unexpected_scratch_path_before_writing_or_cleaning(self):
        with patch.object(wire, "emulator", return_value={}), patch.object(wire, "run", return_value="/") as runner:
            with self.assertRaisesRegex(ValueError, "scratch"):
                wire.on_device(self.tmp, ["adb"], "wallet")
            self.assertEqual(runner.call_count, 1)

    def test_serial_guard_precedes_sdk_and_adb(self):
        args = ["probe", "--serial", "hardware", "--avd", "wallet", "--output", str(self.tmp / "result")]
        with patch.object(sys, "argv", args), self.assertRaisesRegex(ValueError, "emulator serial"):
            wire.main()

    def test_missing_compiled_wallet_and_bad_results_fail_closed(self):
        with patch.object(Path, "glob", return_value=[]), self.assertRaisesRegex(ValueError, "Missing compiled"):
            wire.collect_classes()
        aar = self.tmp / "fake.aar"
        with wire.zipfile.ZipFile(aar, "w") as archive:
            archive.writestr("classes.jar", b"")
        libs = {"androidx.compose.runtime:runtime-android": aar}
        with patch.object(wire, "run", return_value=""), self.assertRaisesRegex(ValueError, "Host codec"):
            wire.build(self.tmp, self.tmp, {}, libs, self.tmp / "builder.jar")

    def test_optimized_codec_must_be_distinct_from_apk(self):
        aar = self.tmp / "fake.aar"
        with wire.zipfile.ZipFile(aar, "w") as archive:
            archive.writestr("classes.jar", b"")
        libs = {"androidx.compose.runtime:runtime-android": aar}
        (self.tmp / "mapping.txt").write_text(f"{wire.CODEC} -> {wire.CODEC}:")
        with patch.object(wire, "run", return_value="\n".join(wire.EXPECTED)), \
             self.assertRaisesRegex(ValueError, "No optimized"):
            wire.build(self.tmp, self.tmp, {}, libs, self.tmp / "builder.jar")

    def test_copy_mismatch_cleans_only_temporary_directory(self):
        scratch = "/data/local/tmp/fw-wire.a1B2c3D4"
        apk = self.tmp / "app.apk"
        apk.write_bytes(b"wallet")
        with patch.object(wire, "APK", apk), patch.object(wire, "emulator", return_value={}), \
             patch.object(wire, "run", side_effect=[scratch, "", "", "corrupted", ""]) as runner, \
             self.assertRaisesRegex(ValueError, "Copy mismatch"):
            wire.on_device(self.tmp, ["adb"], "wallet")
        runner.assert_called_with("adb", "shell", "rm", "-rf", scratch)

    def test_failed_command_propagates(self):
        with self.assertRaises(subprocess.CalledProcessError):
            wire.run(sys.executable, "-c", "raise SystemExit(11)")


if __name__ == "__main__":
    unittest.main()
