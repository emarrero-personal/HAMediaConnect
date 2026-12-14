"""Entity actions for spoken notifications."""
from urllib.parse import urlsplit
import ipaddress
import re

import voluptuous as vol

from homeassistant.core import callback

from .const import DOMAIN


def alert_url(value):
    """Accept only bounded absolute HTTP(S) audio URLs, without credentials."""
    if not isinstance(value, str) or not 0 < len(value) <= 2048:
        raise vol.Invalid("Enter an HTTP(S) audio URL")
    try:
        parsed = urlsplit(value)
        if (not value.startswith(("http://", "https://")) or not parsed.hostname
                or parsed.username is not None or parsed.password is not None
                or "#" in value or parsed.port == 0
                or any(c.isspace() or c == "\\" or ord(c) < 32 for c in value)):
            raise ValueError
        host = parsed.hostname
        if ":" in host:
            ipaddress.IPv6Address(host)
            authority = f"[{host}]"
        else:
            if not re.fullmatch(r"[A-Za-z0-9.-]+", host):
                raise ValueError
            authority = host
        if parsed.port is not None:
            authority += f":{parsed.port}"
        if parsed.netloc.lower() != authority.lower():
            raise ValueError
    except ValueError:
        raise vol.Invalid("Enter an HTTP(S) audio URL without credentials or a fragment") from None
    return value


TTS_NOTIFY_SCHEMA = {
    vol.Required("tts_entity_id"): vol.All(str, vol.Match(r"^tts\.[a-z0-9_]+$")),
    vol.Required("message"): vol.All(str, vol.Length(min=1, max=4096)),
    vol.Optional("pre_message_url"): alert_url,
    vol.Optional("language"): vol.All(str, vol.Length(min=1, max=128)),
    vol.Optional("options"): dict,
    vol.Optional("cache", default=True): bool,
}


@callback
def async_setup_services(hass):
    """Let HA resolve targets and enforce entity-control permissions."""
    from homeassistant.helpers import service

    service.async_register_platform_entity_service(
        hass, DOMAIN, "tts_notify", entity_domain="media_player",
        schema=TTS_NOTIFY_SCHEMA, func="async_tts_notify",
    )
