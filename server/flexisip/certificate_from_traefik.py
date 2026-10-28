#!/usr/bin/env python3
"""Copy one existing Traefik certificate into Flexisip's private TLS directory."""
import argparse
import base64
import json
import os
from pathlib import Path
import subprocess
import tempfile


def export(acme_path, host, destination):
    acme = json.loads(acme_path.read_text())
    certificates = [c for resolver in acme.values() if isinstance(resolver, dict)
                    for c in resolver.get("Certificates", [])]
    matches = [c for c in certificates if host == c["domain"]["main"]
               or host in c["domain"].get("sans", [])]
    if len(matches) != 1:
        raise ValueError(f"Expected exactly one existing certificate for {host}; found {len(matches)}")
    cert = base64.b64decode(matches[0]["certificate"], validate=True)
    key = base64.b64decode(matches[0]["key"], validate=True)
    destination.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination) as temporary:
        certificate = Path(temporary) / "fullchain.pem"
        private_key = Path(temporary) / "privkey.pem"
        certificate.write_bytes(cert)
        private_key.write_bytes(key)
        certificate.chmod(0o600)
        private_key.chmod(0o600)
        def openssl(*args):
            return subprocess.check_output(["openssl", *args], stderr=subprocess.PIPE)
        hostname_check = openssl("x509", "-in", str(certificate), "-noout", "-checkhost", host)
        if b"does match certificate" not in hostname_check:
            raise ValueError("Certificate does not match the requested hostname")
        openssl("x509", "-in", str(certificate), "-noout", "-checkend", "86400")
        public_cert = openssl("x509", "-in", str(certificate), "-pubkey", "-noout")
        public_key = openssl("pkey", "-in", str(private_key), "-pubout")
        if public_cert != public_key:
            raise ValueError("Certificate and private key do not match")
        changed = False
        for staged, name, content in ((private_key, "privkey.pem", key), (certificate, "fullchain.pem", cert)):
            target = destination / name
            if not target.exists() or target.read_bytes() != content:
                staged.replace(target)
                changed = True
        if changed:
            print(f"Updated Flexisip TLS certificate for {host}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--acme", type=Path, required=True)
    parser.add_argument("--host", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    os.umask(0o077)
    export(args.acme, args.host, args.output)
