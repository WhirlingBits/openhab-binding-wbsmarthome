#!/usr/bin/env python3
"""addons.json for the "JSON 3rd Party Add-on Service" of openHAB (Settings > System Settings > JSON 3rd Party Add-on Service).

    tools/make_store.py --version 1.1.0 \
        --jar-url https://github.com/WhirlingBits/openhab-binding-wbsmarthome/releases/download/v1.1.0/org.openhab.binding.wbsmarthome-1.1.0.jar \
        -o addons.json

Format checked against openHAB 5.2.4 (org.openhab.core.addon.marketplace, JsonAddonService):
- the uid without "json:" (openHAB adds it), the url must end with ".jar"
- compatible_versions / content_type are snake_case (the other fields camelCase)
- entries without maturity "stable" are hidden unless "Show Non-Stable Add-ons" is enabled
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def openhab_version(pom: Path) -> str:
    """Version of the openHAB parent POM the binding is built against."""
    root = ET.parse(pom).getroot()
    version = root.findtext("m:parent/m:version", namespaces=POM_NS)
    if not version:
        raise SystemExit(f"{pom}: no parent version")
    return version.strip()


def compatible_range(oh_version: str) -> str:
    """Bundles are built against one openHAB minor release: [5.2.0;5.3.0)"""
    m = re.match(r"(\d+)\.(\d+)", oh_version)
    if m is None:
        raise SystemExit(f"cannot parse openHAB version {oh_version}")
    major, minor = int(m.group(1)), int(m.group(2))
    return f"[{major}.{minor}.0;{major}.{minor + 1}.0)"


def store_entry(version: str, jar_url: str, compatible: str, maturity: str) -> dict:
    if not jar_url.endswith(".jar"):
        raise SystemExit("the jar URL must end with .jar (openHAB derives the type from it)")
    return {
        "uid": "binding-wbsmarthome",
        "id": "wbsmarthome",
        "type": "binding",
        "title": "WB Smarthome",
        "description": "Whirlingbits devices over the WB Smarthome local API: local push, mDNS discovery, "
                       "battery powered devices (hub connection), firmware updates.",
        "keywords": "whirlingbits, esp32, esp-idf, local api, battery",
        "link": "https://github.com/WhirlingBits/openhab-binding-wbsmarthome",
        "version": version,
        "compatible_versions": compatible,
        "author": "Whirlingbits",
        "maturity": maturity,
        "content_type": "application/vnd.openhab.bundle",
        "connection": "local",
        "url": jar_url,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--version", required=True, help="version of the binding (the tag without v)")
    parser.add_argument("--jar-url", required=True, help="download URL of the jar")
    parser.add_argument("--pom", type=Path, default=Path(__file__).resolve().parent.parent / "pom.xml")
    parser.add_argument("--compatible", help="openHAB version range (default: minor release of the parent POM)")
    parser.add_argument("--maturity", default="stable", help="stable, beta, alpha (non-stable ones are hidden)")
    parser.add_argument("-o", "--output", type=Path)
    args = parser.parse_args()

    compatible = args.compatible or compatible_range(openhab_version(args.pom))
    text = json.dumps([store_entry(args.version, args.jar_url, compatible, args.maturity)], indent=2) + "\n"
    if args.output:
        args.output.write_text(text, encoding="utf-8")
        print(f"{args.output}: {args.version}, openHAB {compatible}", file=sys.stderr)
    else:
        sys.stdout.write(text)


if __name__ == "__main__":
    main()
