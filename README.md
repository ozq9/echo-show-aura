# Aura — custom AI home screen for Echo Show 5 (2nd gen)

Say **„Aura"** (or tap) → speak → Aura answers out loud and shows details on screen.
- Wake word: offline **Vosk** (German small model in `files/vosk-de`), grammar = wake words + sound-alike decoys
- Mic → WAV → **Whisper large-v3** via Groq (if `stt_key`), else **NVIDIA** `nemotron-3-nano-omni` (speech-to-text)
- Text → **NVIDIA** `nemotron-3.5-super-vl-120b-a12b`, streamed, thinking off, with tool calling
- Each sentence → **Fish Audio** TTS (voice "Christa deutsch", temperature 0.5 for a steady delivery)
- Tools: `web_search` (DuckDuckGo), `open_page`, `get_weather` (Open-Meteo), `get_news` (Google News RSS),
  `wikipedia`, `set_timer`, `cancel_timer`, `set_volume`, `show_card` (anything on screen)
- Time-sensitive questions (news, weather, scores, prices, "gestern/heute") force a tool call so it never guesses
- Follow-up: if Aura asks a question, it listens again automatically
- Long-press anywhere: app list, reload config, new conversation

## Config (no keys in the APK)
`/sdcard/Android/data/dev.aura.echo/files/config.json`

| key | meaning |
|---|---|
| `nvidia_key`, `fish_key` | API keys |
| `chat_model` | default `nvidia/nemotron-3.5-super-vl-120b-a12b` (`lightning-30b-a3b` is faster but often skips tools and guesses) |
| `fish_model` | `s2.1-pro-free` (free tier); paid models need Fish API credit |
| `fish_voice` | Fish Audio voice id (`reference_id`); default Christa `88b18e0d81474a0ca08e2ea6f9df5ff4`, male alt. "Ben" `a20517d0d23048319e4ced960899187e` |
| `fish_temperature` | 0.5 – lower = steadier voice |
| `lang` | `de` / `en` – UI, news, weather, Wikipedia language |
| `wake_words` | `["aura","hey aura","hallo aura"]`; `[]` disables the wake word |
| `wake_model` | folder in the files dir (`vosk-de`) |
| `stt_language` | `de` (default, German-pinned transcription), `en`, … or `auto` |
| `location` | `"Springfield, Illinois"` – the part after the comma picks the right town; enables the idle-screen weather line + default for weather questions |
| `name`, `location`, `extra_prompt` | personality / context |
| `silence_sec` | pause that ends your sentence (0.8) |
| `follow_up` | auto-listen after a question |
| `stt_key` | **recommended**: free Groq API key (console.groq.com → API Keys). Enables Whisper large-v3, far better German than the NVIDIA omni model; omni stays the fallback |
| `stt_url`, `stt_model` | any OpenAI-compatible `/audio/transcriptions` endpoint; default Groq + `whisper-large-v3` |
| `stt_hints` | extra names/words to expect, e.g. `"Spotify, Tante Gisela, Rheinbach"` |
| `live_transcript` | `false` (default). `true` = offline Vosk text while you talk + fallback; costs CPU/RAM, German small model is weak |
| `audio_effects` | `true`: Android NS/AEC/AGC if offered (Fire OS on the Echo Show offers none) |

## Mic & speech pipeline (what was learned on the device)
- Android only gets **one** mic channel (L = R) at a very low level (speech peaks ≈ −40 dBFS); Amazon's
  `amazon.speech.sim` reads the real array with its own beamformer. So Aura applies a noise-adaptive
  digital pre-gain (room noise → RMS 60, max 12×, soft limiter).
- Capture and processing run on separate threads with a 20 s queue: the old single loop caused
  "Record overrun" every few seconds (dropped audio = missed wake words, garbled commands).
- Wake word (Vosk): only runs while there is sound (energy gate, 300 ms look-back, 1 s hangover); checks partial
  **and** final results; near-homophone decoys removed (aua, ora, laura, nora, mauer, auto …); a match needs
  ≥ 80 ms of clear voice in the last 1.2 s; audio queued while Aura was talking is skipped.
- Commands: 1.2 s pre-roll after the wake word; if you were still talking when "Aura" was detected, the
  recording counts as speech right away ("Aura, wie spät ist es?" in one breath no longer gets dropped).
- Cleanup before upload: high-pass, silence trim, normalisation. The last upload is saved as
  `files/last_command.wav` for debugging.
- German: Whisper gets `language=de` and a German example prompt (names, location, digits); transcripts drop
  fillers (äh, ähm) and misheard wake words („Ora", „Laura") at the start; Whisper silence hallucinations
  („Untertitel im Auftrag des ZDF", …) are filtered.
- Test without speaking: `adb shell am start -n dev.aura.echo/.MainActivity --es inject /sdcard/Android/data/dev.aura.echo/files/x.wav --ef scale 0.01`
  mixes a 16 kHz mono WAV into the live mic at the Echo's real level.

## Look
"Clay Dark" palette after the Clay KDE Plasma theme: warm charcoal `#1F1E1D`/`#262624`, ivory text `#F0EEE6`,
one terracotta accent `#D97757` for active states only, pill chips, 6–10 px radii, flat orb (no glow).

Edit, then push and long-press → *Reload config*:
```
adb push config.json /sdcard/Android/data/dev.aura.echo/files/config.json
```

## Build & install
`./build.sh` (Git Bash) → `build/aura.apk` (no Gradle; SDK at `C:\Users\ralfm\Android\sdk`).
```
adb install -r build/aura.apk
```

## Device quirks (Fire OS 7 / Android 7.1.2)
- **targetSdk must stay 22**: Fire OS drops the runtime mic grant for 3rd-party apps on every boot; legacy apps get it at install.
  If you ever see "Microphone permission missing": `adb uninstall dev.aura.echo` then install fresh.
- Fire OS re-enables and force-launches Amazon's home (`com.amazon.paladin`) at boot, so the
  **HomeGuard** accessibility service brings Aura back whenever Amazon's home appears:
  `adb shell settings put secure enabled_accessibility_services dev.aura.echo/dev.aura.echo.HomeGuard`
- Debug: `adb shell am start -n dev.aura.echo/.MainActivity --es ask "question"`; logs: `adb logcat -s Aura`

## Undo (back to stock Amazon UI)
```
adb shell settings delete secure enabled_accessibility_services
adb shell pm enable com.amazon.paladin/.app.MMLauncherActivity
adb uninstall dev.aura.echo
```

## Building
`build.sh` needs the Android SDK build-tools (37), JDK 21 and the `deps/` folder (not in the repo):
`deps/lib/{vosk.jar,jna.jar,jni/*.so}` from `vosk-android-0.3.75.aar` and `jna-5.19.1.aar`, plus the
Vosk small models (`vosk-model-small-de-0.15`, `-en-us-0.15`) from https://alphacephei.com/vosk/models.
The signing keystore is generated on first build (`aura.keystore`, git-ignored) — change the password in `build.sh`.

## PC companion (`pc/`)
`aura_pc.py` + `aura_media.py`: small HTTP server on the PC for media control / audio streaming to the Echo.
It generates its own secret key into `aura_pc.json` on first run (`--print-key` shows it).

### Windows or Linux
The helper runs on both; the Echo picks whichever PC answers. List both in `pc_url` (comma separated, the same `pc_key` on both, copy it into each `aura_pc.json` or into the Echo config):
`"pc_url": "http://192.168.178.20:8765, http://192.168.178.111:8765"`

- **Windows**: `pip install winrt-Windows.Media.Control winrt-Windows.Storage.Streams soundcard numpy pycaw`, then `python aura_pc.py`.
- **Linux** (needs no pip packages): `sudo apt install playerctl pulseaudio-utils` (PulseAudio or PipeWire), then `python3 aura_pc.py`.
  Apps come from `.desktop` launchers, music from MPRIS (Spotify, browsers, VLC ...), lock = `loginctl lock-session`, sleep = `systemctl suspend`.
  Autostart: copy `pc/aura-pc.service` to `~/.config/systemd/user/` (fix the path inside), then `systemctl --user enable --now aura-pc`.

### Wallpaper, listening button, Linux build
- Optional wallpaper: put a 960×480 `wallpaper.jpg` into the files dir (`adb push wallpaper.jpg /sdcard/Android/data/dev.aura.echo/files/`); without it the flat Clay color is used.
- Tapping the orb starts/ends listening; a tap anywhere else only stops an alarm or cancels a running answer.
- `./build-linux.sh` builds on Linux (apt: `aapt apksigner zipalign android-sdk-platform-23`, plus `deps/lib/r8.jar` from Google Maven for D8).
  The first Linux build is signed with a new keystore, so an APK signed on Windows must be uninstalled once before installing.
