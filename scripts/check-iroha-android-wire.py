#!/usr/bin/env python3
"""Run the public Iroha vectors of the pinned ledgers (Taira and Minamoto, both on data model 4) against a debug APK and an R8-optimized codec on an offline emulator."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
VECTORS = Path("feature-irohaconnect-impl/src/test/resources/irohaconnect")
PROBE = Path("scripts/IrohaAndroidWireProbe.java")
APK = Path("app/build/outputs/apk/debug/app-debug.apk")
LOCK = Path("app/gradle.lockfile")
BUILD_LOCK = Path("buildscript-gradle.lockfile")
PINS = Path("gradle/verification-metadata.xml")
CODEC = "jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec"
EXPECTED = [
    "taira 665 bytes, intent 0d13b33099738791e497d16c64d90115d3ddab50abffff887821ffd3c6d4ccd5, 6 refusals passed",
    "nexus 665 bytes, intent da852fde6ccab6a8b39c4afade04d37d71df4e6038bb8d43964aa0bf3a1dbf93, 6 refusals passed",
]
FILES = {"taira": "iroha-v4-taira.b64", "nexus": "iroha-v4-nexus.b64"}
# Data model 5 ends with the authority's key outside the signature: a u32 variant, the Ed25519 suite, its counted bytes.
SENDER = "8dea60946dd00558e61254c7aadeccabd1e39d5b9a12a45b678e22209f19426f"
WITNESS = bytes.fromhex("32" "00000000" "0400000000" "28" "2000000000000000" + SENDER)
MODEL4 = (665, b"\x88\x04", b"\x01\x00")
MODEL5 = (653, b"\xc9\x03", b"\x01\x00" + WITNESS)
FRAMES = {"taira": MODEL4, "nexus": MODEL4}


def check(ok, message):
    if not ok:
        raise ValueError(message)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(*cmd):
    return subprocess.check_output([str(arg) for arg in cmd], cwd=ROOT, text=True, timeout=360).strip()


def verify_framing(file, expected, frame):
    """Check the exact field boundaries of this pair of public vectors independently of wallet code."""
    wire = base64.b64decode(file.read_bytes().removesuffix(b"\n"), validate=True)
    size, payload_length, suffix = frame
    check(len(wire) == size and wire[:13] == bytes.fromhex("018a0188014000000000000000"),
          "Unexpected signed envelope")
    check(wire[13:141:2] == bytes([1]) * 64 and wire[141:143] == payload_length and wire.endswith(suffix),
          "Unexpected signature vector, compact payload length, proof suffix or authority key")
    # Norito TransactionEntrypoint::External hashes the compact payload field, excluding the proof and the key.
    marked = bytearray(hashlib.blake2b(bytes(4) + wire[141:-len(suffix)], digest_size=32).digest())
    marked[-1] |= 1
    check(marked.hex() == expected, "Incorrect external intent hash")
    return marked.hex()


def dependency(artifact, cache, lock, pins, configuration="releaseRuntimeClasspath"):
    group, name = artifact.split(":")
    matches = [row.split("=")[0].split(":")[2] for row in lock.splitlines()
               if row.startswith(artifact + ":") and configuration in row.split("=")[1].split(",")]
    check(len(matches) == 1, f"Expected one {configuration} pin for {artifact}")
    version = matches[0]
    file = "runtime-release.aar" if name == "runtime-android" else f"{name}-{version}.jar"
    found = list((cache / group / name / version).glob("*/" + file))
    check(len(found) == 1, f"Missing or ambiguous cached dependency {artifact} {version}")
    accepted = [s.get("value") for component in pins.findall(".//{*}component")
                if (component.get("group"), component.get("name"), component.get("version")) == (group, name, version)
                for item in component.findall("{*}artifact") if item.get("name") == file
                for s in item.findall("{*}sha256")]
    check(len(accepted) == 1 and digest(found[0]) == accepted[0], f"Unverified dependency {artifact} {version}")
    return found[0]


def collect_classes():
    groups = {
        "feature-irohaconnect-impl": ["irohaconnect/impl/protocol/*.class", "irohaconnect/impl/review/*.class"],
        "common": ["common/model/UniversalWalletRegistry*.class", "common/model/UniversalWalletEcosystem*.class",
                   "common/model/UniversalWalletChainRegistry*.class", "common/utils/IrohaAddressCodec*.class",
                   "common/utils/IrohaAccountId*.class", "common/utils/IrohaDataModel*.class",
                   "common/utils/IrohaKeyAlgorithm*.class"],
    }
    result = {}
    for module, patterns in groups.items():
        root = Path(module) / "build/tmp/kotlin-classes/debug"
        for pattern in patterns:
            files = sorted((root / "jp/co/soramitsu").glob(pattern))
            check(files, f"Missing compiled classes for {pattern}. Run :app:assembleDebug first.")
            for cls in files:
                if not cls.name.startswith(("StagedIrohaNativePayments", "PublicLedgerFacts", "IrohaConnectLink")):
                    result[cls.relative_to(root).as_posix()] = cls
    check(CODEC.replace(".", "/") + ".class" in result, "The debug codec has not been built")
    return result


def build(tmp, sdk, classes, dependencies, tools):
    android = sdk / "platforms/android-36/android.jar"
    with zipfile.ZipFile(tmp / "wallet.jar", "w") as wallet:
        for name, path in classes.items():
            wallet.writestr(zipfile.ZipInfo(name), path.read_bytes())
    with zipfile.ZipFile(dependencies["androidx.compose.runtime:runtime-android"]) as aar:
        (tmp / "compose.jar").write_bytes(aar.read("classes.jar"))
    libs = [tmp / "compose.jar"] + [p for p in dependencies.values() if p.suffix == ".jar"]
    cp = os.pathsep.join(map(str, [tmp / "wallet.jar"] + libs))
    run("javac", "-proc:none", "--release", "11", "-cp", cp, "-d", tmp, PROBE)
    reference = run("java", "-cp", str(tmp) + os.pathsep + cp, PROBE.stem, VECTORS)
    check(reference.splitlines() == EXPECTED, "Host codec results differ from the fixtures")
    compiler = ["java", "-XX:ActiveProcessorCount=3", "-Xmx2400m", "-cp", tools]
    flags = ["--min-api", "26", "--lib", android]
    probe = tmp / (PROBE.stem + ".class")
    run(*compiler, "com.android.tools.r8.D8", *flags, "--classpath", tmp / "wallet.jar",
        "--output", tmp / "probe.jar", probe)
    rules = tmp / "probe.pro"
    rules.write_text("-keep class IrohaAndroidWireProbe { public static void main(java.lang.String[]); }\n"
                     "-repackageclasses 'wire'\n")
    mapping = tmp / "mapping.txt"
    paths = [flag for lib in libs for flag in ["--classpath", lib]]
    run(*compiler, "com.android.tools.r8.R8", "--release", *flags, *paths, "--pg-conf", rules,
        "--pg-map-output", mapping, "--output", tmp / "optimized.jar", probe, tmp / "wallet.jar")
    # Optimized implementations must have distinct names. The APK supplies ordinary library dependencies.
    check(CODEC + " -> wire." in mapping.read_text(), "No optimized payment codec in R8 mapping")
    return {"reference": reference.splitlines(), "r8Version": run(*compiler, "com.android.tools.r8.R8", "--version"),
            "artifacts": {file.name: digest(file) for file in tmp.iterdir() if file.is_file()}}


def emulator(adb, avd):
    check(run(*adb, "shell", "getprop", "ro.boot.qemu") == "1", "Only an isolated emulator is supported")
    check(run(*adb, "emu", "avd", "name").splitlines()[0] == avd, "Unexpected AVD")
    check(run(*adb, "shell", "settings", "get", "global", "airplane_mode_on") == "1", "Airplane mode required")
    check(run(*adb, "shell", "settings", "get", "global", "wifi_on") == "0", "Disable emulator Wi-Fi")
    check("Active default network: none" in run(*adb, "shell", "dumpsys", "connectivity"), "Emulator is online")
    return {key: run(*adb, "shell", "getprop", key) for key in
            ["ro.build.fingerprint", "ro.build.version.sdk", "ro.product.cpu.abi"]}


def on_device(tmp, adb, avd):
    identity = emulator(adb, avd)
    directory = run(*adb, "shell", "mktemp", "-d", "/data/local/tmp/fw-wire.XXXXXXXX")
    check(re.fullmatch(r"/data/local/tmp/fw-wire\.[a-zA-Z0-9]{8}", directory), "Unrecognized emulator scratch path")
    results = {}
    try:
        for path in [APK, *(VECTORS / name for name in FILES.values()),
                     tmp / "probe.jar", tmp / "optimized.jar"]:
            destination = f"{directory}/{path.name}"
            run(*adb, "push", path, destination)
            run(*adb, "shell", "chmod", "0444", destination)
            check(run(*adb, "shell", "sha256sum", destination).split()[0] == digest(path), f"Copy mismatch {path.name}")
        for variant in ["probe", "optimized"]:
            # The first variant contains only the test entrypoint, so its codec comes from the APK.
            cp = f"{directory}/{variant}.jar:{directory}/{APK.name}"
            output = run(*adb, "shell", "dalvikvm", "-Xverify:all", "-cp", cp, PROBE.stem, directory)
            check(output.splitlines() == EXPECTED, f"ART parity failed for {variant}")
            results[variant] = output.splitlines()
        check(emulator(adb, avd) == identity, "Emulator changed")
    finally:
        run(*adb, "shell", "rm", "-rf", directory)
    run(*adb, "shell", "test", "!", "-e", directory)
    return {"emulator": identity, "art": results, "scratchRemoved": True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    check(re.fullmatch("emulator-[0-9]+", args.serial), "Specify an emulator serial")
    args.output = args.output.resolve()
    check(not args.output.exists(), "Use a new result file")
    os.chdir(ROOT)
    sdk = Path(os.environ["ANDROID_HOME"])
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    adb = [sdk / "platform-tools/adb", "-s", args.serial]
    lock, pins = LOCK.read_text(), ET.parse(PINS)
    libraries = {name: dependency(name, cache, lock, pins) for name in [
        "org.jetbrains:annotations", "org.jetbrains.kotlin:kotlin-stdlib", "org.bouncycastle:bcprov-jdk18on",
        "com.google.code.gson:gson", "androidx.compose.runtime:runtime-android",
    ]}
    tools = dependency("com.android.tools.build:builder", cache, BUILD_LOCK.read_text(), pins, "classpath")
    classes = collect_classes()
    source_dir = Path("feature-irohaconnect-impl/src/main/java/jp/co/soramitsu/irohaconnect/impl")
    shared = Path("common/src/main/java/jp/co/soramitsu/common")
    code = sorted([*source_dir.glob("protocol/*.kt"), *source_dir.glob("review/*.kt"),
                   *shared.glob("model/UniversalWalletRegistry*.kt"), shared / "model/UniversalWalletEcosystem.kt",
                   shared / "utils/IrohaAddressCodec.kt", shared / "utils/IrohaAccountId.kt"])
    inputs = [Path(__file__).resolve().relative_to(ROOT), PROBE, APK, LOCK, BUILD_LOCK, PINS, *code,
              *(VECTORS / name for name in FILES.values()), *classes.values()]
    files = {str(file): file for file in inputs}
    files.update({name: path for name, path in libraries.items()})
    files["com.android.tools.build:builder"] = tools
    files["platforms/android-36/android.jar"] = sdk / "platforms/android-36/android.jar"
    hashes = {name: digest(path) for name, path in files.items()}
    intents = {line.split()[0]: verify_framing(VECTORS / FILES[line.split()[0]],
                                                line.split()[4].rstrip(","), FRAMES[line.split()[0]]) for line in EXPECTED}
    base = run("git", "rev-parse", "HEAD")
    with tempfile.TemporaryDirectory() as temp:
        results = build(Path(temp), sdk, classes, libraries, tools)
        results.update(on_device(Path(temp), adb, args.avd))
    check(base == run("git", "rev-parse", "HEAD") and hashes == {name: digest(p) for name, p in files.items()},
          "Input or source revision changed during verification")
    results.update(base=base, inputs=hashes, recomputedIntents=intents, scope="Offline debug APK and isolated R8 codec. No live signer or store qualification.")
    with args.output.open("x") as stream:
        json.dump(results, stream, indent=2, sort_keys=True)
        stream.write("\n")
    print("Android checks passed for Taira and Minamoto (data model 4) on JVM, debug APK and R8 codec")


if __name__ == "__main__":
    main()
