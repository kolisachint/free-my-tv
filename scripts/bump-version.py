#!/usr/bin/env python3
"""Show or bump the Android version in app/AndroidManifest.xml.

Usage:
  python3 scripts/bump-version.py show app/AndroidManifest.xml
  python3 scripts/bump-version.py set app/AndroidManifest.xml 1.2.0 [--code N]
  python3 scripts/bump-version.py bump app/AndroidManifest.xml patch|minor|major [--code N]

`set` writes versionName and bumps versionCode by one, unless --code gives the
code explicitly. `bump` derives the next versionName from the current one and
then acts like `set`. Prints the resulting versionName.
"""
import argparse
import re
import sys
from pathlib import Path

CODE_RE = re.compile(r'android:versionCode="(\d+)"')
NAME_RE = re.compile(r'android:versionName="([^"]+)"')
SEMVER_RE = re.compile(r"(\d+)\.(\d+)\.(\d+)")


def read(manifest: Path) -> tuple[str, int]:
    text = manifest.read_text()
    code = CODE_RE.search(text)
    name = NAME_RE.search(text)
    if not code or not name:
        raise ValueError(f"{manifest} has no android:versionCode/versionName")
    return name.group(1), int(code.group(1))


def next_version(current: str, bump: str) -> str:
    match = SEMVER_RE.fullmatch(current)
    if not match:
        raise ValueError(f"versionName is not semver: {current!r}")
    major, minor, patch = map(int, match.groups())
    if bump == "major":
        major, minor, patch = major + 1, 0, 0
    elif bump == "minor":
        minor, patch = minor + 1, 0
    else:
        patch += 1
    return f"{major}.{minor}.{patch}"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("show", "set", "bump"))
    parser.add_argument("manifest", type=Path)
    parser.add_argument("version", nargs="?",
                        help="X.Y.Z for set, patch|minor|major for bump")
    parser.add_argument("--code", type=int, default=None,
                        help="versionCode to write (default: current + 1)")
    args = parser.parse_args()

    current, code = read(args.manifest)
    if args.command == "show":
        if args.version is not None or args.code is not None:
            parser.error("show takes no version or --code")
        print(current)
        return

    if args.version is None:
        parser.error(f"{args.command} needs a version argument")
    if args.command == "bump":
        if args.version not in ("patch", "minor", "major"):
            parser.error("bump needs one of patch|minor|major")
        version = next_version(current, args.version)
    else:
        version = args.version
    if not SEMVER_RE.fullmatch(version):
        parser.exit(1, f"release: version must look like 1.2.3, got {version!r}\n")

    text = args.manifest.read_text()
    text = CODE_RE.sub(f'android:versionCode="{args.code if args.code is not None else code + 1}"',
                       text, count=1)
    text = NAME_RE.sub(f'android:versionName="{version}"', text, count=1)
    args.manifest.write_text(text)
    print(version)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError) as error:
        sys.exit(f"release: {error}")
