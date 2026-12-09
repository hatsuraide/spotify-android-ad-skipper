# very very very lazy implementation

A client-side ad skipper for the **official Spotify Android app**, built as a tiny
LSPatch-embeddable Xposed module. It does one thing: when the player is about to play an
ad track (`spotify:ad:…`), it sends the player a `SkipNext` command.

That's it. That is the whole product. Hence the name.

```
no premium unlock · no entitlement spoofing · no account attributes touched
```

The app keeps its real identity as far as the server is concerned, which is the point —
Spotify's 2026 server-side consistency checks cross-reference account attributes
(subscription type vs entitlements) every session and force-logout clients that lie
about them. This module never lies about them. It just presses next.

## Why "lazy"

The hard part of Spotify ad removal in 2026 isn't the hook, it's everything around it.
So this implementation does the least possible:

- **No APK patching of Spotify's code.** The module is injected by LSPatch, which wraps
  the original APK; Spotify's dex is untouched.
- **No native work.** No `liborbit-jni-spotify.so` surgery, no signature-block spoofing,
  no certificate games. All of that turned out to be unnecessary (see
  [`docs/FINDINGS.md`](docs/FINDINGS.md)).
- **No background service, no UI, no settings screen.** One hook file, one command.
- **No auto-updating symbol map.** Symbols are pinned to Spotify `9.2.6.2785`
  (versionCode `149179431`). When Spotify updates, the module logs `MISSING …` per hook
  it cannot install, and that is the entire diagnostic story.

## How it works

```
Spotify player state builds a track
        │
        ├── track URI starts with "spotify:ad:" ?
        │        │
        │        └── yes → p.rt10.f(SkipToNextTrackCommand.create())
        │                        │
        │                        └── esperanto ContextPlayer / SkipNext
        │
        └── anything else → ignore (spotify:track:, spotify:episode:, …)
```

- `p.rt10` — Spotify's model-command → esperanto translator; the same path the app's own
  UI uses for next-track.
- `com.spotify.player.model.command.SkipToNextTrackCommand` — the command object.
- `com.spotify.player.model.AutoValue_PlayerState$Builder#track` — where the live track
  URI is observable.

Guards, because the first revision of this thing ate a playlist alive:

- only a literal `spotify:ad:` prefix can trigger
- 15 s floor between any two actions
- one action per break, with an in-flight guard
- re-arms only after 20 s without an ad URI

## Build

```bash
cd module
export ANDROID_HOME=$HOME/Android/Sdk          # platform 34
export JAVA_HOME=/path/to/jdk17
./gradlew :app:assembleRelease
```

Output: `app/build/outputs/apk/release/app-release-unsigned.apk`.

Sign it and embed it into the official Spotify APK with LSPatch:

```bash
apksigner sign --ks my.keystore --ks-pass pass:… --key-pass pass:… \
  --out adskip-signed.apk app/build/outputs/apk/release/app-release-unsigned.apk

java -jar lspatch.jar spotify-base.apk -m adskip-signed.apk \
  -o patchout -l 2 -f -k my.keystore … 

adb install -r -g patchout/spotify-base-*-lspatched.apk
```

Use the **official, Spotify-signed** base APK. A repack from a link farm is not worth the
account risk.

`-l 2` is LSPatch's signature-bypass level; Spotify does not appear to check its own
signer on this build, but the flag costs nothing.

## Verify

```bash
adb logcat -s SpotifyAdSkip
```

```
I SpotifyAdSkip: hooked p.rt10 constructors
I SpotifyAdSkip: install complete
I SpotifyAdSkip: heartbeat uri=spotify:track:… actions=0 breaks=0
I SpotifyAdSkip: ad signal 1 via ad-track-uri(spotify:ad:…)
I SpotifyAdSkip: skip-next -> player accepted: Success{}
```

`Failure{…}` on a real break means Spotify gated skipping during ads for this account, and
the next lever is native. `MISSING …` after a Spotify update means the symbol moved.

## Repository layout

```
module/    Xposed module source (Java, no runtime deps)
scripts/   helper tooling used while building this
docs/      findings: what was tried, what was disproved
```

`scripts/` is not part of the product. It's the bench: text injection for the headset
keyboard, a couple of namespace helpers, a Frida harness used to trace the client, and a
signature-trace probe. Kept because the findings document references them.

## Findings

Read [`docs/FINDINGS.md`](docs/FINDINGS.md) if you want the long version. Short version:

- Re-signing Spotify does **not** break it. A logged-out, data-cleared install shows the
  same `Something went wrong` home screen whether it is stock or re-signed. Every early
  "signature is the gate" conclusion in this project was a bad control.
- Nothing in the APK reads its own `base.apk` or signing block — not Java, not any of the
  12 native libraries. `ap_signature` in `liborbit-jni-spotify.so` is SKAdNetwork ad data.
- Spotify's networking is native; Java HTTP hooks see nothing.
- The ad-skip itself is a Java-level player command and works.

## Limitations

- Pinned to one Spotify build. Update = re-find three symbols.
- Podcast-embedded reads are audio in the episode, not ad tracks. Nothing to skip.
- Free-tier ads are still served; this just advances past them. It does not unlock
  downloads, quality, or on-demand playback.
- LSPatch-wrapped builds are one `adb install` away from a bad day if you use an untrusted
  base APK. Verify the signer of the base (`CN=Spotify, O=Spotify, Stockholm`).

## Mirroring

Primary: GitHub — <https://github.com/hatsuraide/very-very-very-lazy-implementation>.

Mirror: GitLab (git.hatsura.dev) — <https://git.hatsura.dev/hatsuraide/very-very-very-lazy-implementation>, pull-mirrored from the GitHub repository.

GitLab pull mirror (needs a GitLab token with `api` scope, run once):

```bash
curl --request POST --header "PRIVATE-TOKEN: $GITLAB_TOKEN" \
  "https://gitlab.com/api/v4/projects" \
  --data "name=very-very-very-lazy-implementation" \
  --data "import_url=https://github.com/<owner>/very-very-very-lazy-implementation.git" \
  --data "mirror=true" --data "mirror_trigger_builds=false"
```

## License

MIT. See [LICENSE](LICENSE).
