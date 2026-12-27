from __future__ import annotations

import base64
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
import hashlib
import hmac
import os
import re
from typing import Any, Literal

from .abstractions import DeviceStore
from .domain import canonical_id
from .errors import forbidden, unauthorized

API_KEY_RE = re.compile(r"\Ask_[A-Za-z0-9_-]{32}\Z")


@dataclass(frozen=True, slots=True)
class AuthIdentity:
    kind: Literal["server", "device"]
    device_id: str | None = None


def generate_api_key() -> str:
    """Generate a fresh `sk_` + 24 random bytes in unpadded base64url."""
    token = base64.urlsafe_b64encode(os.urandom(24)).rstrip(b"=").decode("ascii")
    return f"sk_{token}"


def hash_api_key(key: str) -> str:
    """Lowercase hex SHA-256 digest of a plain key or token."""
    return hashlib.sha256(key.encode("utf-8")).hexdigest()


def safe_equal(a: str, b: str) -> bool:
    """Constant-time string comparison via hmac.compare_digest."""
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


def verify_api_key(plain: str, stored_hash: str | None) -> bool:
    if not stored_hash or not isinstance(stored_hash, str):
        return False
    try:
        a = bytes.fromhex(hash_api_key(plain))
        b = bytes.fromhex(stored_hash)
    except ValueError:
        return False
    if len(a) != len(b):
        return False
    return hmac.compare_digest(a, b)


def get_header(source: Any, name: str) -> str | None:
    """Extract a header value case-insensitively from dict, ASGI headers, or request-like object."""
    target = name.lower()
    headers = getattr(source, "headers", source)
    if isinstance(headers, Mapping):
        # Fast path for exact or lowercase match
        if name in headers:
            val = headers[name]
            return str(val) if val is not None else None
        if target in headers:
            val = headers[target]
            return str(val) if val is not None else None
        for k, v in headers.items():
            if str(k).lower() == target:
                return str(v) if v is not None else None
        return None
    if hasattr(headers, "get") and callable(headers.get):
        val = headers.get(name)
        if val is None:
            val = headers.get(target)
        return str(val) if val is not None else None
    if isinstance(headers, Sequence):
        for item in headers:
            if isinstance(item, (tuple, list)) and len(item) == 2:
                raw_k, raw_v = item
                k_str = (
                    raw_k.decode("latin-1")
                    if isinstance(raw_k, (bytes, bytearray))
                    else str(raw_k)
                )
                if k_str.lower() == target:
                    return (
                        raw_v.decode("latin-1")
                        if isinstance(raw_v, (bytes, bytearray))
                        else str(raw_v)
                    )
    return None


def verify_server_secret(request_or_headers: Any, expected: str) -> bool:
    """Verify `x-server-secret` or `Authorization: Bearer <secret>` in constant time."""
    if not expected:
        return False
    header_secret = get_header(request_or_headers, "x-server-secret")
    if header_secret is None:
        auth = get_header(request_or_headers, "authorization")
        if auth is not None and len(auth) >= 7 and auth[:7].lower() == "bearer ":
            header_secret = auth[7:]
    if not header_secret:
        return False
    return safe_equal(header_secret, expected)


def extract_api_key(request_or_headers: Any) -> str | None:
    return get_header(request_or_headers, "x-api-key")


def require_server(request_or_headers: Any, server_secret: str) -> AuthIdentity:
    if not verify_server_secret(request_or_headers, server_secret):
        raise unauthorized("Missing or invalid server secret")
    return AuthIdentity(kind="server")


async def resolve_device_by_api_key(
    devices: DeviceStore,
    api_key: str | None,
) -> str | None:
    if not api_key or not API_KEY_RE.fullmatch(api_key):
        return None
    target = await devices.get_by_api_key_hash(hash_api_key(api_key))
    if target is None or not target.api_key_hash:
        return None
    if not verify_api_key(api_key, target.api_key_hash):
        return None
    return canonical_id(target.id)


async def require_device_access(
    devices: DeviceStore,
    request_or_headers: Any,
    device_id: str,
    server_secret: str,
) -> AuthIdentity:
    if verify_server_secret(request_or_headers, server_secret):
        return AuthIdentity(kind="server")
    api_key = extract_api_key(request_or_headers)
    if api_key:
        resolved = await resolve_device_by_api_key(devices, api_key)
        if resolved is not None and resolved == canonical_id(device_id):
            return AuthIdentity(kind="device", device_id=resolved)
    raise forbidden("Invalid or missing credentials")
