"""Tests for the Fire TV network remote client."""
from __future__ import annotations

import logging
from contextlib import contextmanager
from typing import Any, Iterator
from unittest.mock import MagicMock, patch

import aiohttp
import pytest
from homeassistant.core import HomeAssistant
from multidict import CIMultiDict
from pytest_homeassistant_custom_component.test_util.aiohttp import AiohttpClientMockResponse

from custom_components.fire2mqtt import network_remote
from custom_components.fire2mqtt.network_remote import (
    FireTvNetworkRemote,
    NetworkRemoteAuthError,
    NetworkRemoteError,
    NetworkRemoteUnreachable,
    _API_KEY,
    _WAKE_ATTEMPTS,
    usable_host,
)

HOST = "10.0.0.50"
TOKEN = "tok-example"
PIN = "1234-5678"

CONTROL_URL = f"https://{HOST}:8080"
WAKE_URL = f"http://{HOST}:8009/apps/FireTVRemote"


def _connector_error() -> aiohttp.ClientConnectorError:
    """An aiohttp error for a connection that was never opened."""
    return aiohttp.ClientConnectorError(
        connection_key=MagicMock(), os_error=OSError("connection refused")
    )


def _no_sleep():
    """Patch the retry pause away so the wake-retry tests stay fast."""
    return patch.object(network_remote, "_WAKE_INTERVAL", 0.0)


@contextmanager
def _recorded_posts() -> Iterator[list[dict[str, Any]]]:
    """Patch the client's session so every ``post`` keyword argument is recorded."""
    calls: list[dict[str, Any]] = []
    get_session = network_remote.async_get_clientsession

    def _get_session_recording(hass: HomeAssistant, *args: Any, **kwargs: Any) -> Any:
        session = get_session(hass, *args, **kwargs)
        real_post = session.post

        def _post(url: Any, **post_kwargs: Any) -> Any:
            calls.append({"url": str(url), **post_kwargs})
            return real_post(url, **post_kwargs)

        session.post = _post
        return session

    with patch.object(network_remote, "async_get_clientsession", _get_session_recording):
        yield calls


def _fail_then_ok(
    aioclient_mock: Any, method: str, url: str, first_exc: BaseException, json: dict | None = None
) -> None:
    """Register a POST that raises `first_exc` once, then answers 200."""
    calls = 0

    async def _side_effect(_method, _url, _data):
        nonlocal calls
        calls += 1
        if calls == 1:
            return AiohttpClientMockResponse(method=_method, url=_url, exc=first_exc)
        return AiohttpClientMockResponse(
            method=_method, url=_url, status=200, json=json if json is not None else {}
        )

    aioclient_mock.request(method, url, side_effect=_side_effect)


@pytest.fixture
def remote(hass: HomeAssistant) -> FireTvNetworkRemote:
    """A client for a paired TV."""
    return FireTvNetworkRemote(hass, HOST, token=TOKEN)


async def test_send_action_posts_once_with_headers(
    hass: HomeAssistant, aioclient_mock: Any
) -> None:
    """The action goes to the control port with the API key and the pairing token."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", status=200, json={})
    client = FireTvNetworkRemote(hass, HOST, token=TOKEN)

    await client.async_send_action("HOME")

    assert aioclient_mock.call_count == 1
    method, url, _data, headers = aioclient_mock.mock_calls[0]
    assert method == "POST"
    assert str(url) == f"{CONTROL_URL}/v1/FireTV?action=HOME"
    hdrs = CIMultiDict(headers)
    assert hdrs["X-Api-Key"] == _API_KEY
    assert hdrs["X-Client-Token"] == TOKEN


async def test_request_pin_sends_friendly_name_without_token(
    hass: HomeAssistant, aioclient_mock: Any
) -> None:
    """The PIN request carries the friendly name and no pairing token."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV/pin/display", status=200, json={})
    client = FireTvNetworkRemote(hass, HOST)

    await client.async_request_pin()

    assert aioclient_mock.call_count == 1
    _method, url, data, headers = aioclient_mock.mock_calls[0]
    assert str(url) == f"{CONTROL_URL}/v1/FireTV/pin/display"
    assert data == {"friendlyName": "Home Assistant"}
    assert "x-client-token" not in CIMultiDict(headers)


async def test_verify_pin_returns_the_token(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """The reply's description is the client token."""
    aioclient_mock.post(
        f"{CONTROL_URL}/v1/FireTV/pin/verify", status=200, json={"description": TOKEN}
    )

    assert await remote.async_verify_pin(PIN) == TOKEN

    assert aioclient_mock.call_count == 1
    _method, _url, data, _headers = aioclient_mock.mock_calls[0]
    assert data == {"pin": PIN}


@pytest.mark.parametrize("status", [400, 403])
async def test_verify_pin_client_error_is_auth(
    remote: FireTvNetworkRemote, aioclient_mock: Any, status: int
) -> None:
    """Every 4xx on the verify call means the PIN or the key was refused."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV/pin/verify", status=status, json={})

    with pytest.raises(NetworkRemoteAuthError):
        await remote.async_verify_pin(PIN)


async def test_verify_pin_ok_description_is_auth(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """A 200 reply of "OK" means the PIN was not accepted either."""
    aioclient_mock.post(
        f"{CONTROL_URL}/v1/FireTV/pin/verify", status=200, json={"description": "OK"}
    )

    with pytest.raises(NetworkRemoteAuthError):
        await remote.async_verify_pin(PIN)


async def test_send_action_403_is_auth(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """The TV refusing the pairing key on an action is an auth error."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", status=403, json={})

    with pytest.raises(NetworkRemoteAuthError):
        await remote.async_send_action("HOME")


async def test_send_action_400_is_plain_error(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """A 400 on an action is just "the TV answered unexpectedly"."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", status=400, json={})

    with pytest.raises(NetworkRemoteError) as err:
        await remote.async_send_action("HOME")
    assert not isinstance(err.value, NetworkRemoteAuthError)
    assert not isinstance(err.value, NetworkRemoteUnreachable)


async def test_connection_refused_then_ok(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """A refused connection wakes the TV, and the action then goes through."""
    _fail_then_ok(aioclient_mock, "post", f"{CONTROL_URL}/v1/FireTV", _connector_error())
    aioclient_mock.post(WAKE_URL, status=200, json={})

    with _no_sleep():
        await remote.async_send_action("HOME")

    wake_calls = [c for c in aioclient_mock.mock_calls if str(c[1]) == WAKE_URL]
    assert len(wake_calls) == 1
    assert aioclient_mock.call_count == 3


async def test_connection_refused_always(
    remote: FireTvNetworkRemote, aioclient_mock: Any
) -> None:
    """When the TV never opens a connection, it is unreachable after one wake and the retries."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", exc=_connector_error())
    aioclient_mock.post(WAKE_URL, status=200, json={})

    with _no_sleep():
        with pytest.raises(NetworkRemoteUnreachable):
            await remote.async_send_action("HOME")

    action_calls = [c for c in aioclient_mock.mock_calls if str(c[1]).startswith(CONTROL_URL)]
    wake_calls = [c for c in aioclient_mock.mock_calls if str(c[1]) == WAKE_URL]
    assert len(action_calls) == 1 + _WAKE_ATTEMPTS
    assert len(wake_calls) == 1


async def test_connection_timeout_then_ok(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """A connect timeout means the request never went out, so it is retried after a wake."""
    _fail_then_ok(
        aioclient_mock,
        "post",
        f"{CONTROL_URL}/v1/FireTV",
        aiohttp.ConnectionTimeoutError(MagicMock()),
    )
    aioclient_mock.post(WAKE_URL, status=200, json={})

    with _no_sleep():
        await remote.async_send_action("HOME")

    wake_calls = [c for c in aioclient_mock.mock_calls if str(c[1]) == WAKE_URL]
    assert len(wake_calls) == 1


async def test_wake_fails(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """A TV that does not even answer the wake port is unreachable."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", exc=_connector_error())
    aioclient_mock.post(WAKE_URL, exc=_connector_error())

    with _no_sleep():
        with pytest.raises(NetworkRemoteUnreachable):
            await remote.async_send_action("HOME")


@pytest.mark.parametrize(
    "exc",
    [
        aiohttp.ServerDisconnectedError(),
        TimeoutError("read timeout"),
    ],
    ids=["disconnected", "timeout"],
)
async def test_maybe_delivered_errors_are_not_retried(
    remote: FireTvNetworkRemote, aioclient_mock: Any, exc: BaseException
) -> None:
    """A request that may have arrived is never sent again, and never wakes the TV."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", exc=exc)

    with pytest.raises(NetworkRemoteError) as err:
        await remote.async_send_action("HOME")
    assert not isinstance(err.value, NetworkRemoteUnreachable)
    assert aioclient_mock.call_count == 1


async def test_exception_messages_hide_secrets(remote: FireTvNetworkRemote, aioclient_mock: Any) -> None:
    """No error message leaks the token or the PIN."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV/pin/verify", status=403, json={})
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", exc=TimeoutError(TOKEN))

    with pytest.raises(NetworkRemoteAuthError) as auth_err:
        await remote.async_verify_pin(PIN)
    with pytest.raises(NetworkRemoteError) as send_err:
        await remote.async_send_action("HOME")

    for err in (auth_err.value, send_err.value):
        assert TOKEN not in str(err)
        assert PIN not in str(err)


# ── which address may be sent to ────────────────────────────────────────────


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        ("192.168.1.50", "192.168.1.50"),
        (" 192.168.1.50 ", "192.168.1.50"),
        ("unknown", None),
        ("", None),
        (None, None),
        (5, None),
        ("tv.local", None),
        ("0.0.0.0", None),
        ("127.0.0.1", None),
        ("224.0.0.1", None),
        ("192.168.1.50:80", None),
    ],
    ids=[
        "ipv4",
        "padded",
        "unknown-text",
        "empty",
        "none",
        "int",
        "hostname",
        "unspecified",
        "loopback",
        "multicast",
        "with-port",
    ],
)
def test_usable_host(value: Any, expected: str | None) -> None:
    """Only a literal routable IPv4 address may receive the pairing key or a PIN."""
    assert usable_host(value) == expected


async def test_wake_post_does_not_follow_redirects(
    remote: FireTvNetworkRemote, aioclient_mock: Any
) -> None:
    """The wake POST is sent without following redirects."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", exc=_connector_error())
    aioclient_mock.post(WAKE_URL, status=200, json={})

    with _no_sleep(), _recorded_posts() as posts:
        with pytest.raises(NetworkRemoteUnreachable):
            await remote.async_send_action("HOME")

    wake = [p for p in posts if p["url"] == WAKE_URL]
    assert wake and all(p["allow_redirects"] is False for p in wake)


async def test_control_post_does_not_follow_redirects(
    remote: FireTvNetworkRemote, aioclient_mock: Any
) -> None:
    """The control POST is sent without following redirects."""
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", status=200, json={})

    with _recorded_posts() as posts:
        await remote.async_send_action("HOME")

    control = [p for p in posts if p["url"].startswith(CONTROL_URL)]
    assert control and all(p["allow_redirects"] is False for p in control)


@pytest.mark.parametrize(
    ("status", "exc"),
    [(200, None), (403, None), (None, TimeoutError("read timeout"))],
    ids=["success", "forbidden", "timeout"],
)
async def test_debug_log_hides_the_pin_and_the_token(
    hass: HomeAssistant, aioclient_mock: Any, caplog: Any, status: int | None, exc: BaseException | None
) -> None:
    """Even with DEBUG on, neither the PIN nor the pairing key reaches the log."""
    kwargs: dict[str, Any] = {}
    if exc is not None:
        kwargs["exc"] = exc
    else:
        kwargs["status"] = status
        kwargs["json"] = {"description": TOKEN} if status == 200 else {}

    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV/pin/verify", **kwargs)
    # The token also travels in a header on an action, so that path runs too.
    aioclient_mock.post(f"{CONTROL_URL}/v1/FireTV", status=200, json={})
    client = FireTvNetworkRemote(hass, HOST, token=TOKEN)

    with caplog.at_level(logging.DEBUG):
        try:
            await client.async_verify_pin(PIN)
        except NetworkRemoteError:
            pass
        try:
            await client.async_send_action("HOME")
        except NetworkRemoteError:
            pass

    assert aioclient_mock.call_count >= 2
    assert PIN not in caplog.text
    assert TOKEN not in caplog.text
