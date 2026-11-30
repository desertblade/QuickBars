"""Read-only media player updated by QuickBars now-playing events."""

from __future__ import annotations

import base64
import binascii
import logging
import math
from datetime import datetime
from typing import Any

from homeassistant.components.media_player import (
    MediaPlayerDeviceClass,
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
    MediaPlayerState,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import Event, HomeAssistant, callback
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.util import dt as dt_util

from .const import COMMAND_EVENT_TYPE, EVENT_TYPE

_LOGGER = logging.getLogger(__name__)
MAX_ENCODED_IMAGE_LENGTH = 2_800_000
MAX_IMAGE_BYTES = 2 * 1024 * 1024


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    """Set up the QuickBars now-playing media player."""
    async_add_entities([QuickBarsNowPlayingMediaPlayer()])


class QuickBarsNowPlayingMediaPlayer(MediaPlayerEntity):
    """Report playback state and expose transport controls."""

    _attr_name = "QuickBars Now Playing"
    _attr_unique_id = "quickbars_now_playing_media_player"
    _attr_icon = "mdi:television-play"
    _attr_device_class = MediaPlayerDeviceClass.TV
    _attr_supported_features = MediaPlayerEntityFeature(0)

    def __init__(self) -> None:
        """Initialize the media player with no received session yet."""
        self._has_received_event = False
        self._image: bytes | None = None
        self._image_content_type: str | None = None
        self._attr_state = None
        self._quickbars_id: str | None = None
        self._attr_app_id = None
        self._attr_app_name = None
        self._attr_media_content_id = None
        self._attr_media_title = None
        self._attr_media_artist = None
        self._attr_media_album_name = None
        self._attr_media_album_artist = None
        self._attr_media_duration = None
        self._attr_media_position = None
        self._attr_media_position_updated_at: datetime | None = None
        self._attr_media_series_title = None
        self._attr_media_season = None
        self._attr_media_episode = None
        self._attr_media_image_hash = None

    @property
    def available(self) -> bool:
        """Become available after QuickBars reports a media session."""
        return self._has_received_event

    async def async_added_to_hass(self) -> None:
        """Subscribe to QuickBars media updates while the entity is loaded."""
        await super().async_added_to_hass()
        self.async_on_remove(self.hass.bus.async_listen(EVENT_TYPE, self._handle_event))

    @callback
    def _handle_event(self, event: Event) -> None:
        """Update standard media-player properties from an event snapshot."""
        data = event.data
        state = data.get("state")
        states = {
            "playing": MediaPlayerState.PLAYING,
            "paused": MediaPlayerState.PAUSED,
            "buffering": MediaPlayerState.BUFFERING,
            "stopped": MediaPlayerState.IDLE,
        }
        if state not in states:
            _LOGGER.debug("Ignoring QuickBars event with unknown playback state")
            return

        self._has_received_event = True
        self._attr_state = states[state]
        self._quickbars_id = _string_or_none(data.get("quickbars_id"))
        self._attr_supported_features = _features_for_commands(
            data.get("media_supported_commands")
        )
        if state in {"playing", "paused", "buffering"}:
            self._attr_supported_features |= MediaPlayerEntityFeature.STOP
        self._attr_app_id = _string_or_none(data.get("app_package"))
        self._attr_app_name = _string_or_none(data.get("app_name"))
        self._attr_media_content_id = _string_or_none(data.get("media_id"))
        self._attr_media_title = _string_or_none(data.get("media_title"))
        self._attr_media_artist = _string_or_none(data.get("media_artist"))
        self._attr_media_album_name = _string_or_none(data.get("media_album_name"))
        self._attr_media_album_artist = _string_or_none(data.get("media_album_artist"))
        self._attr_media_duration = _number_or_none(data.get("media_duration"))
        self._attr_media_position = _number_or_none(data.get("media_position"))
        self._attr_media_position_updated_at = (
            dt_util.utcnow() if self._attr_media_position is not None else None
        )
        self._attr_media_series_title = _string_or_none(data.get("media_series_title"))
        self._attr_media_season = _label_or_none(data.get("media_season"))
        self._attr_media_episode = _label_or_none(data.get("media_episode"))

        self._update_artwork(data)
        self.async_write_ha_state()

    async def async_media_play(self) -> None:
        """Ask QuickBars to resume the active Android media session."""
        self._fire_command("play")

    async def async_media_pause(self) -> None:
        """Ask QuickBars to pause the active Android media session."""
        self._fire_command("pause")

    async def async_media_stop(self) -> None:
        """Ask QuickBars to stop the active Android media session."""
        self._fire_command("stop")

    async def async_media_next_track(self) -> None:
        """Ask QuickBars to skip to the next item."""
        self._fire_command("next")

    async def async_media_previous_track(self) -> None:
        """Ask QuickBars to skip to the previous item."""
        self._fire_command("previous")

    async def async_media_seek(self, position: float) -> None:
        """Ask QuickBars to seek to a media position in seconds."""
        if not math.isfinite(position) or position < 0:
            return
        self._fire_command("seek", position=position)

    def _fire_command(self, command: str, *, position: float | None = None) -> None:
        """Send a command event targeted to the QuickBars TV reporting media."""
        if self._quickbars_id is None:
            _LOGGER.warning("Cannot send playback command before QuickBars identifies this TV")
            return

        data: dict[str, Any] = {
            "quickbars_id": self._quickbars_id,
            "command": command,
        }
        if position is not None:
            data["position"] = position
        self.hass.bus.async_fire(COMMAND_EVENT_TYPE, data)

    def _update_artwork(self, data: dict[str, Any]) -> None:
        """Store validated artwork when the event includes a new image."""
        encoded = data.get("media_artwork_base64")
        content_type = data.get("media_artwork_content_type")
        if encoded is None:
            return
        if not isinstance(encoded, str) or len(encoded) > MAX_ENCODED_IMAGE_LENGTH:
            return
        if content_type not in {"image/jpeg", "image/png"}:
            return

        try:
            image = base64.b64decode(encoded, validate=True)
        except (binascii.Error, ValueError):
            _LOGGER.debug("Ignoring malformed QuickBars artwork data")
            return

        if not image or len(image) > MAX_IMAGE_BYTES:
            return
        if content_type == "image/jpeg" and not image.startswith(b"\xff\xd8\xff"):
            return
        if content_type == "image/png" and not image.startswith(b"\x89PNG\r\n\x1a\n"):
            return

        self._image = image
        self._image_content_type = content_type
        self._attr_media_image_hash = _string_or_none(data.get("media_artwork_hash"))

    async def async_get_media_image(self) -> tuple[bytes | None, str | None]:
        """Return the most recently received media artwork."""
        return self._image, self._image_content_type


def _string_or_none(value: Any) -> str | None:
    """Return a non-empty string value, if present."""
    return value.strip() if isinstance(value, str) and value.strip() else None


def _number_or_none(value: Any) -> int | None:
    """Return a non-negative integer media value, if present."""
    if isinstance(value, bool) or not isinstance(value, (int, float)) or value < 0:
        return None
    return int(value)


def _label_or_none(value: Any) -> str | None:
    """Return a non-empty string label, including a numeric episode value."""
    if isinstance(value, bool) or not isinstance(value, (str, int, float)):
        return None
    label = str(value).strip()
    return label or None


def _features_for_commands(commands: Any) -> MediaPlayerEntityFeature:
    """Expose only controls supported by the active Android media session."""
    if not isinstance(commands, list):
        return MediaPlayerEntityFeature(0)

    feature_map = {
        "play": MediaPlayerEntityFeature.PLAY,
        "pause": MediaPlayerEntityFeature.PAUSE,
        "stop": MediaPlayerEntityFeature.STOP,
        "next": MediaPlayerEntityFeature.NEXT_TRACK,
        "previous": MediaPlayerEntityFeature.PREVIOUS_TRACK,
        "seek": MediaPlayerEntityFeature.SEEK,
    }
    features = MediaPlayerEntityFeature(0)
    for command in commands:
        if isinstance(command, str):
            features |= feature_map.get(command, MediaPlayerEntityFeature(0))
    return features
