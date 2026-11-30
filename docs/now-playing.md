# Now Playing reporting

QuickBars can report the active Android media session to Home Assistant as a `quickbars_now_playing`
event. This is useful when a streaming app publishes its title, playback state, and artwork to
Android. If an active session has no usable artwork, QuickBars falls back to the owning app's icon.
Apps that do not expose an active Android media session cannot be reported.

## Enable it

In QuickBars, open **Settings** and turn on **Report Now Playing to Home Assistant**. QuickBars will
also turn on its persistent Home Assistant connection, which it needs to send events while another
TV app is in the foreground. Android then opens its notification access settings; enable access for
QuickBars and return to the app. Reporting remains off unless you enable this setting.

Notification access lets the listener read active media sessions. QuickBars does not forward
notification text or notification contents. You can turn reporting off in QuickBars at any time.

## Event data

The event data can contain:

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
| `media_position` | Estimated current position in seconds, when supplied |
| `media_series_title`, `media_season`, `media_episode` | Series metadata, when supplied |
| `media_supported_commands` | Playback commands supported by the active Android media session |
| `media_artwork_base64` | Source-sized media artwork, or the provider app icon as fallback |
| `media_artwork_content_type` | `image/jpeg` for media artwork, `image/png` for the app icon |
| `media_artwork_hash` | SHA-256 digest so consumers can ignore unchanged artwork |

QuickBars prefers the session's poster or album artwork, then its display icon. If the app provides
no readable image, QuickBars sends that app's launcher icon. Media artwork keeps its source
dimensions and aspect ratio; QuickBars reduces JPEG quality as needed to fit within 2 MiB. Position
is estimated from the session's last position update and playback speed. When no media session is
active, QuickBars sends a stopped event with the last provider app's icon, or the QuickBars icon if
there is no previous provider. While playback is moving,
QuickBars emits a position update every 10 seconds; these timer events omit the artwork bytes. Fields
Android does not provide are omitted. A stopped event retains the last media metadata.

## Install the Home Assistant integration

The event remains available for detailed automations. The QuickBars Now Playing integration also
creates a `media_player` entity with the current playback state, title, artist, album, series
details, duration, position, app name, and artwork. It offers the play, pause, stop, skip, and seek
controls that the active Android media session reports it supports. The separate image entity
remains available for dashboard cards and automations.

Stop is offered whenever a media session is active, even if the streaming app does not list Stop
in its Android session actions. QuickBars still sends Android's stop command; an app that does not
handle it may ignore the request.

### Install with HACS

The QuickBars GitHub repository can be added to HACS as a custom integration repository:

1. In HACS, open the menu and select **Custom repositories**.
2. Add `https://github.com/desertblade/QuickBars` and select **Integration** as the category.
3. Find **QuickBars Now Playing** in HACS and download it.
4. Restart Home Assistant.
5. Go to **Settings → Devices & services → Add integration**, then add **QuickBars Now Playing**.

HACS reads the integration from the repository's default branch. The repository must be public and
the HACS support files must be committed and pushed to GitHub before Home Assistant can install them.

### Install manually

Copy `custom_components/quickbars_now_playing` into your Home Assistant configuration's
`custom_components` directory, restart Home Assistant, then add **QuickBars Now Playing** from
**Settings → Devices & services → Add integration**.

After setup, the entities are `media_player.quickbars_now_playing` and
`image.quickbars_now_playing_artwork`. The media player exposes standard Home Assistant attributes
such as `media_title`, `media_artist`, `media_duration`, and `media_position`, so automations can
use `state_attr('media_player.quickbars_now_playing', 'media_title')`. The media player also shows
QuickBars artwork in media cards. Playback commands go from Home Assistant to QuickBars over its
existing authenticated connection and then to Android's active media session. Supported controls
vary by streaming app and can disappear when there is no controllable session. Use the separate
image entity in a Picture Entity card when you want a simple image card.

The image entity keeps the latest image in memory. If Home Assistant restarts while reporting is
enabled, QuickBars sends the current session again after reconnecting. If you install the integration
while playback is already running, start or pause playback once to send a fresh event.

## Use metadata in an automation

To put the title on a dashboard, create a Text helper such as `input_text.tv_now_playing`, then use an
automation like this:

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
start playback in an app. The event only includes metadata and artwork that the app exposes through
Android's media-session API.
