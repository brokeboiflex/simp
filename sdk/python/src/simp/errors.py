from __future__ import annotations

from typing import Any


class HttpError(Exception):
    """Protocol-level HTTP error carrying an HTTP status code and wire body."""

    status: int
    message: str
    body: dict[str, Any] | None

    def __init__(
        self,
        status: int,
        message: str,
        body: dict[str, Any] | None = None,
    ) -> None:
        super().__init__(message)
        self.status = status
        self.message = message
        self.body = body


class IndeterminateDispatchError(Exception):
    """Raised when command commit status cannot be verified after a storage failure."""


def bad_request(message: str, extra: dict[str, Any] | None = None) -> HttpError:
    body: dict[str, Any] = {"success": False, "error": message}
    if extra:
        body.update(extra)
    return HttpError(400, message, body)


def unauthorized(message: str = "Unauthorized") -> HttpError:
    return HttpError(401, message, {"success": False, "error": message})


def forbidden(message: str = "Forbidden") -> HttpError:
    return HttpError(403, message, {"success": False, "error": message})


def not_found(message: str = "Not Found") -> HttpError:
    return HttpError(404, message, {"success": False, "error": message})


def conflict(message: str = "Conflict") -> HttpError:
    return HttpError(409, message, {"success": False, "error": message})


def gone(message: str = "Gone") -> HttpError:
    return HttpError(410, message, {"success": False, "error": message})


def payload_too_large(message: str = "Request body too large") -> HttpError:
    return HttpError(413, message, {"success": False, "error": message})


def too_many_requests(message: str = "Too many requests") -> HttpError:
    return HttpError(429, message, {"success": False, "error": message})


def to_response(err: BaseException) -> tuple[int, dict[str, Any]]:
    if isinstance(err, HttpError):
        body = err.body if err.body is not None else {"success": False, "error": err.message}
        return err.status, body
    return 500, {"success": False, "error": "Internal server error"}
