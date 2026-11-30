package dev.trooped.tvquickbars.ha.ws.handlers

import dev.trooped.tvquickbars.ha.ws.HaClientBridge
import org.json.JSONObject

/** Routes Home Assistant media-player commands to this QuickBars TV only. */
class NowPlayingCommandHandler : dev.trooped.tvquickbars.ha.ws.WsHandler {
    override fun canHandle(event: JSONObject): Boolean =
        event.optString("event_type") == EVENT_TYPE

    override fun handle(event: JSONObject, ctx: HaClientBridge) {
        val data = event.optJSONObject("data") ?: return
        val targetId = data.optString("quickbars_id", "")
        if (targetId.isBlank()) return

        val command = data.optString("command", "")
        if (command !in SUPPORTED_COMMANDS) {
            return
        }

        val position = if (command == "seek") {
            data.optDouble("position", Double.NaN).takeIf { it.isFinite() && it >= 0 }
                ?: return
        } else {
            null
        }
        ctx.listener.onNowPlayingCommand(targetId, command, position)
    }

    private companion object {
        const val EVENT_TYPE = "quickbars_now_playing_command"
        val SUPPORTED_COMMANDS = setOf("play", "pause", "stop", "next", "previous", "seek")
    }
}
