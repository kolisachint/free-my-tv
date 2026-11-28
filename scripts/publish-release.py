#!/usr/bin/env python3
"""Publish only a complete, nonempty set of artifacts from the current workflow run."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile


def manifest_version(root: Path) -> str:
    text = (root / "app/AndroidManifest.xml").read_text()
    match = re.search(r'android:versionName="([^"]+)"', text)
    if not match:
        raise ValueError("app/AndroidManifest.xml has no android:versionName")
    return match.group(1)


def expected_assets(root: Path, tag: str) -> list[str]:
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
        raise ValueError("tag must look like v1.2.3")
    version = tag[1:]
    if manifest_version(root) != version:
        raise ValueError("tag and app/AndroidManifest.xml versions differ")
    # APK only. The LG .ipk and Samsung .wgt ship through their own stores
    # and channels, never through this GitHub release.
    names = ["FreeMyTV.apk"]
    return sorted(names)


def validate_files(root: Path, tag: str, directory: Path) -> list[Path]:
    names = expected_assets(root, tag)
    actual = {path.name for path in directory.iterdir()}
    if actual - {"SHA256SUMS"} != set(names):
        raise ValueError(f"artifact mismatch: expected {names}, received {sorted(actual)}")
    sums = directory / "SHA256SUMS"
    if sums.is_symlink() or (sums.exists() and not sums.is_file()):
        raise ValueError("SHA256SUMS must not be a symlink")
    paths = [directory / name for name in names]
    for path in paths:
        if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
            raise ValueError(f"artifact must be a nonempty regular file: {path.name}")
    return paths


def gh(*args: str):
    return subprocess.run(["gh", *args], check=True, text=True, capture_output=True)


def draft(tag: str) -> dict:
    release = json.loads(gh("release", "view", tag, "--json", "isDraft,assets").stdout)
    if release.get("isDraft") is not True:
        raise ValueError("refusing to modify a published release; a draft is required")
    return release


def semver(tag: str) -> tuple[int, int, int]:
    return tuple(int(part) for part in tag[1:].split("."))  # type: ignore[return-value]


def is_highest(tag: str) -> bool:
    """True when no published (non-draft) release carries a higher version.

    Backports must not steal the "latest" pointer, so --latest is passed
    only for the highest version. Fail closed: an unreadable listing aborts."""
    listing = json.loads(gh("release", "list", "--limit", "200",
                             "--json", "tagName,isDraft").stdout)
    versions = [entry["tagName"] for entry in listing
                if not entry.get("isDraft")
                and re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", entry.get("tagName", ""))]
    return all(semver(other) <= semver(tag) for other in versions)


def verify_remote(tag: str, paths: list[Path]) -> None:
    """Download every attached asset and compare digests with the local build.

    Size checks alone cannot catch a byte-swapped upload, so the draft stays
    private unless the downloaded bytes rehash to the local digests."""
    expected = {}
    for path in paths:
        with path.open("rb") as source:
            expected[path.name] = hashlib.file_digest(source, "sha256").hexdigest()
    with tempfile.TemporaryDirectory(prefix="publish-verify-") as tmp:
        patterns = [pattern for name in expected for pattern in ("--pattern", name)]
        gh("release", "download", tag, "--dir", tmp, *patterns)
        for name, digest in expected.items():
            data = (Path(tmp) / name).read_bytes()
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError(f"downloaded asset does not match the local build: {name}")


def publish(root: Path, tag: str, directory: Path) -> None:
    paths = validate_files(root, tag, directory)
    draft(tag)
    sums = directory / "SHA256SUMS"
    # Stream packages rather than holding an entire APK in memory.
    with sums.open("w") as output:
        for path in paths:
            with path.open("rb") as source:
                digest = hashlib.file_digest(source, "sha256").hexdigest()
            output.write(f"{digest}  {path.name}\n")
    paths.append(sums)
    gh("release", "upload", tag, *(str(path) for path in paths), "--clobber")
    release = draft(tag)
    remote = {asset["name"]: asset["size"] for asset in release["assets"]}
    expected = {path.name: path.stat().st_size for path in paths}
    if remote != expected:
        raise ValueError(f"uploaded assets do not match the complete local build: {remote}")
    verify_remote(tag, paths)
    edit = ["release", "edit", tag, "--draft=false", "--verify-tag"]
    if is_highest(tag):
        edit.append("--latest")
    gh(*edit)
    print(f"Published {tag} with {len(paths)} verified assets.")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    parser.add_argument("directory", type=Path)
    parser.add_argument("--check-only", action="store_true", help="check local artifacts without contacting GitHub")
    parser.add_argument("--root", type=Path, default=None,
                        help="repository root holding app/AndroidManifest.xml"
                             " (default: the script's own repository)")
    args = parser.parse_args()
    root = args.root or Path(__file__).resolve().parent.parent
    try:
        if args.check_only:
            validate_files(root, args.tag, args.directory)
        else:
            publish(root, args.tag, args.directory)
    except (ValueError, OSError, subprocess.CalledProcessError, json.JSONDecodeError) as error:
        parser.exit(1, f"release: {error}\n")


if __name__ == "__main__":
    main()
