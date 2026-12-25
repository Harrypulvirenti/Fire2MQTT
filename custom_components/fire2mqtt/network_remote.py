"""Async client for the Fire TV network remote service (the HTTP API on port 8080).

This is the counterpart of the APK side: instead of publishing state over MQTT it *drives* the TV —
asking it to show a pairing PIN, exchanging that PIN for a client token, and sending remote-control
actions. The service also listens on port 8009 (the "wake" endpoint) which brings a sleeping TV out
of standby; the control port may be closed after the TV has been idle, until it is woken.

Two rules shape this module:

* Nothing here logs or raises with the PIN, the client token or the reply body. Those are secrets,
  and a traceback ends up in the Home Assistant log.
* A request that was **not delivered** (the connection never opened) can safely be retried after a
  wake. A request that *may* have been delivered must never be sent again — a duplicate button press
  is worse than a failed one, and only the TV knows whether the first attempt arrived.
"""
from __future__ import annotations

import asyncio
import ipaddress
from typing import Any

import aiohttp
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.aiohttp_client import async_get_clientsession

_CONTROL_PORT = 8080
_WAKE_PORT = 8009

# Fixed value every client sends, not a secret
_API_KEY = "0987654321"

_WAKE_ATTEMPTS = 10
_WAKE_INTERVAL = 1.0

_TIMEOUT = aiohttp.ClientTimeout(total=8, sock_connect=2)

# The TV refuses an unknown PIN or pairing key with 401/403; a pairing call treats every other 4xx
# the same way, since there is nothing else the user could have done about it.
_AUTH_STATUSES = frozenset({401, 403})
_CLIENT_ERROR_STATUSES = frozenset(range(400, 500))

_FRIENDLY_NAME = "Home Assistant"


class NetworkRemoteError(HomeAssistantError):
    """The TV answered unexpectedly, or it is unknown whether the request arrived."""


class NetworkRemoteUnreachable(NetworkRemoteError):
    """The request was certainly never delivered."""


class NetworkRemoteAuthError(NetworkRemoteError):
    """The TV refused the PIN or the pairing key."""


class _NotDelivered(Exception):
    """Internal marker: the connection never opened, so the request certainly did not arrive."""


def usable_host(value: Any) -> str | None:
    """The address to talk to, when `value` is one; otherwise None.

    Only a literal address is accepted, because the app reports whatever its network stack gave
    it: a *name* could resolve to another machine, and that machine would receive the pairing key
    or the PIN. Unspecified, loopback and multicast addresses are not a TV either.
    """
    if not isinstance(value, str):
        return None
    try:
        address = ipaddress.IPv4Address(value.strip())
    except ValueError:
        return None
    if address.is_unspecified or address.is_loopback or address.is_multicast:
        return None
    return str(address)


class FireTvNetworkRemote:
    """Talk to one Fire TV's network remote service."""

    def __init__(self, hass: HomeAssistant, host: str, token: str | None = None) -> None:
        """Set up the client. The token, when given, is the pairing key from `async_verify_pin`."""
        self._hass = hass
        self._host = host
        self._token = token

    async def async_request_pin(self) -> None:
        """Ask the TV to display a pairing PIN on screen."""
        await self._async_post(
            "/v1/FireTV/pin/display",
            json_body={"friendlyName": _FRIENDLY_NAME},
        )

    async def async_verify_pin(self, pin: str) -> str:
        """Trade a PIN the user typed for the client token; returns the token."""
        reply = await self._async_post(
            "/v1/FireTV/pin/verify",
            json_body={"pin": pin},
            auth_error_on_any_client_error=True,
        )
        description = reply.get("description")
        if not isinstance(description, str) or not description or description == "OK":
            # A real token is never "OK"; other calls answer that, so do not store it.
            raise NetworkRemoteAuthError("The TV did not accept the PIN.")
        return description

    async def async_send_action(self, action: str) -> None:
        """Send one remote-control action to the TV."""
        await self._async_post("/v1/FireTV", params={"action": action})

    async def _async_post(
        self,
        path: str,
        *,
        json_body: dict[str, Any] | None = None,
        params: dict[str, str] | None = None,
        auth_error_on_any_client_error: bool = False,
    ) -> dict[str, Any]:
        """One POST, retried once after a wake when it certainly never went out."""
        try:
            return await self._async_single_post(
                path,
                json_body=json_body,
                params=params,
                auth_error_on_any_client_error=auth_error_on_any_client_error,
            )
        except _NotDelivered:
            pass

        await self._async_wake()

        for _ in range(_WAKE_ATTEMPTS):
            await asyncio.sleep(_WAKE_INTERVAL)
            try:
                return await self._async_single_post(
                    path,
                    json_body=json_body,
                    params=params,
                    auth_error_on_any_client_error=auth_error_on_any_client_error,
                )
            except _NotDelivered:
                continue

        raise NetworkRemoteUnreachable("The Fire TV did not answer after a wake-up call.")

    async def _async_single_post(
        self,
        path: str,
        *,
        json_body: dict[str, Any] | None = None,
        params: dict[str, str] | None = None,
        auth_error_on_any_client_error: bool = False,
    ) -> dict[str, Any]:
        """One POST with no retry of its own; returns the reply body as a dict."""
        headers = {
            "X-Api-Key": _API_KEY,
            "Content-Type": "application/json; charset=utf-8",
            # A kept-open connection can die while the TV sleeps, and then nobody knows whether a
            # press arrived.
            "Connection": "close",
        }
        if self._token is not None:
            headers["X-Client-Token"] = self._token

        url = f"https://{self._host}:{_CONTROL_PORT}{path}"

        try:
            # The TV serves a self-signed certificate, so there is nothing to verify against.
            session = async_get_clientsession(self._hass, verify_ssl=False)
            async with session.post(
                url,
                json=json_body,
                params=params,
                headers=headers,
                timeout=_TIMEOUT,
                allow_redirects=False,
            ) as resp:
                if resp.status in _AUTH_STATUSES or (
                    auth_error_on_any_client_error and resp.status in _CLIENT_ERROR_STATUSES
                ):
                    raise NetworkRemoteAuthError(f"The TV refused the request ({resp.status}).")
                if resp.status != 200:
                    raise NetworkRemoteError(f"The TV answered HTTP {resp.status}.")
                return await self._async_reply_body(resp)
        except (aiohttp.ClientConnectorError, aiohttp.ConnectionTimeoutError):
            # The connection was never opened, so the request is certainly not out there.
            raise _NotDelivered from None
        except (aiohttp.ClientError, TimeoutError):
            # May or may not have reached the TV; sending it again risks a double press.
            raise NetworkRemoteError(
                "No answer from the Fire TV; the request may have arrived."
            ) from None

    @staticmethod
    async def _async_reply_body(resp: aiohttp.ClientResponse) -> dict[str, Any]:
        """Read a reply body as a JSON object; anything else counts as no body."""
        try:
            body = await resp.json(content_type=None)
        except ValueError:
            body = None
        return body if isinstance(body, dict) else {}

    async def _async_wake(self) -> None:
        """Ask the TV to leave standby. Its answer, or lack of one, is all we get."""
        session = async_get_clientsession(self._hass, verify_ssl=False)
        url = f"http://{self._host}:{_WAKE_PORT}/apps/FireTVRemote"
        try:
            # A redirect would send the wake call, and its headers, to another address.
            async with session.post(
                url,
                headers={"Content-Length": "0"},
                timeout=_TIMEOUT,
                allow_redirects=False,
            ):
                pass  # the status is ignored: a TV that wakes says nothing useful
        except (aiohttp.ClientError, TimeoutError):
            raise NetworkRemoteUnreachable("The wake request never reached the TV.") from None
