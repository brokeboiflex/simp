from __future__ import annotations

import base64
import binascii
from collections.abc import Mapping
from dataclasses import dataclass
import math
import re
from typing import Any, Literal

from .domain import (
    MmsAttachment,
    MmsAttachmentInput,
    has_invalid_text,
    is_uuid,
)
from .errors import bad_request

MAX_MMS_ATTACHMENTS = 20
MAX_MMS_BYTES = 5 * 1024 * 1024
MAX_MMS_SUBJECT = 256
_MAX_SAFE_INT = 9007199254740991  # 2**53 - 1 (JS Number.MAX_SAFE_INTEGER)

_CONTENT_TYPE_RE = re.compile(
    r"\A[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*\Z"
)
_NAME_RE = re.compile(r"\A[^/\\\x00-\x1f\x7f]+\Z")
_INPUT_FIELDS = frozenset({"contentType", "name", "data"})
_METADATA_FIELDS = frozenset({"id", "contentType", "name", "size"})


def _is_content_type(value: Any) -> bool:
    return (
        isinstance(value, str)
        and len(value) <= 127
        and not has_invalid_text(value)
        and bool(_CONTENT_TYPE_RE.fullmatch(value))
    )


def _is_name(value: Any) -> bool:
    return (
        isinstance(value, str)
        and 1 <= len(value) <= 128
        and not has_invalid_text(value)
        and bool(_NAME_RE.fullmatch(value))
    )


@dataclass(slots=True)
class DecodedAttachment:
    content_type: str
    name: str | None
    data: bytes


def decode_attachments(
    value: Any,
    min_items: Literal[0, 1],
    label: str = "",
) -> list[DecodedAttachment]:
    if (
        not isinstance(value, (list, tuple))
        or len(value) < min_items
        or len(value) > MAX_MMS_ATTACHMENTS
    ):
        raise bad_request(
            f"{label}attachments must be an array of {min_items} to {MAX_MMS_ATTACHMENTS} items"
        )

    total = 0
    decoded: list[DecodedAttachment] = []
    for i, item in enumerate(value):
        at = f"{label}attachments[{i}]"
        if isinstance(item, MmsAttachmentInput):
            content_type = item.content_type
            name = item.name
            data = item.data
        elif isinstance(item, Mapping):
            unknown = next((k for k in item.keys() if k not in _INPUT_FIELDS), None)
            if unknown is not None:
                raise bad_request(f"{at}: unknown field {unknown}")
            content_type = item.get("contentType")
            name = item.get("name")
            data = item.get("data")
        else:
            raise bad_request(f"{at} must be an object")

        if not _is_content_type(content_type):
            raise bad_request(
                f"{at}.contentType must be a MIME type without parameters, such as image/jpeg"
            )
        lowered_type = str(content_type).lower()
        if lowered_type == "application/smil":
            raise bad_request(
                f"{at}.contentType application/smil is not allowed; the phone writes the presentation"
            )
        if name is not None and not _is_name(name):
            raise bad_request(
                f"{at}.name must be 1-128 characters without slashes or control characters"
            )
        if not isinstance(data, str) or has_invalid_text(data):
            raise bad_request(f"{at}.data must be standard padded base64")
        try:
            raw = base64.b64decode(data.encode("ascii"), validate=True)
        except (ValueError, binascii.Error, UnicodeEncodeError):
            raise bad_request(f"{at}.data must be standard padded base64") from None
        if base64.b64encode(raw).decode("ascii") != data:
            raise bad_request(f"{at}.data must be standard padded base64")
        if len(raw) == 0:
            raise bad_request(f"{at}.data must hold at least one byte")
        total += len(raw)
        if total > MAX_MMS_BYTES:
            raise bad_request(
                f"{label}attachments exceed {MAX_MMS_BYTES} decoded bytes in total"
            )
        decoded.append(
            DecodedAttachment(
                content_type=lowered_type,
                name=name,
                data=raw,
            )
        )
    return decoded


def parse_subject(
    value: Any,
    min_length: Literal[0, 1],
    label: str = "",
) -> str | None:
    if value is None:
        return None
    if (
        not isinstance(value, str)
        or has_invalid_text(value)
        or len(value) < min_length
        or len(value) > MAX_MMS_SUBJECT
    ):
        raise bad_request(
            f"{label}subject must be {min_length} to {MAX_MMS_SUBJECT} characters"
        )
    return value


def _as_safe_int(value: Any) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if abs(value) <= _MAX_SAFE_INT else None
    if isinstance(value, float):
        if (
            math.isfinite(value)
            and value.is_integer()
            and abs(value) <= _MAX_SAFE_INT
        ):
            return int(value)
        return None
    return None


def is_attachment_metadata(value: Any) -> bool:
    if isinstance(value, MmsAttachment):
        size_int = _as_safe_int(value.size)
        return (
            is_uuid(value.id)
            and _is_content_type(value.content_type)
            and value.content_type == value.content_type.lower()
            and value.content_type != "application/smil"
            and (value.name is None or _is_name(value.name))
            and size_int is not None
            and size_int >= 1
        )
    if not isinstance(value, Mapping):
        return False
    if set(value.keys()) != _METADATA_FIELDS:
        return False
    att_id = value.get("id")
    ct = value.get("contentType")
    name = value.get("name")
    size_int = _as_safe_int(value.get("size"))
    return (
        is_uuid(att_id)
        and _is_content_type(ct)
        and ct == str(ct).lower()
        and ct != "application/smil"
        and (name is None or _is_name(name))
        and size_int is not None
        and size_int >= 1
    )
