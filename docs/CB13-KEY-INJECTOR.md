# CB-13: ADB-loopback key injector

## What it does

Android won't let one app send key events to another (INJECT_EVENTS is
signature-only), so Cablebox can't type a channel number into Spectrum by
itself. The injector (`system/KeyInjector.kt`) connects from inside Cablebox
to the box's own ADB daemon on `127.0.0.1:5555` using libadb-android, and
runs `input keyevent …` shell commands — the same commands that work from a
computer over ADB, issued by the box to itself.

- One injector instance serves every caller: the guide
  (`TvViewModel.tuneExternal` for Spectrum channels), the remote handler
  (its typed-number routing ends in `tuneExternal`), and the CB-14 overlay.
- Digits for a channel go in **one** shell invocation, back to back, with no
  Enter: Spectrum auto-tunes on digits, and slow digits tune on the first
  digit alone. Digits are sent ~3 s after Spectrum is launched, because they
  only tune once Spectrum is in fullscreen live playback.
- CH± keycodes (166/167) can go through `sendKey` the same way.

## One-time setup (per box)

1. Developer options → **USB debugging** on, and **network debugging**
   (ADB over TCP/IP on port 5555) on. On the test box this is already on —
   Wellingtonia reaches it at `192.168.2.16:5555`.
2. Open Cablebox → Settings → **Spectrum channel tuning** → tap it.
   The TV shows adbd's "Allow USB debugging?" dialog for Cablebox's key.
   Tick **Always allow from this computer** and choose Allow.
3. The card should now read **On**. Tuning a Spectrum channel from the
   guide types its number into Spectrum.

Cablebox's RSA key lives in its private storage (`adb_key.pkcs8` /
`adb_cert.der` under the app's files). Clearing the app's data deletes it;
the next setup shows the Allow dialog again.

## Tradeoffs — read before dad's box

- **Network ADB stays enabled on the home LAN.** Anyone on the LAN who
  gets a key authorized can open a shell on the box. Only Cablebox's key
  (and Tim's computers) should ever be authorized; never accept an
  unexpected Allow dialog.
- A factory reset or an OTA update can turn network debugging off. The
  Settings card then reads **Needs setup**, and Spectrum tunes to its last
  channel instead of the requested one — the failure is visible, not
  silent. Re-enable with the steps above.
- The same ADB access is what lets Tim drive the box with scrcpy over
  NetBird for remote help, so it earns its keep twice.
- Production direction (post-Christmas): the box-resident control service
  in `switchbot-remote/PRODUCTION-PIPE.md` (trbutler/cablebox-remote)
  replaces ADB for the iPad remote; the injector remains the in-app route
  for Spectrum digits.

## Health check

Settings → **Spectrum channel tuning** shows On / Needs setup from the
live connection state; tapping it (re)connects and surfaces the Allow
dialog when authorization is missing.
