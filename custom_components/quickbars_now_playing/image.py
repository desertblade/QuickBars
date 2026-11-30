"""Image entity updated by QuickBars now-playing events."""

from __future__ import annotations

import base64
import binascii
import hashlib
import logging

from homeassistant.components.image import ImageEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import Event, HomeAssistant, callback
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.util import dt as dt_util

from .const import EVENT_TYPE

_LOGGER = logging.getLogger(__name__)
MAX_ENCODED_IMAGE_LENGTH = 2_800_000
MAX_IMAGE_BYTES = 2 * 1024 * 1024


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    """Set up the QuickBars artwork image entity."""
    async_add_entities([QuickBarsNowPlayingImage(hass)])


class QuickBarsNowPlayingImage(ImageEntity):
    """Expose the latest QuickBars artwork as a Home Assistant image entity."""

    _attr_name = "QuickBars Now Playing Artwork"
    _attr_unique_id = "quickbars_now_playing_artwork"
    _attr_icon = "mdi:movie-open"
    _attr_content_type = "image/jpeg"

    def __init__(self, hass: HomeAssistant) -> None:
        """Initialize the image entity."""
        super().__init__(hass)
        self._image_bytes: bytes | None = None
        self._artwork_hash: str | None = None

    @property
    def available(self) -> bool:
        """Report availability after the first artwork event arrives."""
        return self._image_bytes is not None

    async def async_added_to_hass(self) -> None:
        """Subscribe to QuickBars media updates while the entity is loaded."""
        await super().async_added_to_hass()
        self.async_on_remove(self.hass.bus.async_listen(EVENT_TYPE, self._handle_event))

    @callback
    def _handle_event(self, event: Event) -> None:
        """Cache a validated image from a QuickBars event."""
        data = event.data
        encoded = data.get("media_artwork_base64")
        content_type = data.get("media_artwork_content_type")
        if not isinstance(encoded, str) or len(encoded) > MAX_ENCODED_IMAGE_LENGTH:
            return
        if content_type not in {"image/jpeg", "image/png"}:
            return

        try:
            image_bytes = base64.b64decode(encoded, validate=True)
        except (binascii.Error, ValueError):
            _LOGGER.debug("Ignoring malformed QuickBars artwork data")
            return

        if not image_bytes or len(image_bytes) > MAX_IMAGE_BYTES:
            return
        if content_type == "image/jpeg" and not image_bytes.startswith(b"\xff\xd8\xff"):
            return
        if content_type == "image/png" and not image_bytes.startswith(b"\x89PNG\r\n\x1a\n"):
            return

        artwork_hash = hashlib.sha256(image_bytes).hexdigest()
        if artwork_hash == self._artwork_hash:
            return

        self._image_bytes = image_bytes
        self._artwork_hash = artwork_hash
        self._attr_content_type = content_type
        self._attr_image_last_updated = dt_util.utcnow()
        self.async_write_ha_state()

    async def async_image(self) -> bytes | None:
        """Return the most recently received artwork bytes."""
        return self._image_bytes
