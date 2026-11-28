#!/usr/bin/env python3
"""No-network regression tests for the final publication gate."""
import importlib.util
import json
import re
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True

SPEC = importlib.util.spec_from_file_location("release", Path(__file__).with_name("publish-release.py"))
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)

MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="io.freemytv"
    android:versionCode="2"
    android:versionName="1.2.3">
</manifest>
"""


class PublicationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.dist = self.root / "dist"
        self.dist.mkdir()
        self.calls = []
        self.remote = {}
        self.public = False
        self.upload_error = False
        self.remote_mutation = lambda assets: assets
        self.fixture()

    def fixture(self):
        (self.root / "app").mkdir(parents=True, exist_ok=True)
        (self.root / "app/AndroidManifest.xml").write_text(MANIFEST)
        for path in self.dist.iterdir():
            path.unlink()
        for name in release.expected_assets(self.root, "v1.2.3"):
            (self.dist / name).write_bytes(f"fixture: {name}".encode())

    def gh(self, *args):
        self.calls.append(args)
        if args[:2] == ("release", "view"):
            assets = [{"name": key, "size": size} for key, size in self.remote.items()]
            return subprocess.CompletedProcess(args, 0, json.dumps({"isDraft": not self.public, "assets": assets}))
        if args[:2] == ("release", "upload"):
            if self.upload_error:
                raise subprocess.CalledProcessError(1, args)
            self.remote = self.remote_mutation({Path(p).name: Path(p).stat().st_size for p in args[3:-1]})
        if args[:2] == ("release", "edit"):
            self.public = True
        return subprocess.CompletedProcess(args, 0, "")

    def publish(self):
        with patch.object(release, "gh", self.gh):
            release.publish(self.root, "v1.2.3", self.dist)

    def assert_unpublished(self):
        self.assertFalse(self.public)
        self.assertFalse(any(args[:2] == ["release", "edit"] for args in self.calls))

    def test_apk_publishes_only_after_upload_and_inventory_check(self):
        self.publish()
        self.assertTrue(self.public)
        self.assertEqual(self.remote, {"FreeMyTV.apk": (self.dist / "FreeMyTV.apk").stat().st_size,
                                       "SHA256SUMS": (self.dist / "SHA256SUMS").stat().st_size})
        self.assertEqual([a[1] for a in self.calls], ["view", "upload", "view", "edit"])
        self.assertIn("--verify-tag", self.calls[-1])
        self.assertIn("SHA256SUMS", self.remote)

    def test_missing_apk_download_never_contacts_github(self):
        (self.dist / "FreeMyTV.apk").unlink()
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual(self.calls, [])

    def test_empty_download_never_contacts_github(self):
        (self.dist / "FreeMyTV.apk").write_bytes(b"")
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual(self.calls, [])

    def test_unexpected_file_rejected(self):
        (self.dist / "FreeMyTV-webos.ipk").write_text("wrong platform")
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual(self.calls, [])

    def test_symlink_rejected(self):
        path = self.dist / "FreeMyTV.apk"
        path.unlink()
        path.symlink_to(self.root / "app/AndroidManifest.xml")
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual(self.calls, [])

    def test_public_release_cannot_be_overwritten(self):
        self.public = True
        with self.assertRaises(ValueError):
            self.publish()
        self.assertEqual([a[1] for a in self.calls], ["view"])

    def test_failed_upload_keeps_draft_private(self):
        self.upload_error = True
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assert_unpublished()

    def test_incomplete_or_changed_remote_inventory_keeps_draft_private(self):
        for change in [lambda a: {},
                       lambda a: {**a, "FreeMyTV.apk": 0},
                       lambda a: {**a, "obsolete.wgt": 123}]:
            with self.subTest(change=change):
                self.calls = []
                self.remote_mutation = change
                with self.assertRaises(ValueError):
                    self.publish()
                self.assert_unpublished()

    def test_partial_upload_can_be_retried(self):
        self.remote = {"FreeMyTV.apk": 1}
        self.publish()
        self.assertTrue(self.public)
        self.assertGreater(self.remote["FreeMyTV.apk"], 1)

    def test_malformed_tag_and_version_mismatch_rejected(self):
        for tag in ["main", "v1.2.3; echo unsafe", "v1.2.4", "1.2.3"]:
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release.expected_assets(self.root, tag)


class WorkflowContractTests(unittest.TestCase):
    """Check critical graph/permission invariants; this is not a YAML parser."""
    def setUp(self):
        self.root = Path(__file__).resolve().parent.parent
        self.workflows = self.root / ".github/workflows"
        self.source = (self.workflows / "release-android.yml").read_text()

    def job(self, name):
        match = re.search(r"^  " + name + r":\n(.*?)(?=^  [a-z]+:|\Z)", self.source, re.M | re.S)
        self.assertIsNotNone(match)
        return match[1]

    def test_draft_visibility_and_publication_have_push_access(self):
        for name in ["validate", "publish"]:
            self.assertRegex(self.job(name), r"permissions:\n      contents: write")
        self.assertNotIn("contents: write", self.job("build"))

    def test_publication_waits_for_validation_and_build(self):
        publication = self.job("publish")
        self.assertIn("needs: [validate, build]", publication)
        self.assertNotIn("if:", publication)
        self.assertIn("pattern: android-*", publication)

    def test_only_the_publish_step_can_attach_to_the_release(self):
        self.assertNotIn("gh release create", self.source)
        self.assertEqual(self.source.count("run: python3 scripts/publish-release.py"), 1)
        self.assertIn("scripts/publish-release.py", self.job("publish"))
        self.assertNotIn("python3 scripts/publish-release.py", self.job("build"))

    def test_gate_triggers_android_with_tag_and_nothing_nightly(self):
        gate = (self.workflows / "release-gate.yml").read_text()
        self.assertIn("uses: ./.github/workflows/release-android.yml", gate)
        self.assertIn("tag: ${{ needs.gate.outputs.tag }}", gate)
        self.assertNotIn("nightly", self.source)


if __name__ == "__main__":
    unittest.main()
