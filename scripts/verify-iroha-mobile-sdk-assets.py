"""Validate the reviewed Android release without loading any code from it."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import tempfile
import zipfile


CONFIG = Path(__file__).resolve().parents[1] / "config/iroha-production-send-readiness.json"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def object_from_fields(items):
    result = {}
    for key, value in items:
        require(key not in result, "duplicate JSON field")
        result[key] = value
    return result


def read_asset(path, limit):
    require(stat.S_ISREG(path.lstat().st_mode), f"expected regular file {path.name}")
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    require(0 < len(data) <= limit, f"invalid size for {path.name}")
    return data


def parse_document(data):
    doc = json.loads(data.decode("utf-8"), object_pairs_hook=object_from_fields)
    require(isinstance(doc, dict), "expected a JSON object")
    return doc


def digest(data):
    return hashlib.sha256(data).hexdigest()


def checksums(data):
    result = {}
    for line in data.decode("utf-8").splitlines():
        match = re.fullmatch(r"([a-f0-9]{64}) [ *](.+)", line)
        require(match, "malformed SHA-256 list")
        path = match[2]
        name = PurePosixPath(path).name
        require(name and "\\" not in path and not path.startswith("/") and
                not {".", "..", ""}.intersection(path.split("/")), "invalid checksum path")
        require(name not in result, f"ambiguous checksum for {name}")
        result[name] = match[1]
    return result


def checked_entries(bundle):
    files = bundle.infolist()
    require(0 < len(files) <= 4096 and sum(f.file_size for f in files) <= 512 * 1024**2,
            "unexpected ZIP contents")
    names = set()
    for info in files:
        name = info.filename
        require(name == info.orig_filename and name not in names, "ambiguous ZIP member")
        names.add(name)
    require(bundle.testzip() is None, "corrupt ZIP member")


def check_contents(data, tag, pin):
    version = tag.removeprefix("v")
    root = f"iroha-mobile-sdk-android-{tag}/"
    maven = root + "maven/org/hyperledger/iroha/sdk/"
    with zipfile.ZipFile(io.BytesIO(data)) as sdk:
        checked_entries(sdk)
        core = sdk.read(root + f"core-jvm/core-jvm-{version}.jar")
        require(digest(core) == pin["coreJarSha256"], "core-jvm JAR disagrees with reviewed pin")
        require(core == sdk.read(maven + f"core-jvm/{version}/core-jvm-{version}.jar"),
                "Maven core-jvm differs from the raw JAR")
        sdk.getinfo(maven + f"core-jvm/{version}/core-jvm-{version}.pom")
        for artifact in ("client-android", "offline-wallet-android"):
            raw = sdk.read(root + f"{artifact}/{artifact}-release.aar")
            require(raw == sdk.read(maven + f"{artifact}/{version}/{artifact}-{version}.aar"),
                    f"{artifact} differs from its published Maven AAR")
        with zipfile.ZipFile(io.BytesIO(sdk.read(root + "client-android/client-android-release.aar"))) as client:
            checked_entries(client)
            client.getinfo("AndroidManifest.xml")
            client.getinfo("classes.jar")
            for abi in ("arm64-v8a", "x86_64"):
                bridge = abi + "/libconnect_norito_bridge.so"
                require(sdk.getinfo(root + "native/" + bridge).file_size > 0 and
                        client.getinfo("jni/" + bridge).file_size > 0, f"empty native bridge for {abi}")


def verify(directory, tag, config):
    require(config["platform"] == "android" and tag == config["upstream"]["tag"], "unreviewed SDK tag")
    pin = config["artifact"]
    name = f"iroha-mobile-sdk-android-{tag}.zip"
    require(pin["name"] == name, "archive name disagrees with reviewed pin")
    # A checksum for a manifest must be selected with that manifest. Never mix an
    # Android manifest with a different release's aggregate checksum list.
    mode = "android"
    if not any((directory / f).exists() for f in
               (f"mobile-sdk-android-{tag}.artifacts.json", f"SHA256SUMS-android-{tag}.txt")):
        mode = "all"
    filename = f"mobile-sdk-{mode}-{tag}.artifacts.json"
    metadata = read_asset(directory / filename, 1024**2)
    sums = checksums(read_asset(directory / f"SHA256SUMS-{mode}-{tag}.txt", 1024**2))
    require(sums.get(filename) == digest(metadata), "manifest checksum mismatch")
    manifest = parse_document(metadata)
    require(manifest["version"] == tag and manifest["mode"] == mode, "manifest version or mode mismatch")
    entries = manifest["artifacts"]
    require(isinstance(entries, list) and all(isinstance(e, dict) for e in entries), "invalid artifact list")
    selected = [e for e in entries if e.get("kind") == "android-sdk" or e.get("name") == name]
    require(len(selected) == 1, "expected a unique Android SDK artifact")
    row = selected[0]
    require(row["kind"] == "android-sdk" and row["name"] == name and
            row["path"] in (name, f"dist/mobile-sdk/{name}"), "incorrect Android SDK artifact")
    require(type(row["bytes"]) is int and row["bytes"] == pin["bytes"], "archive byte count mismatch")
    require(row["sha256"] == sums.get(name) == pin["sha256"], "archive hashes disagree with reviewed pin")
    # Hash and inspect the very same bytes, even when a local file is replaced.
    data = read_asset(directory / name, pin["bytes"])
    require(len(data) == pin["bytes"] and digest(data) == pin["sha256"], "archive identity mismatch")
    check_contents(data, tag, config["stagedIntegration"])
    return {"tag": tag, "archiveSHA256": digest(data), "manifestSHA256": digest(metadata),
            "bytes": len(data), "coreJarSHA256": config["stagedIntegration"]["coreJarSha256"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False,
                                     epilog="Use the shell wrapper with --self-test for the offline test suite.")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--release-dir", type=Path)
    mode.add_argument("--download", action="store_true")
    parser.add_argument("--version")
    parser.add_argument("--tag")
    parser.add_argument("--repo")
    args = parser.parse_args()
    config = parse_document(read_asset(CONFIG, 1024**2))
    reviewed = config["upstream"]
    if args.download:
        tag = args.tag or os.environ.get("IROHA_MOBILE_SDK_RELEASE_TAG")
        repo = args.repo or os.environ.get("IROHA_MOBILE_SDK_RELEASE_REPO") or reviewed["repository"]
        require(not args.version and tag == reviewed["tag"] and repo == reviewed["repository"],
                "download requires the reviewed --tag and --repo")
        with tempfile.TemporaryDirectory(prefix="iroha-android-sdk-") as tmp:
            subprocess.run(["gh", "release", "download", tag, "--repo", repo, "--dir", tmp,
                            "--pattern", config["artifact"]["name"],
                            "--pattern", f"SHA256SUMS-android-{tag}.txt",
                            "--pattern", f"mobile-sdk-android-{tag}.artifacts.json"], check=True)
            result = verify(Path(tmp), tag, config)
    else:
        require(not args.repo and not args.tag, "use --version with --release-dir")
        tag = args.version
        if tag is None:
            files = list(args.release_dir.glob("iroha-mobile-sdk-android-*.zip"))
            require(len(files) == 1, "expected exactly one Android SDK archive")
            tag = files[0].stem.removeprefix("iroha-mobile-sdk-android-")
        result = verify(args.release_dir, tag, config)
    print(json.dumps(result, sort_keys=True))
    print(f"[iroha-sdk-assets] Android Iroha SDK assets validated for version {tag}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, OSError, RuntimeError, subprocess.CalledProcessError,
            zipfile.BadZipFile) as error:
        sys.exit(f"[iroha-sdk-assets] ERROR: {error}")
