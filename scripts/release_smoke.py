"""Rehearse publishing with disposable keys and the actual unsigned release."""

import base64
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile

from release import GITHUB, PACKAGE, read_version


def run():
    release = Path(__file__).with_name("release.py").resolve()
    apk = Path("app/build/outputs/apk/release/app-release-unsigned.apk")
    properties = Path("version.properties")
    tag = "v" + dict(line.split("=", 1) for line in properties.read_text().splitlines()
                     if "=" in line)["versionName"]
    name, code = read_version(properties.read_text(), tag)
    with tempfile.TemporaryDirectory() as work:
        root = Path(work)
        for directory in ("fdroid", "metadata"):
            shutil.copytree(directory, root / directory)
        shutil.copy(properties, root)
        (root / "unsigned").mkdir()
        shutil.copy(apk, root / "unsigned")
        for alias, prefix, command in [("app", "APK", ["sign", tag]),
                                       ("repo", "FDROID", ["index"])]:
            key = root / f"{alias}.p12"
            env = dict(os.environ, FIXTURE_PASSWORD=secrets.token_urlsafe(24))
            subprocess.run([
                "keytool", "-genkeypair", "-keystore", key, "-alias", alias,
                "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
                "-validity", "2", "-dname", f"CN=Disposable {alias} test",
                "-storepass:env", "FIXTURE_PASSWORD",
            ], env=env, check=True)
            env[prefix + "_PASSWORD"] = env.pop("FIXTURE_PASSWORD")
            env[prefix + "_KEYSTORE_BASE64"] = base64.b64encode(key.read_bytes()).decode()
            subprocess.run([sys.executable, release, *command], cwd=root, env=env, check=True)

        published = root / "site/fdroid/repo" / f"{PACKAGE}_{code}.apk"
        signed = root / "dist" / f"FossSlack-v{name}.apk"
        if published.read_bytes() != signed.read_bytes():
            raise ValueError("Mismatch between F-Droid and release APK")
        url = f"{GITHUB}/releases/download/{tag}/{signed.name}"
        notes = (root / "dist/release.md").read_text()
        if not notes.startswith(f"[Download {signed.name} manually]({url})"):
            raise ValueError("Manual download must point to the signed APK")
        if '/fdroid/repository.png"' not in notes or not (root / "site/fdroid/repository.png").is_file():
            raise ValueError("Missing repository QR code")
        if f'href="{url}"' not in (root / "site/fdroid/index.html").read_text():
            raise ValueError("Incorrect APK link on the F-Droid page")
        if any((root / "site").rglob("*.p12")):
            raise ValueError("A keystore is in the public directory")


if __name__ == "__main__":
    run()
