"""Spoken notifications: validation, feature negotiation, and atomic delivery."""
import sys
import types
from unittest.mock import AsyncMock, Mock

import pytest
import voluptuous as vol

from test_media_player import platform  # noqa: F401 - fixture
from test_transfer import transfer_registry, install_tts
from test_registry import connection
from test_websocket_api import ws_module, env, register, msg  # noqa: F401 - fixtures

FEATURES = ("media_transfer_v1", "playback_report_v1", "announcement_alert_v1")
ALERT = "http://192.0.2.1/chime.wav?token=fixture"


@pytest.fixture
def services(platform):
    return sys.modules["custom_components.hamediaconnect.services"]


@pytest.mark.parametrize("url", [ALERT, "https://example.com/chime.mp3", "http://[::1]:8123/a.wav"])
def test_alert_urls_allow_http_media_and_https(services, url):
    assert services.alert_url(url) == url


@pytest.mark.parametrize("url", [None, 123, "", "a" * 2049, "file:///tmp/a", "/local/a.mp3",
    "https://user:secret@example.com/a", "https://@example.com/a", "https://example.com/a#fragment",
    "https://example.com/a#", "https://example.com:0/a", "https://example.com:70000/a",
    "https://[::1/a", "https://example.com/a\nb", "https://example.com\\a", "https:///a",
    "https://example.com:/a", "https://[::1]junk/a", "https://bad_host/a"])
def test_invalid_alert_url_is_rejected_without_echoing_it(services, url):
    with pytest.raises(vol.Invalid) as err:
        services.alert_url(url)
    assert "secret" not in str(err.value)


def test_service_schema_requires_provider_message_and_valid_fields(services):
    schema = vol.Schema(services.TTS_NOTIFY_SCHEMA)
    assert schema({"tts_entity_id": "tts.cloud", "message": "hello"})["cache"] is True
    for data in ({}, {"message": "hello"}, {"tts_entity_id": "media_player.phone", "message": "hello"},
                 {"tts_entity_id": "tts.cloud", "message": ""},
                 {"tts_entity_id": "tts.cloud", "message": "x" * 4097},
                 {"tts_entity_id": "tts.cloud", "message": "hi", "options": []},
                 {"tts_entity_id": "tts.cloud", "message": "hi", "cache": "yes"},
                 {"tts_entity_id": "tts.cloud", "message": "hi", "unexpected": True}):
        with pytest.raises(vol.Invalid):
            schema(data)


def install_generator(monkeypatch, side_effect=None):
    source = types.ModuleType("homeassistant.components.tts.media_source")
    source.generate_media_source_id = Mock(return_value="media-source://tts/cloud?message=private", side_effect=side_effect)
    monkeypatch.setitem(sys.modules, source.__name__, source)
    return source.generate_media_source_id


@pytest.mark.parametrize("alert", [None, ALERT])
async def test_notify_generates_speech_and_dispatches_one_transfer(platform, monkeypatch, alert):
    install_tts(monkeypatch, ("mp3", b"ID3"))
    generate = install_generator(monkeypatch)
    registry, entity = transfer_registry(platform, features=FEATURES)
    await entity.async_tts_notify("tts.cloud", "private", pre_message_url=alert,
                                  language="en-US", options={"voice": "fixture"}, cache=False)
    generate.assert_called_once_with(entity.hass, "private", engine="tts.cloud", language="en-US",
                                     options={"voice": "fixture"}, cache=False)
    command = registry.dispatch.call_args.args[1]
    registry.dispatch.assert_called_once()
    assert command["announce"] is True and command["transfer_id"] == "t" * 22
    assert command["media_title"] == "Announcement"
    assert command.get("pre_message_url") == alert
    assert ("pre_message_url" in command) == (alert is not None)
    assert "private" not in str(command)


@pytest.mark.parametrize("condition", ["offline", "removed", "revoked", "legacy_alert"])
async def test_unavailable_or_unsupported_target_fails_before_render(platform, monkeypatch, condition):
    generate = install_generator(monkeypatch)
    registry, entity = transfer_registry(platform, features=() if condition == "legacy_alert" else FEATURES)
    if condition == "offline":
        registry.players["pixel"].send_command = None
    elif condition == "removed":
        registry.players.clear()
    elif condition == "revoked":
        registry.players["pixel"].revoked = True
    with pytest.raises(platform.HomeAssistantError, match="Connect|Update"):
        await entity.async_tts_notify("tts.cloud", "private", pre_message_url=ALERT)
    generate.assert_not_called()
    registry.dispatch.assert_not_called()


async def test_legacy_client_can_receive_speech_without_an_alert(platform, monkeypatch):
    install_generator(monkeypatch)
    registry, entity = transfer_registry(platform, features=())
    source = sys.modules["homeassistant.components.media_source"]
    source.async_resolve_media = AsyncMock(return_value=types.SimpleNamespace(url="https://ha.example/speech.mp3", mime_type="audio/mpeg"))
    await entity.async_tts_notify("tts.cloud", "private")
    sent = registry.dispatch.call_args.args[1]
    assert sent["announce"] is True
    assert "pre_message_url" not in sent and "transfer_id" not in sent and "request_id" not in sent


@pytest.mark.parametrize("failure", ["provider", "resolve", "dispatch", "rejected", "disconnect"])
async def test_failures_are_actionable_and_do_not_leak_message_or_url(platform, monkeypatch, failure, caplog):
    registry, entity = transfer_registry(platform, features=FEATURES)
    install_tts(monkeypatch, ("mp3", b"ID3"))
    install_generator(monkeypatch, RuntimeError("private secret") if failure == "provider" else None)
    if failure == "resolve":
        entity._async_tts_transfer = AsyncMock(return_value=None)
        sys.modules["homeassistant.components.media_source"].async_resolve_media = AsyncMock(side_effect=ValueError("private secret"))
    elif failure == "dispatch":
        registry.dispatch.side_effect = OSError("private secret")
    elif failure == "rejected":
        registry.dispatch.return_value = False
    elif failure == "disconnect":
        async def render(_):
            registry.players["pixel"].send_command = None
            registry.dispatch.return_value = False
            return registry.transfers.offer.return_value
        entity._async_tts_transfer = render
    with pytest.raises(platform.HomeAssistantError) as err:
        await entity.async_tts_notify("tts.cloud", "private", pre_message_url=ALERT)
    assert "private" not in str(err.value) + caplog.text
    assert "secret" not in str(err.value) + caplog.text
    if failure in ("dispatch", "rejected", "disconnect"):
        registry.transfers.release.assert_called_once()


async def test_registry_requires_negotiated_alert_support_and_valid_announcement(ws_module, env):
    hass, registry = env
    conn = connection()
    device_id = await register(ws_module, hass, conn)
    command = {"action": "play_media", "media_content_id": "https://example.com/speech.wav",
               "pre_message_url": ALERT, "announce": True}
    await ws_module.ws_subscribe(hass, conn, msg("subscribe_commands", device_id, features=[]))
    assert not registry.dispatch(device_id, command)
    conn.send_event.assert_not_called()
    conn.subscriptions[3]()
    await ws_module.ws_subscribe(hass, conn, msg("subscribe_commands", device_id, features=list(FEATURES), id=4))
    assert registry.dispatch(device_id, command)
    conn.send_event.assert_called_once_with(4, command)
    for invalid in ({**command, "announce": False}, {**command, "action": "pause"},
                    {**command, "pre_message_url": "file:///tmp/a"}):
        assert not registry.dispatch(device_id, invalid)
    await registry.revoke(device_id)
    assert not registry.dispatch(device_id, command)
