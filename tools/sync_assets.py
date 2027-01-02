#!/usr/bin/env python3
"""Stage the pinned PS5 WebKit Autoloader assets for Mobile Relapse.

Downloads the exact upstream files the app ships and writes them into
app/src/main/assets/. Standard library only, so it runs on any Debian/Ubuntu
box with python3 installed.

    python3 tools/sync_assets.py                 # fetch and write the assets
    python3 tools/sync_assets.py --check         # verify without writing
    python3 tools/sync_assets.py --prune         # also drop stale offsets/*.js
    python3 tools/sync_assets.py --dest DIR      # write somewhere else
"""

from __future__ import annotations

import argparse
import hashlib
import sys
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ASSETS = ROOT / "app" / "src" / "main" / "assets"

# --- Pinned upstream revisions --------------------------------------------

AUTOLOADER_TAG = "v0.9.1"
AUTOLOADER_VERSION = "0.9.1"
AUTOLOADER_RAW = (
    "https://raw.githubusercontent.com/itsPLK/ps5-webkit-autoloader/" + AUTOLOADER_TAG
)

REMOTE_LOADER_COMMIT = "1d866c4ed99a5207f5368420b5643b41a918ab30"  # v0.3.2
REMOTE_LOADER_RAW = (
    "https://raw.githubusercontent.com/itsPLK/ps5-webkit-remote-loader/"
    + REMOTE_LOADER_COMMIT
)

WOBKOT_COMMIT = "728f9889e9ebf65fb2f010494fab36f10f4413e6"
WOBKOT_RAW = "https://raw.githubusercontent.com/ufm42/wobkot/" + WOBKOT_COMMIT

UNIFIED_ELF = "ps5-unified-autoloader-v0.1.9-e026df9.elf"
UNIFIED_URL = (
    "https://github.com/itsPLK/ps5-unified-autoloader/releases/download/"
    "v0.1.9-e026df9/" + UNIFIED_ELF
)
UNIFIED_SHA256 = "3fccf9a57b2607950806f3c28da5e03eb91e6904e150fa49266e5ac052d4f024"

ELLDR_ELF = "elfldr-ps5-v0.28.1-8e1af35.elf"
ELLDR_URL = (
    "https://github.com/itsPLK/ps5-elfldr/releases/download/"
    "v0.28.1-8e1af35/" + ELLDR_ELF
)
ELLDR_SHA256 = "5fb7a8a0d21a62685272ecf8db96c8176add93db01974aca2150dcd7ddd2931e"

PLDMGR_URL = (
    "https://github.com/itsPLK/ps5-payload-manager/releases/download/"
    "v0.6.7/pldmgr_v0.6.7.elf"
)
PLDMGR_SHA256 = "08a7d721f2f266f292cbb13d64d6b1e21f671b75e8d7c87b2cb098e9ccb844fb"

# Keep this fixed so the generated index.html is reproducible; pass
# --build-time to stamp the moment you actually ran the sync.
DEFAULT_BUILD_TIME = "2027-01-01 07:39:16 UTC"
EXPECTED_INDEX_BLOB = "8744e0eef0fd591265f8c1c20f31196b3a4b15ff"

# --- Asset lists -----------------------------------------------------------

OFFSETS = [
    "7.00", "7.01", "7.20", "7.40", "7.60", "7.61",
    "8.00", "8.20", "8.40", "8.60",
    "9.00", "9.05", "9.20", "9.40", "9.60",
    "10.00", "10.01", "10.20", "10.40", "10.60",
    "11.00", "11.20", "11.40", "11.60",
    "12.00", "12.02", "12.20", "12.40", "12.60", "12.70",
    "13.00", "13.20", "13.40", "13.42", "13.60",
]

SRC_FILES = [
    "binaries.js", "inlinefetch.js", "kexp.js", "loader.js", "main.js",
    "net.js", "site.js", "standalone.js", "wobkot_adapter.js",
    "wobkot_bootstrap.js", "utils/int64.js", "utils/rop_slave.js",
]

WOBKOT_FILES = [
    "vendor/wobkot/LICENSE.txt",
    "vendor/wobkot/src/kernel.js",
    "vendor/wobkot/src/misc.js",
    "vendor/wobkot/src/userland.js",
    "vendor/wobkot/src/ps5/impl.js",
    "vendor/wobkot/src/ps5/relapse.js",
]

# git object id (SHA-1 of "blob <size>\0<content>") of each text asset, taken
# from the pinned upstream trees. Offsets are covered by the commit pin only.
BLOB_SHA1 = {
    "app.js": "0377120fb78154d647c31f1d1824ba0ccf94249c",
    "style.css": "4939a3e2cf1ac08dd90475850c0b5488ba4592b9",
    "payloads/autoload.js": "58801cd40577647e31ce56dff4f9026709888be2",
    "payloads/autoloader.js": "4e4c008eeb274e3ef092d2e0bac6932049b012ab",
    "payloads/relapse.js": "6b5b3f7fdcf14cb505fa6c6d3bed93b8ca5c2c72",
    "shared/README.md": "e5dcac6f7bee64733cb8a8d2a07abec20ed021af",
    "shared/kexp-v0.8-24cf6e5.bin": "e231b019ce4915515e441ed5d5ac57543cbbc054",
    "src/binaries.js": "f70c9c8478203013d672e827e7df317e9fce9e85",
    "src/inlinefetch.js": "0845174f71ff532f977d762c390942179f486087",
    "src/kexp.js": "9cbb39aa6993a298882d3bbd528eb8f6bda7ee12",
    "src/loader.js": "be1a58aaa19155411ddd4f3af0a82d0efd5f03e2",
    "src/main.js": "4d0380d6b8ac2a59dab434d92ce7afbe1b4c9c7c",
    "src/net.js": "0133f768338bfac30f513687f56861298aae460e",
    "src/site.js": "0a04d027f555debadf36ebcce39c6305fbc66d52",
    "src/standalone.js": "a6bccf803d35ee7a5e5eebc1319b094f765e1df8",
    "src/utils/int64.js": "38901e8ca4b8ff8ac72962704010ab6dca6db4b1",
    "src/utils/rop_slave.js": "c657ae79f75bbc90f5eee85f3395906b765fbc37",
    "src/wobkot_adapter.js": "ebeedfe18d308bdc50b589f6534e12fc4863f8de",
    "src/wobkot_bootstrap.js": "480f9366ba3544e05e3199740022628788343393",
    "vendor/wobkot/LICENSE.txt": "c9b893a2eb3b34ec1c7176b5bdaccb01770fd069",
    "vendor/wobkot/src/kernel.js": "d10759bca31b3f19dbc5fb59d90c2c44f8b94fa5",
    "vendor/wobkot/src/misc.js": "7c56359e50850db527b308fd30cb61b7e13d56f2",
    "vendor/wobkot/src/ps5/impl.js": "bb23cacd8382bf5aa6f31debc26a33e3eae75371",
    "vendor/wobkot/src/ps5/relapse.js": "1c66712e5574df4ecb2cef9ed98072468e8bcf14",
    "vendor/wobkot/src/userland.js": "b6f2bf6ba3c53ffe3329830a47ebc112f59b77b2",
}

# --- Helpers -----------------------------------------------------------------


def git_blob_sha1(data: bytes) -> str:
    header = b"blob " + str(len(data)).encode() + b"\x00"
    return hashlib.sha1(header + data).hexdigest()


def fetch(url: str, *, sha256: str | None = None,
          blob_sha1: str | None = None) -> bytes:
    request = urllib.request.Request(
        url, headers={"User-Agent": "mobileRelapse-sync-assets/1.0"}
    )
    error: Exception | None = None
    for _ in range(3):
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                data = response.read()
            break
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            error = exc
    else:
        raise SystemExit(f"error: could not download {url}: {error}")

    if sha256 and hashlib.sha256(data).hexdigest().lower() != sha256:
        raise SystemExit(f"error: sha256 mismatch for {url}")
    if blob_sha1 and git_blob_sha1(data) != blob_sha1:
        raise SystemExit(f"error: git blob mismatch for {url}")
    return data


def build_index_html(build_time: str) -> bytes:
    template = fetch(f"{AUTOLOADER_RAW}/frontend/autoloader/index.html")
    replacements = {
        b"[[VERSION_PLACEHOLDER]]": AUTOLOADER_VERSION.encode(),
        b"[[BUILD_TIME_PLACEHOLDER]]": build_time.encode(),
        b"[[ELFLDR_FILENAME]]": ELLDR_ELF.encode(),
        b"[[PAYLOAD_ELF_FILENAME]]": UNIFIED_ELF.encode(),
    }
    html = template
    for needle, value in replacements.items():
        if needle not in html:
            raise SystemExit(
                f"error: template is missing {needle.decode()}; "
                "upstream layout changed - re-pin the script"
            )
        html = html.replace(needle, value)
    return html


def collect(build_time: str) -> list[tuple[str, bytes]]:
    """Return (destination relative to assets/, bytes) pairs in a stable order."""
    files: list[tuple[str, bytes]] = []

    def add(dest: str, url: str, *, sha256: str | None = None) -> None:
        files.append((dest, fetch(url, sha256=sha256, blob_sha1=BLOB_SHA1.get(dest))))

    index = build_index_html(build_time)
    if git_blob_sha1(index) != EXPECTED_INDEX_BLOB:
        print(
            "note: generated index.html differs from the blob committed on main "
            f"({git_blob_sha1(index)[:12]} vs {EXPECTED_INDEX_BLOB[:12]}); "
            "that is expected when --build-time is not the default",
            file=sys.stderr,
        )
    files.append(("index.html", index))

    add("app.js", f"{AUTOLOADER_RAW}/frontend/autoloader/app.js")
    add("style.css", f"{AUTOLOADER_RAW}/frontend/autoloader/style.css")

    for name in SRC_FILES:
        add(f"src/{name}", f"{REMOTE_LOADER_RAW}/src/{name}")

    for dest in WOBKOT_FILES:
        rel = dest[len("vendor/wobkot/"):]
        add(dest, f"{WOBKOT_RAW}/{rel}")

    for version in OFFSETS:
        add(f"offsets/{version}.js", f"{REMOTE_LOADER_RAW}/offsets/{version}.js")

    add("payloads/autoload.js", f"{AUTOLOADER_RAW}/payloads/autoload.js")
    add("payloads/autoloader.js", f"{AUTOLOADER_RAW}/payloads/autoloader.js")
    add("payloads/relapse.js", f"{REMOTE_LOADER_RAW}/payloads/relapse.js")
    add("payloads/pldmgr.elf", PLDMGR_URL, sha256=PLDMGR_SHA256)

    add("shared/README.md", f"{REMOTE_LOADER_RAW}/shared/README.md")
    add(
        f"shared/{ELLDR_ELF}",
        ELLDR_URL,
        sha256=ELLDR_SHA256,
    )
    add(
        "shared/kexp-v0.8-24cf6e5.bin",
        f"{REMOTE_LOADER_RAW}/shared/kexp-v0.8-24cf6e5.bin",
    )

    add(UNIFIED_ELF, UNIFIED_URL, sha256=UNIFIED_SHA256)
    return files


def prune_offsets(assets: Path, wanted: set[str]) -> None:
    directory = assets / "offsets"
    if not directory.is_dir():
        return
    for path in sorted(directory.glob("*.js")):
        if path.name not in wanted:
            path.unlink()
            print(f"removed stale offsets/{path.name}")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Fetch and stage the pinned PS5 WebKit Autoloader assets."
    )
    parser.add_argument("--dest", type=Path, default=DEFAULT_ASSETS,
                        help="assets directory (default: app/src/main/assets)")
    parser.add_argument("--build-time", default=DEFAULT_BUILD_TIME,
                        help="value stamped into index.html")
    parser.add_argument("--check", action="store_true",
                        help="verify the files on disk instead of writing")
    parser.add_argument("--prune", action="store_true",
                        help="delete offsets/*.js files that are not pinned")
    args = parser.parse_args()

    assets: Path = args.dest.resolve()
    if not assets.is_dir():
        print(f"error: {assets} does not exist", file=sys.stderr)
        return 2

    print(
        f"PS5 WebKit Autoloader {AUTOLOADER_TAG} · remote-loader "
        f"{REMOTE_LOADER_COMMIT[:7]} · wobkot {WOBKOT_COMMIT[:7]}"
    )
    files = collect(args.build_time)

    changed = 0
    for dest, data in files:
        target = assets / dest
        if args.check:
            if not target.is_file():
                print(f"missing  {dest}")
                changed += 1
            elif target.read_bytes() != data:
                print(f"differs  {dest}")
                changed += 1
            continue
        if target.is_file() and target.read_bytes() == data:
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        changed += 1
        print(f"wrote    {dest} ({len(data)} bytes)")

    if args.prune and not args.check:
        prune_offsets(assets, {f"{version}.js" for version in OFFSETS})

    if args.check:
        print(f"{len(files) - changed}/{len(files)} assets up to date")
        return 1 if changed else 0

    print(f"done: {len(files)} assets staged, {changed} changed")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
