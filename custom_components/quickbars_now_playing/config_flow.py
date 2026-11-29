"""Config flow for QuickBars now-playing images."""

from __future__ import annotations

from homeassistant import config_entries

from .const import DOMAIN


class QuickBarsNowPlayingConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    """Set up the QuickBars image entity."""

    VERSION = 1

    async def async_step_user(self, user_input: dict | None = None):
        """Create the single image entity entry."""
        await self.async_set_unique_id(DOMAIN)
        self._abort_if_unique_id_configured()
        return self.async_create_entry(title="QuickBars Now Playing", data={})
