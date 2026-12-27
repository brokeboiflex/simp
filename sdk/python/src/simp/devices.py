from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any

from .abstractions import (
    UNSET,
    DeviceStore,
    DeviceUpdate,
    MaybeUnset,
    NewDevice,
    _UnsetType,
)
from .auth import API_KEY_RE, generate_api_key, hash_api_key
from .domain import (
    Device,
    RegisteredDevice,
    canonical_id,
    has_invalid_text,
    is_pg_int4,
    is_uuid,
)
from .errors import HttpError, bad_request, not_found


@dataclass(slots=True)
class RegisterDeviceInput:
    fcm_token: str
    enabled: bool = True
    brand: str | None = None
    manufacturer: str | None = None
    model: str | None = None
    serial: str | None = None
    build_id: str | None = None
    os: str | None = None
    os_version: str | None = None
    app_version_name: str | None = None
    app_version_code: int | None = None
    sim_card_count: int | None = None


@dataclass(slots=True)
class UpdateDeviceInput:
    enabled: MaybeUnset[bool] = UNSET
    fcm_token: MaybeUnset[str | None] = UNSET
    brand: MaybeUnset[str | None] = UNSET
    manufacturer: MaybeUnset[str | None] = UNSET
    model: MaybeUnset[str | None] = UNSET
    serial: MaybeUnset[str | None] = UNSET
    build_id: MaybeUnset[str | None] = UNSET
    os: MaybeUnset[str | None] = UNSET
    os_version: MaybeUnset[str | None] = UNSET
    app_version_name: MaybeUnset[str | None] = UNSET
    app_version_code: MaybeUnset[int | None] = UNSET
    sim_card_count: MaybeUnset[int | None] = UNSET


_CAMEL_TO_SNAKE_STR = {
    "brand": "brand",
    "manufacturer": "manufacturer",
    "model": "model",
    "serial": "serial",
    "buildId": "build_id",
    "build_id": "build_id",
    "os": "os",
    "osVersion": "os_version",
    "os_version": "os_version",
    "appVersionName": "app_version_name",
    "app_version_name": "app_version_name",
}

_CAMEL_TO_SNAKE_INT = {
    "appVersionCode": "app_version_code",
    "app_version_code": "app_version_code",
    "simCardCount": "sim_card_count",
    "sim_card_count": "sim_card_count",
}


_STR_ATTR_TO_WIRE = {
    "brand": "brand",
    "manufacturer": "manufacturer",
    "model": "model",
    "serial": "serial",
    "build_id": "buildId",
    "os": "os",
    "os_version": "osVersion",
    "app_version_name": "appVersionName",
}

_INT_ATTR_TO_WIRE = {
    "app_version_code": "appVersionCode",
    "sim_card_count": "simCardCount",
}


def _validate_register_input(parsed: RegisterDeviceInput) -> RegisterDeviceInput:
    if (
        not isinstance(parsed.fcm_token, str)
        or not parsed.fcm_token
        or not parsed.fcm_token.strip()
        or has_invalid_text(parsed.fcm_token)
    ):
        raise bad_request("fcmToken is required")
    if not isinstance(parsed.enabled, bool):
        raise bad_request("enabled must be a boolean")
    for attr_k, wire_k in _STR_ATTR_TO_WIRE.items():
        v = getattr(parsed, attr_k)
        if v is not None and (not isinstance(v, str) or has_invalid_text(v)):
            raise bad_request(f"Invalid {wire_k}")
    for attr_k, wire_k in _INT_ATTR_TO_WIRE.items():
        v = getattr(parsed, attr_k)
        if v is not None and not is_pg_int4(v, min_val=0):
            raise bad_request(f"Invalid {wire_k}")
    return parsed


def _validate_device_update(patch: DeviceUpdate) -> DeviceUpdate:
    if not isinstance(patch.enabled, _UnsetType) and not isinstance(
        patch.enabled, bool
    ):
        raise bad_request("enabled must be a boolean")
    if not isinstance(patch.fcm_token, _UnsetType):
        v = patch.fcm_token
        if v is not None and (
            not isinstance(v, str) or not v.strip() or has_invalid_text(v)
        ):
            raise bad_request("fcmToken must be a non-empty string or null")
    if not isinstance(patch.api_key_hash, _UnsetType):
        v = patch.api_key_hash
        if v is not None and (not isinstance(v, str) or has_invalid_text(v)):
            raise bad_request("Invalid apiKeyHash")
    for attr_k, wire_k in _STR_ATTR_TO_WIRE.items():
        v = getattr(patch, attr_k)
        if not isinstance(v, _UnsetType) and v is not None:
            if not isinstance(v, str) or has_invalid_text(v):
                raise bad_request(f"Invalid {wire_k}")
    for attr_k, wire_k in _INT_ATTR_TO_WIRE.items():
        v = getattr(patch, attr_k)
        if not isinstance(v, _UnsetType) and v is not None:
            if not is_pg_int4(v, min_val=0):
                raise bad_request(f"Invalid {wire_k}")
    return patch


def _parse_register_input(raw: RegisterDeviceInput | Mapping[str, Any]) -> RegisterDeviceInput:
    if isinstance(raw, RegisterDeviceInput):
        return _validate_register_input(raw)
    if not isinstance(raw, Mapping):
        raise bad_request("Expected object")
    fcm_token = raw.get("fcmToken") if "fcmToken" in raw else raw.get("fcm_token")
    if (
        not isinstance(fcm_token, str)
        or not fcm_token
        or not fcm_token.strip()
        or has_invalid_text(fcm_token)
    ):
        raise bad_request("fcmToken is required")
    enabled_raw = raw.get("enabled", True)
    if not isinstance(enabled_raw, bool):
        raise bad_request("enabled must be a boolean")
    kwargs: dict[str, Any] = {
        "fcm_token": fcm_token,
        "enabled": enabled_raw,
    }
    for wire_k, attr_k in _CAMEL_TO_SNAKE_STR.items():
        if wire_k in raw:
            v = raw[wire_k]
            if v is not None and (not isinstance(v, str) or has_invalid_text(v)):
                raise bad_request(f"Invalid {wire_k}")
            kwargs[attr_k] = v
    for wire_k, attr_k in _CAMEL_TO_SNAKE_INT.items():
        if wire_k in raw:
            v = raw[wire_k]
            if v is not None and not is_pg_int4(v, min_val=0):
                raise bad_request(f"Invalid {wire_k}")
            kwargs[attr_k] = v
    return _validate_register_input(RegisterDeviceInput(**kwargs))


def _parse_update_input(
    raw: UpdateDeviceInput | DeviceUpdate | Mapping[str, Any],
) -> DeviceUpdate:
    if isinstance(raw, DeviceUpdate):
        return _validate_device_update(raw)
    if isinstance(raw, UpdateDeviceInput):
        return _validate_device_update(
            DeviceUpdate(
                enabled=raw.enabled,
                fcm_token=raw.fcm_token,
                brand=raw.brand,
                manufacturer=raw.manufacturer,
                model=raw.model,
                serial=raw.serial,
                build_id=raw.build_id,
                os=raw.os,
                os_version=raw.os_version,
                app_version_name=raw.app_version_name,
                app_version_code=raw.app_version_code,
                sim_card_count=raw.sim_card_count,
            )
        )
    if not isinstance(raw, Mapping):
        raise bad_request("Expected object")

    patch = DeviceUpdate()
    if "enabled" in raw:
        v = raw["enabled"]
        if not isinstance(v, bool):
            raise bad_request("enabled must be a boolean")
        patch.enabled = v
    if "fcmToken" in raw or "fcm_token" in raw:
        v = raw["fcmToken"] if "fcmToken" in raw else raw["fcm_token"]
        if v is not None and (
            not isinstance(v, str) or not v.strip() or has_invalid_text(v)
        ):
            raise bad_request("fcmToken must be a non-empty string or null")
        patch.fcm_token = v
    for wire_k, attr_k in _CAMEL_TO_SNAKE_STR.items():
        if wire_k in raw:
            v = raw[wire_k]
            if v is not None and (not isinstance(v, str) or has_invalid_text(v)):
                raise bad_request(f"Invalid {wire_k}")
            setattr(patch, attr_k, v)
    for wire_k, attr_k in _CAMEL_TO_SNAKE_INT.items():
        if wire_k in raw:
            v = raw[wire_k]
            if v is not None and not is_pg_int4(v, min_val=0):
                raise bad_request(f"Invalid {wire_k}")
            setattr(patch, attr_k, v)
    return _validate_device_update(patch)


async def register_device(
    devices: DeviceStore,
    input: RegisterDeviceInput | Mapping[str, Any],
    api_key: str | None = None,
) -> RegisteredDevice:
    parsed = _parse_register_input(input)
    plain_key = api_key if api_key is not None else generate_api_key()
    if not API_KEY_RE.fullmatch(plain_key):
        raise ValueError("A device key is sk_ and 24 bytes in base64url")
    key_hash = hash_api_key(plain_key)
    device = await devices.create(
        NewDevice(
            enabled=parsed.enabled,
            fcm_token=parsed.fcm_token,
            api_key_hash=key_hash,
            brand=parsed.brand,
            manufacturer=parsed.manufacturer,
            model=parsed.model,
            serial=parsed.serial,
            build_id=parsed.build_id,
            os=parsed.os,
            os_version=parsed.os_version,
            app_version_name=parsed.app_version_name,
            app_version_code=parsed.app_version_code,
            sim_card_count=parsed.sim_card_count,
        )
    )
    return RegisteredDevice(device=device, api_key=plain_key)


async def update_device(
    devices: DeviceStore,
    device_id: str,
    input: UpdateDeviceInput | DeviceUpdate | Mapping[str, Any],
) -> Device:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    dev_id = canonical_id(device_id)
    patch = _parse_update_input(input)
    if not isinstance(patch.enabled, _UnsetType) and patch.enabled is True:
        current = await devices.get_by_id(dev_id)
        if current is None:
            raise not_found("Device not found")
        if not current.api_key_hash:
            raise HttpError(409, "The device key was revoked; enroll the phone again")
    updated = await devices.update(dev_id, patch)
    if updated is None:
        raise not_found("Device not found")
    return updated


async def revoke_device(
    devices: DeviceStore,
    device_id: str,
    patch: UpdateDeviceInput | DeviceUpdate | Mapping[str, Any] | None = None,
) -> Device:
    if not is_uuid(device_id):
        raise bad_request("Invalid device id")
    dev_id = canonical_id(device_id)
    if patch is not None:
        parsed = _parse_update_input(patch)
        update_patch = DeviceUpdate(
            enabled=False,
            api_key_hash=None,
            fcm_token=parsed.fcm_token,
            brand=parsed.brand,
            manufacturer=parsed.manufacturer,
            model=parsed.model,
            serial=parsed.serial,
            build_id=parsed.build_id,
            os=parsed.os,
            os_version=parsed.os_version,
            app_version_name=parsed.app_version_name,
            app_version_code=parsed.app_version_code,
            sim_card_count=parsed.sim_card_count,
        )
    else:
        update_patch = DeviceUpdate(enabled=False, api_key_hash=None)
    updated = await devices.update(dev_id, update_patch)
    if updated is None:
        raise not_found("Device not found")
    return updated


async def get_device(devices: DeviceStore, device_id: str) -> Device | None:
    if not is_uuid(device_id):
        return None
    return await devices.get_by_id(canonical_id(device_id))


async def get_devices(devices: DeviceStore) -> list[Device]:
    return await devices.list()


async def require_device(devices: DeviceStore, device_id: str) -> Device:
    device = await get_device(devices, device_id)
    if device is None:
        raise not_found("Device not found")
    return device
