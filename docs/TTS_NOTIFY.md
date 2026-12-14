# Spoken notifications

`hamediaconnect.tts_notify` announces a message on selected HAMediaConnect media
players, optionally playing a custom alert sound before the speech. It uses the
configured Home Assistant TTS provider and the existing announcement playback path.

```yaml
action: hamediaconnect.tts_notify
target:
  entity_id: media_player.your_android_device
data:
  tts_entity_id: tts.your_provider
  message: The front door is open.
  pre_message_url: https://example.com/chime.mp3
  language: en-US
  options:
    voice: your_provider_voice
  cache: true
```

Replace the example values with your own. `tts_entity_id` and `message` are required.
The message is limited to 4096 characters. `pre_message_url`, `language`, `options`,
and `cache` are optional; caching defaults to true. Language and voice options
must be supported by the selected provider. Omit `options` if you don't need them.
Home Assistant resolves entity, device, and area targets through its entity action
handler, including its normal entity-control permission checks.

## Playback and compatibility

The alert URL must be an absolute HTTP(S) audio URL reachable from the client app.
It cannot contain credentials or a fragment and is limited to 2048 characters.
It may use local HTTP independently of HTTPS/WSS Home Assistant control. An alert
URL hosted only on the LAN will not work when the phone is on cellular. Use a
short audio clip rather than a live stream: speech starts when the alert ends.

HA creates a TTS media-source ID with its standard TTS helper. Generated speech
uses the existing device-bound transfer when available, with the established
media URL fallback otherwise. For transfers, the app downloads and verifies all
speech before starting the alert. The alert itself is fetched by the client app;
the integration does not download arbitrary alert URLs or add an HTTP endpoint.

`announcement_alert_v1` is advertised during device registration and selected on
the command subscription, just like the existing transfer and report features.
Only a subscription that negotiated this feature can receive `pre_message_url`.
Both sides reject that field on commands other than `play_media` announcements.
Alert requests fail with an update instruction on older clients, before rendering
or playing anything. Speech alone continues to work with older clients.

Android places the alert and speech into one Media3 playlist. It saves the
interrupted item, position and playing/paused state once, then restores them after
both items finish. A new announcement supersedes the active sequence using the
existing announcement rules. Stop cancels it; mute applies to both items. DND
suppresses the entire sequence or ends it if enabled mid-announcement. Android 17
background audio activation is still required. A playback failure in either item
aborts the sequence and restores interrupted media; there is no speech-only retry
after a failed alert.

The action returns after dispatch, not after audible playback. Existing
`delivery_*` attributes and playback events describe the whole announcement:
`playing` may mean the alert is playing, and `completed` means the playlist ended.
These reports cannot establish whether the user heard sound.

## Security and limits

Device proof, ownership, revocation, per-connection feature negotiation, command
budgets, message limits, transfer integrity and timeouts remain in force. HA
rechecks command authorization at dispatch after TTS rendering yields. Rejected
transfer dispatch releases only its own transfer. Existing 4 MiB per-transfer,
16 MiB total, count and expiry limits apply to speech.

The alert is a media item using the same credential-free OkHttp client, TLS
validation, same-origin redirect policy and buffering timeout as other media.
No HA bearer token or cookie is attached. The integration does not fetch a caller's
URL from the HA host. HTTP audio and URL signatures are visible to network
observers; prefer HTTPS when possible. Service errors do not expose spoken text,
signed URLs, or provider exceptions. Existing MediaSession and internal-service
authorization are unchanged.

## Device validation

Unit tests exercise negotiation, malformed fields, dispatch failure, URL and direct
speech, playlist order, restoration and DND suppression. Before release, validate
with a real HA instance and Android device:

- Call the action with and without an alert, using a configured TTS provider.
- Interrupt playing and paused music; verify alert, speech, then one restoration
  at the saved position and previous playing/paused state.
- Test volume/mute, DND before and during each item, stop, supersession, and a bad
  alert URL. Confirm a failed alert aborts speech and restores music.
- Test Wi-Fi/cellular, disconnect/reconnect, HA restart, device reboot, Android 17
  audio activation, and lock-screen/Bluetooth controls.
- Confirm older clients reject alert requests with an update instruction while
  speech-only notifications still work.

Robolectric tests do not establish real-device audibility, Keystore behavior,
system-controller behavior, or OEM compatibility.
