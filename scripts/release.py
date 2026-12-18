"""Sign one release APK or build a disposable F-Droid workspace from signed APKs."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from dataclasses import dataclass

PACKAGE = "io.github.tvk.fossslack"
REPO_URL = "https://t-vk.github.io/FossSlack/fdroid/repo"
GITHUB = "https://github.com/T-vK/FossSlack"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read_version(properties, tag):
    values = dict(line.split("=", 1) for line in properties.splitlines() if "=" in line)
    name = values["versionName"]
    code = int(values["versionCode"])
    require(re.fullmatch(r"(0|[1-9]\d*)(\.(0|[1-9]\d*)){2}", name), "Expected X.Y.Z")
    require(tag == f"v{name}", "Tag and version.properties disagree")
    require(0 < code <= 2_100_000_000, "Invalid Android versionCode")
    return name, code


@dataclass(frozen=True)
class Apk:
    path: Path
    name: str
    code: int
    signer: str

    @classmethod
    def verify(cls, path):
        report = subprocess.check_output(
            ["apksigner", "verify", "--print-certs", path], text=True
        )
        signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$",
                             report, re.MULTILINE)
        require(len(signers) == 1, "Expected exactly one APK signing certificate")
        info = subprocess.check_output(["aapt", "dump", "badging", path], text=True)
        fields = dict(re.findall(r"(\w+)='([^']*)'", info.splitlines()[0]))
        require(fields["name"] == PACKAGE, f"Unexpected package in {path}")
        require("application-debuggable" not in info, "Refusing debuggable APK")
        return cls(path, fields["versionName"], int(fields["versionCode"]), signers[0])


def check_upgrade(current, previous):
    require(current.signer == previous.signer, "APK signing key changed")
    require(current.code > previous.code, "Android versionCode must increase")


def download_url(apk):
    return f"{GITHUB}/releases/download/v{apk.name}/{apk.path.name}"


def release_notes(apk, changes, previous=None):
    """Keep downloads tied to this release even after a newer version is published."""
    tag = f"v{apk.name}"
    url = download_url(apk)
    require(apk.path.name == f"FossSlack-{tag}.apk", "Unexpected APK download name")
    fdroid = REPO_URL.removesuffix("repo")
    checksum = f"{GITHUB}/releases/download/{tag}/SHA256SUMS"
    size = apk.path.stat().st_size / 1_000_000
    notes = [
        f"[Download {apk.path.name} manually]({url}) · {size:.1f} MB · Android 8+ · [SHA-256]({checksum})",
        f"[Download using F-Droid]({fdroid}) or scan this QR code to add the repository.",
        f'<img src="{fdroid}repository.png" width="196" height="196" alt="Add the FossSlack F-Droid repository">',
    ]
    bullets = [f"- {line.strip().removeprefix('•').strip()}"
               for line in changes.splitlines() if line.strip()]
    if bullets:
        notes.extend(["## What’s new", "\n".join(bullets)])
    path = f"compare/v{previous.name}...{tag}" if previous else f"commits/{tag}"
    notes.append(f"[Full changelog]({GITHUB}/{path})")
    return "\n\n".join(notes) + "\n"


def load_key(name, destination):
    value = os.environ.pop(f"{name}_KEYSTORE_BASE64")
    require(value and os.environ.get(f"{name}_PASSWORD"), f"Missing {name} signing secrets")
    destination.write_bytes(base64.b64decode(value.strip(), validate=True))
    destination.chmod(0o600)


def sign(tag):
    name, code = read_version(Path("version.properties").read_text(), tag)
    out = Path("dist")
    out.mkdir()
    apk = out / f"FossSlack-{tag}.apk"
    with tempfile.TemporaryDirectory() as work:
        key = Path(work) / "app.p12"
        load_key("APK", key)
        subprocess.run([
            "apksigner", "sign", "--ks", key, "--ks-key-alias", "app",
            "--ks-pass", "env:APK_PASSWORD", "--v4-signing-enabled", "false",
            "--out", apk, "unsigned/app-release-unsigned.apk"
        ], check=True)
    del os.environ["APK_PASSWORD"]
    current = Apk.verify(apk)
    require((current.name, current.code) == (name, code), "Incorrect version in APK")
    previous = [Apk.verify(path) for path in Path("previous").glob("*.apk")]
    for old in previous:
        check_upgrade(current, old)
    changelog = Path(f"metadata/en-US/changelogs/{code}.txt")
    changes = changelog.read_text() if changelog.exists() else ""
    latest = max(previous, key=lambda a: a.code, default=None)
    (out / "release.md").write_text(release_notes(current, changes, latest))
    (out / "SHA256SUMS").write_text(f"{sha256(apk)}  {apk.name}\n")
    print(f"APK signing certificate SHA-256: {current.signer}")


def check_index(repository, entry, apks):
    file = repository / "index-v2.json"
    require(entry["index"]["sha256"] == sha256(file), "Unsigned index changes")
    index = json.loads(file.read_text())
    require(index["repo"]["address"] == REPO_URL, "Incorrect F-Droid address")
    require(set(index["packages"]) == {PACKAGE}, "Unexpected or missing package")
    versions = index["packages"][PACKAGE]["versions"]
    require(len(versions) == len(apks) > 0, "F-Droid dropped a version")
    for apk in apks:
        digest = sha256(apk.path)
        version = versions[digest]
        manifest = version["manifest"]
        require(manifest["versionCode"] == apk.code, "Wrong version code")
        require(manifest["signer"]["sha256"] == [apk.signer], "Incorrect APK certificate")
        expected = f"{PACKAGE}_{apk.code}.apk"
        require(version["file"]["name"] == "/" + expected, "Incorrect APK URL")
        require(sha256(repository / expected) == digest, "Published APK bytes changed")


def build_index():
    import qrcode
    from fdroidserver import common
    from fdroidserver.index import get_index_from_jar

    apks = [Apk.verify(path) for folder in ("dist", "previous")
            for path in Path(folder).glob("*.apk")]
    require(apks, "No release APK to index")
    require(len({a.signer for a in apks}) == 1, "Different APK signing keys")
    with tempfile.TemporaryDirectory() as work:
        root = Path(work)
        key = root / "repo.p12"
        load_key("FDROID", key)
        certificate = subprocess.check_output([
            "keytool", "-exportcert", "-keystore", key, "-alias", "repo",
            "-storepass:env", "FDROID_PASSWORD"
        ])
        fingerprint = hashlib.sha256(certificate).hexdigest().upper()
        require(fingerprint.lower() != apks[0].signer, "Use a separate F-Droid key")
        shutil.copyfile("fdroid/config.yml", root / "config.yml").chmod(0o600)
        shutil.copytree("fdroid/metadata", root / "metadata")
        shutil.copytree("metadata", root / "metadata" / PACKAGE)
        shutil.copyfile("metadata/en-US/images/icon.png", root / "icon.png")
        repo = root / "repo"
        repo.mkdir()
        for apk in apks:
            shutil.copyfile(apk.path, repo / f"{PACKAGE}_{apk.code}.apk")
        subprocess.run(["fdroid", "update"], cwd=root, check=True)
        del os.environ["FDROID_PASSWORD"]
        common.read_config()
        entry, _, _ = get_index_from_jar(str(repo / "entry.jar"), fingerprint)
        check_index(repo, entry, apks)
        site = Path("site")
        site.mkdir()
        shutil.copytree(repo, site / "fdroid/repo")
    qrcode.make(f"{REPO_URL}?fingerprint={fingerprint}").save(site / "fdroid/repository.png")
    shutil.copyfile("metadata/en-US/images/icon.png", site / "fdroid/icon.png")
    html = Path("fdroid/index.html").read_text()
    html = html.replace("@URL@", REPO_URL).replace("@FINGERPRINT@", fingerprint)
    html = html.replace("@APK_URL@", download_url(max(apks, key=lambda a: a.code)))
    for page in [site / "index.html", site / "fdroid/index.html"]:
        page.write_text(html)
    print(f"F-Droid URL: {REPO_URL}?fingerprint={fingerprint}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="action", required=True)
    modes.add_parser("sign").add_argument("tag")
    modes.add_parser("index")
    args = parser.parse_args()
    if args.action == "sign":
        sign(args.tag)
    else:
        build_index()
