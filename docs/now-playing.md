# Now Playing reporting

QuickBars can report the active Android media session to Home Assistant as an event. This is useful
when a streaming app publishes its title and playback state to Android. Apps that do not publish
media-session metadata cannot be reported by this feature.

## Enable it

In QuickBars, open **Settings** and turn on **Report Now Playing to Home Assistant**. QuickBars will
also turn on its persistent Home Assistant connection, which it needs to send events while another
TV app is in the foreground. Android then opens its notification access settings; enable access for
QuickBars and return to the app. Reporting remains off unless you enable this setting.

Notification access lets the listener read active media sessions. QuickBars does not forward
notification text or notification contents. You can turn reporting off in QuickBars at any time.

## Event

QuickBars fires the `quickbars_now_playing` event on Home Assistant's event bus when playback state
or media metadata changes, and when playback stops. The event data can contain:

| Field | Meaning |
|---|---|
| `state` | `playing`, `paused`, `buffering`, or `stopped` |
| `app_package` | Android package name of the app that owns the session |
| `app_name` | App label when Android makes it available |
| `media_title` | Display title, title, or display description |
| `media_subtitle` | Android media-session display subtitle |
| `media_artist` | Artist metadata, when supplied |
| `media_album_name` | Album metadata, when supplied |
| `media_album_artist` | Album artist metadata, when supplied |
| `media_id` | Media-session ID, when supplied |
| `media_duration` | Duration in seconds, when supplied |
| `media_series_title`, `media_season`, `media_episode` | Series metadata, when supplied |

Fields that Android does not provide are omitted. A stopped event can retain the last media fields so
an automation can choose whether to clear or keep them.

## Use it in an automation

The event is not itself a `media_player` entity. To put the title on a dashboard, create a Text
helper such as `input_text.tv_now_playing`, then use an automation like this:

```yaml
alias: Update TV now playing text
triggers:
  - trigger: event
    event_type: quickbars_now_playing
actions:
  - action: input_text.set_value
    target:
      entity_id: input_text.tv_now_playing
    data:
      value: >-
        {% if trigger.event.data.state == 'stopped' %}
          Nothing playing
        {% else %}
          {{ trigger.event.data.media_title | default('Unknown title', true) }}
        {% endif %}
mode: queued
```

For troubleshooting, open **Developer Tools → Events**, listen for `quickbars_now_playing`, and
start playback in an app. The event only includes metadata that the app exposes through Android's
media-session API. A Home Assistant integration that creates a full `media_player` entity would be
a separate project.
