# Findings — what is actually true about Spotify on Android in 2026

Everything here was measured on a Meta Quest 3S (Android 14, arm64-v8a) against the
official Spotify `9.2.6.2785` (versionCode `149179431`), signed
`CN=Spotify, OU=Android, O=Spotify, L=Stockholm, ST=Stockholm, C=SE`,
SHA-256 `6505B181933344F93893D586E399B94616183F04349CB572A9E81A3335E28FFD`.

Written down because most of it contradicts what the modding scene repeats.

## 1. Re-signing does not break Spotify

The first week of this project was built on the assumption that it did. It does not.

A **stock** APK, freshly installed, data cleared, logged out, shows:

```
Something went wrong
Have another go?
Try again
```

That is the same screen every "broken" re-signed build was showing. The conclusion
"Spotify refuses re-signed clients" came from comparing a re-signed build against a
stock install that was logged in with a warm cache. Bad control, wrong conclusion.

With a real account logged in, an LSPatch-wrapped, re-signed build loads home, plays
music, and skips ads. Confirmed.

## 2. Nothing checks the signing certificate

Instrumented module, running inside the patched app:

```
incoming sig sha256=6505B181…E28FFD   ours=false
forced PackageInfo.signatures -> spotify cert
```

LSPatch's own `-l 2` spoof already returns Spotify's real certificate from
`PackageManager` before any custom code runs.

And nothing reads the APK:

- `java.io.FileInputStream`, `java.io.RandomAccessFile` hooks: **0 hits** for `base.apk`.
- `strings` over all 12 `lib/arm64-v8a/*.so`: no `base.apk`, no `APK Sig Block 42`.
- `ap_signature` in `liborbit-jni-spotify.so` is SKAdNetwork ad-signature data
  (`spotify.ads.esperanto.proto.SKAdNetworkData`), not app signing.

So the "hardcode the certificate" theory, while reasonable, has nothing to patch.

## 3. Mount tricks are dead on modern Android

Root bind-mount of a patched APK over `/data/app/…/base.apk`:

- Direct write: `Permission denied` — the exploit root has `CapBnd=0xc0`
  (SETUID/SETGID only), no `CAP_DAC_OVERRIDE`.
- Bind mount into zygote's namespace: succeeds, but app processes do not see it.
  Measured with a `setns()` helper:

```
app  ns: base.apk size=159650794 ino=5095441   (original)
zygote ns: base.apk size=161481598 ino=4817228 (patched)
```

Android gives app processes their own mount namespace, cloned from a template rather than
from a zygote that was modified after boot. The mount never reaches them.

`toybox nsenter` on this build resolves the target pid to 0 (`/proc/0/ns/mnt`), which is
why the repo carries a 60-line `setns()` helper instead.

## 4. LSPosed is not available on a post-boot exploit root

Zygisk requires magiskd to be running before zygote starts. A root injected after boot
cannot load Zygisk, therefore cannot load LSPosed, therefore there is no system-wide
signature spoof and no Xposed framework for normal apps. LSPatch (module baked into a
re-signed APK) is the only in-process option.

This is also why the "just use LSPosed like everyone else" advice does not apply to this
device.

## 5. The ad-skip primitive

`p.rt10` is the model-command → esperanto translator the app's own UI uses:

```
p.rt10.f(SkipToNextTrackCommand.create())
    → EsSkipNext$SkipNextRequest
    → esperanto callSingle("…ContextPlayer", "SkipNext", req)
```

It returns an RxJava `Single` carrying the player's verdict, so a refusal is visible
instead of swallowed. The alternative — `p.sjk0`, the media-browser-client bridge — is a
trap: it asks `MediaSession.getCurrentControllerInfo()` (throws outside a real callback)
and then looks the calling package up in a registry of connected browser clients. Nothing
is registered on a headset, so even if you defeat the exception, the command lands in a
lookup that fails and gets eaten by `onErrorComplete`.

Seek (`p.rt10.e(SeekToCommand…)`) returns `Failure{reasons=mft_disallow}` in this state and
is useless as a primary lever.

## 6. Detection theory, current best guess

Spotify's late-January-2026 "dual-sync" check — documented in the RVX-Spotify and Shutify
READMEs — cross-references account attributes (subscription type vs entitlements) and
kills sessions that show client-side modification. That is why premium-spoofing mods die
and why this module does not spoof anything: skipping a track is indistinguishable from a
user pressing next.

Whether Spotify additionally gates skipping *during* an ad break on free accounts is the
one thing not verified here; it needs an account that actually receives breaks.

## 7. The signed-out home error is a red herring

Fresh installs show `Something went wrong` on Home until an account is logged in. Do not
use that screen as evidence about patching, signatures, or integrity. It cost this project
two days.

## Reproducing the instrumentation

- `scripts/spotify-signature-trace.js` — Frida: logs `getPackageInfo`, `SigningInfo`
  getters, and every `base.apk` open with a stack.
- `scripts/nsrun.c` — `setns()` into another process's mount namespace; `bind` or `stat`.
- `scripts/quest-type.sh` — inject a password from the host into a focused field on a
  headset, no on-device typing, no shell history.
