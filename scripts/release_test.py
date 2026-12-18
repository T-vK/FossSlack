import json
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

from release import Apk, PACKAGE, REPO_URL, read_version, release_notes, sha256, check_index, check_upgrade


class ReleaseTest(unittest.TestCase):
    def test_requires_matching_semver_and_positive_code(self):
        properties = "versionName=1.2.3\nversionCode=14\n"
        self.assertEqual(read_version(properties, "v1.2.3"), ("1.2.3", 14))
        for tag in ("v1.2.2", "1.2.3", "v1.2.3-beta", "v1.2.3/extra"):
            with self.assertRaises(ValueError):
                read_version(properties, tag)
        with self.assertRaises(ValueError):
            read_version(properties.replace("14", "0"), "v1.2.3")

    def test_prevent_update_breakage(self):
        old = Apk(Path("old.apk"), "1.0.0", 1, "a" * 64)
        new = replace(old, name="1.0.1", code=2)
        check_upgrade(new, old)
        with self.assertRaises(ValueError):
            check_upgrade(old, new)
        with self.assertRaises(ValueError):
            check_upgrade(new, new)
        with self.assertRaises(ValueError):
            check_upgrade(replace(new, signer="b" * 64), old)

    def test_release_links_are_pinned_to_the_signed_asset(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "FossSlack-v0.1.2.apk"
            path.write_bytes(b"fixture")
            current = Apk(path, "0.1.2", 3, "a" * 64)
            previous = replace(current, name="0.1.1", code=2)
            notes = release_notes(current, "• First change\n• Second change\n", previous)
            base = "https://github.com/T-vK/FossSlack/releases/download/v0.1.2/"
            self.assertTrue(notes.startswith(f"[Download {path.name} manually]({base}{path.name})"))
            self.assertEqual(notes.count(base + path.name), 1)
            self.assertIn("[Download using F-Droid](https://t-vk.github.io/FossSlack/fdroid/)", notes)
            self.assertIn('src="https://t-vk.github.io/FossSlack/fdroid/repository.png"', notes)
            self.assertNotIn(".svg", notes)
            self.assertIn(base + "SHA256SUMS", notes)
            self.assertIn("- First change\n- Second change", notes)
            self.assertIn("compare/v0.1.1...v0.1.2", notes)
            first = release_notes(current, "")
            self.assertNotIn("What’s new", first)
            self.assertIn("commits/v0.1.2", first)
            with self.assertRaisesRegex(ValueError, "download name"):
                release_notes(replace(current, name="0.1.3"), "")

    def test_index_integrity(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            original = repo / "release.apk"
            original.write_bytes(b"fixture")
            apk = Apk(original, "1.0.0", 1, "f" * 64)
            served = repo / f"{PACKAGE}_1.apk"
            served.write_bytes(original.read_bytes())
            version = {
                "file": {"name": "/" + served.name},
                "manifest": {"signer": {"sha256": [apk.signer]}, "versionCode": 1},
            }
            index = {
                "repo": {"address": REPO_URL},
                "packages": {PACKAGE: {"versions": {sha256(original): version}}},
            }
            path = repo / "index-v2.json"
            path.write_text(json.dumps(index))
            entry = {"index": {"sha256": sha256(path)}}
            check_index(repo, entry, [apk])
            served.write_bytes(b"tampered")
            with self.assertRaisesRegex(ValueError, "bytes changed"):
                check_index(repo, entry, [apk])
            path.write_text("{}")
            with self.assertRaisesRegex(ValueError, "Unsigned index"):
                check_index(repo, entry, [apk])
            index["packages"] = {}
            path.write_text(json.dumps(index))
            with self.assertRaisesRegex(ValueError, "package"):
                check_index(repo, {"index": {"sha256": sha256(path)}}, [apk])
