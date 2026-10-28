#!/usr/bin/env python3
"""Create one private Flexisip instance without overwriting existing credentials."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets


def prepare(host, directory):
    if not re.fullmatch(r"[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?", host):
        raise ValueError("Use a lowercase DNS hostname")
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    credentials_path = directory / "accounts.json"
    if credentials_path.exists():
        accounts = json.loads(credentials_path.read_text())
        if accounts["host"] != host:
            raise ValueError("Existing credentials belong to another host; use a new directory")
    else:
        accounts = {
            "host": host, "port": 5061, "instanceId": secrets.token_hex(8),
            "phone": {"username": "simp", "password": secrets.token_urlsafe(32), "inboundNumber": "1000"},
            "operator": {"username": "1000", "password": secrets.token_urlsafe(32)},
        }
        credentials_path.write_text(json.dumps(accounts, indent=2) + "\n")
        credentials_path.chmod(0o600)
    lines = ["version:1"]
    for account in (accounts["phone"], accounts["operator"]):
        user = account["username"]
        material = f'{user}:{host}:{account["password"]}'.encode()
        lines.append(f"{user}@{host} md5:{hashlib.md5(material).hexdigest()} "
                     f"sha256:{hashlib.sha256(material).hexdigest()} ;")
    (directory / "users.db.txt").write_text("\n".join(lines) + "\n")
    config = Path(__file__).with_name("flexisip.conf.in").read_text()
    config = config.replace("@HOST@", host).replace("@INSTANCE_ID@", accounts["instanceId"])
    (directory / "flexisip.conf").write_text(config)
    for name in ("users.db.txt", "flexisip.conf"):
        (directory / name).chmod(0o600)
    (directory / "tls").mkdir(mode=0o700, exist_ok=True)
    print(f"Prepared {directory}; credentials are in accounts.json (not printed).")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True)
    parser.add_argument("--output", type=Path, default=Path(__file__).with_name("runtime"))
    args = parser.parse_args()
    os.umask(0o077)
    prepare(args.host, args.output)
