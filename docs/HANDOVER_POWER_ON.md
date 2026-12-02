# ARC: remote control and power-on, handover

Written 2026-12-02 by the previous maintainer, who no longer has access to the machine these tests ran on.
Everything below was measured on real devices; where something is a guess it says so. Addresses, keys, PINs and
names are deliberately left out: use placeholders such as `<TV_IP>`. Secrets (signing key, tokens) are not in this
repository and are not described here beyond their names.

Setting up access, the signing key, builds and a test TV on a new machine: see `RESUME_ON_A_NEW_MACHINE.md` first.

## 1. What ARC is (current)

Two Android apps in one Gradle project, released together by CI on every push to `main` (`build-N` = version 1.0.N):

- `app/` (package `io.archud`): runs on the TV. Home screen / HUD, ARC SEARCH, and **ARC LINK**, a small HTTP server
  (port 8765, PIN in header `X-Pin`) plus a UDP announcement (port 8766) that lets phones control the TV.
- `link/` (package `io.archud.link`, APK `arc-link.apk`): the family phone app. Pair once with the TV's address and
  PIN, then REMOTE, photos, audio, video, voice (Jarvis), POWER ON.

Last state at handover: TV app 1.0.77, phone app 1.0.77, repo head = the commit that added this file, CI green.
Note: the README still says "no background service"; that stopped being true when ARC LINK arrived. Update it.

Main TV-side classes: `LinkServer` (endpoints, `/key`, `/state`, `/type`, `/ytsearch`, media endpoints),
`LinkService` (foreground service, CPU and Wi-Fi locks, 30 s watchdog), `Announcer` (UDP announcement),
`Capabilities` (what the TV can do), `ScreenControl` (screen on, verified), `WatchdogJob` (15 min JobScheduler
restart), `AdbKeeper` (see section 6), `AdbClient` (ARC's own minimal adb client to the TV's own adb), `ArcAccessibility`.
Phone-side: `Finder` (hears announcements), `Store` (paired TV: host, PIN, id, MAC, capabilities), `TvClient`,
`PowerOn`, `RemoteActivity`, `WatchService`.

## 2. The requirement that drives everything

The owner's wording, kept close: the phone app must be able to **power on any TV on the same LAN, with no IR, with
no per-TV developer validation, and with no technical steps for family members**. Each install must **learn the TV's
functions by itself and supply them to every paired phone**, so no manual action is needed later. If one path is
closed by the platform, find another; never leave the user with a silent failure.

Numbered requirements (all stated by the owner):

1. Power on from the phone without IR, for any TV on the LAN where the platform allows it at all.
2. No dependence on a static IP or DHCP reservation. Each TV install has a permanent random ID (`tv_id`, 16 hex,
   made on first use, kept until reinstall or clear-data). Phones map TVs by that ID, never by IP. Many TVs and many
   phones (a family) must map automatically and resume on their own when a device returns to the LAN.
3. Phones may use random MAC addresses; never identify a phone by MAC. A TV's own MAC is acceptable as a wake key only
   when the TV can report a real one.
4. **ADB is not the engine.** It is not on for most TVs, needs developer options, and was unreliable. It is one
   optional rung of a ladder. Non-technical users cannot be asked to use it.
5. Each install reports capabilities (section 4); the phone enables only what works and says plainly what does not.
6. ARC on the TV restarts itself after a crash, a kill or a reboot (it cannot after a manual force-stop; Android
   forbids it).
7. Never say "on" unless the screen really is on. Verify, then report.
8. Size: the TV app has a ~1 MB ceiling (currently ~118 KB); enable a module only where the device supports it.
9. The phone should list every ARC TV it hears nearby (not only the paired one), and adding one is just entering the PIN.
10. Permissions may be requested at install; keep their scope narrow and say what they are for.

## 3. Hard rules learned the hard way

- Never send `KEYCODE_SLEEP` (223) or `KEYCODE_POWER` over adb to a box: on a set-top box it enters real standby,
  drops Wi-Fi, and only a physical key brings it back. `KEYCODE_WAKEUP` (224) is safe and is in ARC's adb whitelist.
- Never `am force-stop io.archud` on a TV to test: the app lands in Android's "stopped" state, nothing (no broadcast,
  alarm or job) can revive it, and ARC LINK is dead until someone opens ARC on the TV. To test standby, use
  `appops set io.archud WAKE_LOCK ignore` / `allow`, but see section 5: that only affects *new* lock acquisitions.
- When testing power on, ask the person at the TV to press standby; do not send power or sleep yourself.
- Verify a consent checkbox from a UI dump before pressing OK (the adb "Always allow" box is unchecked by default and
  Android 9 then forgets the authorisation at reboot).
- Delete screenshots right after reading them; they show the owner's accounts and Wi-Fi name. Prefer
  `uiautomator dump` for text.
- Push only changes the owner has seen. This repository is public: scan staged files for IPs, MACs, names, paths,
  PINs and keys before every push.

## 4. Capability list (what a TV reports)

Carried in the announcement and in `/state` (`caps=`), comma separated, built by `Capabilities`:

| Token | Meaning |
|---|---|
| `screenon` | ARC offers the screen-on request |
| `mac` | the TV can report a **real** hardware address (Android 11+ gives apps `02:00:00:00:00:00`, treated as unknown) |
| `bridge` | ARC holds its CPU lock: the TV looks off but stays reachable |
| `remote` | the Google TV Remote Service is installed (`com.google.android.tv.remote.service`) |
| `secure` | ARC holds `WRITE_SECURE_SETTINGS` |
| `lps` | Android Low Power Standby is on (it can cut ARC off while the TV sleeps) |
| `wifi` / `eth` | how the TV is connected |
| `cast` | Google Cast present |
| `adb` | ARC's own adb is authorised |
| `a11y` | ARC's accessibility service is switched on |
| `sdkNN` | Android API level |

Announcement (UDP broadcast every 3 s to the subnet broadcast address and 255.255.255.255, port 8766, plain text,
no secret in it): `ARCLINK1|id|name|ip|port|mac|screen|caps` where `screen` is `on` or `standby`.
Known weakness: it is unauthenticated, so anyone on the LAN who knows an ID can announce a fake address and a paired
phone would then send its PIN to it. Fix planned: a secret issued at pairing and a challenge in the handshake.
Observed: some phones never hear the broadcasts even though the TV sends them (7 datagrams per 10 s measured on the
TV). POWER ON therefore does not depend on them.

`/state` returns lines `module paired waiting tvid tvname tvmac screen caps foreground volume muted error`.

## 5. Measured facts (evidence log)

### 5.1 Waking a TV: what works and what does not

Devices tested: a Google TV (TCL, Android 14, MediaTek, Wi-Fi only, "TCL G13" build), a stock Android TV box (MarQ
DV6067H, Android 9), and a vendor-stripped Android 9 TV (INNOQ). Results are for the Google TV unless stated.

- **Magic packet.** A Wi-Fi chip in WoWLAN suspend matches the magic pattern (6x FF, then the MAC 16 times) only in a
  frame addressed to its own MAC. A *broadcast* magic packet never woke it. A *unicast* UDP datagram to the TV's IP,
  port 9, carrying the magic payload, woke it. Sending that payload to every address of the /24 (254 datagrams, about a
  second) woke it too, so no IP has to be known. A plain 8-byte unicast datagram did not wake it. The wake lasts about
  6 seconds, then the TV sleeps again unless told to stay up.
- **But the MAC is unobtainable for ordinary installs on Android 11+:** `NetworkInterface.getHardwareAddress()` returns
  the placeholder `02:00:00:00:00:00`; Cast `/setup/eureka_info` reports `mac_address` as zeros; the IPv6 link-local is
  stable-privacy, not EUI-64; `/proc/net/arp` is denied to apps (SELinux) even at targetSdk 29; `/sys/class/net/*/address`
  is denied. Only adb/root can read it. So the MAC route needs the MAC supplied some other way.
- **Single TCP connect** to the standby ports (8009, 8010, 6465, 6466, 8008), a unicast mDNS query for `_googlecast._tcp`,
  and the magic spray all failed once the TV had been in standby for several minutes: the Wi-Fi chip no longer answered
  ARP. After a few minutes in real standby, or after a **mains power cut**, the TV's Wi-Fi is off and **no network signal
  can wake it**. After a mains cut the TV sits in a cold standby with Android not running at all (verified by the Cast
  uptime: the TV had been off the network 13 minutes and booted only when someone pressed the physical power button).
  Only the remote, IR, CEC, a physical button or the TV's own "power on after power loss" setting can start it.
- **The reliable state ("bridge").** While ARC holds its partial wake lock, a TV that was turned off from its remote
  stays reachable: Android is `Asleep`, the display is `OFF`, but Wi-Fi, ARC LINK and the Remote Service stay up. The
  phone can then wake it at any time. Cost: the TV never reaches hardware standby.
- **Screen on from an app.** `PowerManager` `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` is **ignored** on the
  Google TV (wakefulness stays `Asleep`, display `OFF`) even though the call succeeds. What lit the screen: the real
  `KEYCODE_WAKEUP` through adb (`input keyevent 224`), and the **Home key sent through the Remote Service** (below).
  `Power` (26), `Wakeup` (224) and `TV_Power` (177) sent through the Remote Service did **not** wake it.
  `ScreenControl.wake()` tries the lock, then adb WAKEUP if authorised, then answers "The TV kept its screen off".

### 5.2 Android 14 Low Power Standby (the cause of "TV not on the network")

On the Google TV, `dumpsys power` shows a Low Power Standby controller (`mIsActive=true`, policy
`moderate_energy_use`) that, while the TV sleeps, **disables the partial wake locks and cuts the network of apps not on its
exemption list**. Exempt packages seen: Cast (`com.google.android.apps.mediashell`), `com.google.android.katniss`,
the MediaTek TV service, GMS, **`com.google.android.tv.remote.service`**, Netflix. ARC is not exempt: its lock shows
`DISABLED` and its port 8765 and announcements stop while the TV is asleep, whereas the Remote Service port 6466 stays
open. That is why the official Google TV phone app can power the TV on and ARC could not.
Proven fix when run from a computer: `adb shell settings put global low_power_standby_enabled 0`: the lock is held again
and 8765 answers while the TV is asleep.

**NOT WORKING YET inside the app:** `AdbKeeper.keepReachable()` is meant to make the same write from ARC (which holds
`WRITE_SECURE_SETTINGS`), but on the Google TV the value stayed at 1 after 75 seconds (two check cycles) when it was set
back to 1 by hand, so the app-side write did not take effect. No error is logged because the exceptions are swallowed.
It is not known whether Android rejects that write for non-system apps or something resets it. Investigate first: log the
result of `Settings.Global.putInt`, try `putString`, look at the `MANAGE_LOW_POWER_STANDBY` permission. Until it works,
switch the setting off from a computer once per TV, or use the Remote Service route (section 7). The TV used for the
tests was left with the setting at 0.

### 5.3 The Google TV Remote Service (protocol v2) from the LAN

Ports: TCP 6467 pairing, 6466 remote. Both accept only TLS 1.2. The client presents a self-signed RSA-2048 certificate
(any CN); the server certificate is not verified. Frames are varint length + protobuf.

Pairing (6467): outer message `f1=2 (protocol), f2=200 (status)` plus one payload field. Send `f10 PairingRequest{f1 "service",
f2 client name}` (reply f11); `f20 PairingOption{f1 Encoding{f1=3 HEX, f2=6}, f3=1}` (reply f20);
`f30 PairingConfiguration{f1 Encoding{3,6}, f2=1}` (reply f31); the TV then shows a 6-hex-character code.
Secret = SHA-256(client modulus || client exponent || server modulus || server exponent || bytes.fromhex(code[2:])), all
big-endian, even-length hex, exponent 65537 as `01 00 01`; the first byte of the digest must equal the first two hex
characters of the code. Send `f40 PairingSecret{f1 digest}`; `f41` = paired. The certificate is the credential.

Remote (6466): TV sends `f1 RemoteConfigure`; reply `f1{f1=622, f2 device_info{f1 model, f2 vendor, f3=1, f4 "1", f5 package,
f6 version}}`; TV sends `f2 RemoteSetActive`; reply `f2{f1=622}`; TV sends `f40 RemoteStart` = ready. Answer pings
(`f8{f1 val}` with `f9{f1 val}`) or the TV drops the link. Key: `f10{f1 = Android keycode, f2 = 3 (SHORT)}`.
Other verified features: app links `f90{f1 url}` (opens the matching app), volume push `f50`, foreground-app push `f20`,
text input `f21{f1 ime_counter=0, f2 field_counter=0, f3{f1=1, f2{f1=len-1, f2=len-1, f3=text}}}` (replaces the whole text in
an ordinary EditText, appends in YouTube TV's own search box; YouTube search is better done with the link
`https://www.youtube.com/results?search_query=<percent-encoded>`, which also handles Tamil). Enter (66) is not a submit.

Measured on the Google TV:
- **The 6-character pairing code is a plain text node** of `com.google.android.tv.remote.service`, activity
  `.pairing.PairingCodeActivity` (title "Device pairing request"), so an accessibility service can read it with no
  user typing. (`uiautomator dump` showed it.)
- **One credential, two simultaneous connections** to 6466: both reached RemoteStart and stayed alive 20 s. One shared
  credential can therefore serve every phone. (An earlier test on the box suggested the TV honours only the most
  recent *different* third-party client; sharing one credential avoids that.)
- The credential **survives a mains power cut**.
- **The Home key (3) sent over the Remote Service woke the TV from the asleep state** (display ON, launcher in front).
- Pairing over loopback from the TV itself works, but the key port 6466 stays silent for connections that come from the
  TV itself (loopback and its own LAN IP), so the phone, not ARC on the TV, must make the key connection.
- The Remote Service is exempt from Low Power Standby, so 6466 stays reachable while ARC is cut off.

### 5.4 ARC's own adb ("real keys")

`AdbClient` is a minimal adb client to the TV's own adb on `127.0.0.1:5555` (CNXN, AUTH token signature with
NONEwithRSA over the SHA-1 DigestInfo prefix, RSAPUBLICKEY struct, shell stream), key made on the TV
(`adb_key.pk8`, `allowBackup=false`), only `input keyevent N` for N in a fixed whitelist (3, 4, 19-25, 82, 85, 92, 93,
164, 187, 224). Needs a one-time Allow on the TV (tick "Always allow" and verify it). Measured on the Google TV: the
authorisation **survives a mains cut**. Android 14's Wireless debugging **resets at a mains cut**; with
`WRITE_SECURE_SETTINGS` (granted once: `adb shell pm grant io.archud android.permission.WRITE_SECURE_SETTINGS`)
`AdbKeeper.restore()` turned it back on at boot with nobody touching Developer options (it only restores what was on
before, never turns it on for a TV where it was off). ARC LINK and the Remote Service also come back by themselves
after a cold boot; only the very first boot needs the physical power key.

### 5.5 Other measured facts

- `appops set io.archud WAKE_LOCK ignore` does **not** release an already-held lock on Android 14; it affects new
  acquisitions only. A real lock-release test needs ARC to release its own lock (not built).
- ARC's `LinkService` is not exported and `BOOT_COMPLETED` cannot be broadcast from the shell; restart a stopped ARC with
  `am start -n io.archud/.HomeActivity`.
- On set-top boxes (Android 9) the lock + the accessibility lock-screen route kept the TV reachable and a phone
  "SCREEN ON" woke it; the Wi-Fi chip there does not wake from the network at all in real standby.
- Cast `/setup/eureka_info` (port 8008) reports uptime since boot: handy to prove a cold boot.
- `getHardwareAddress()` placeholder and the ARP restrictions apply to the phone app too (targetSdk 34).
- App update disables ARC's accessibility service; re-enable with
  `settings put secure enabled_accessibility_services io.archud/io.archud.ArcAccessibility` and
  `settings put secure accessibility_enabled 1` (or have ARC do it with `WRITE_SECURE_SETTINGS`).

## 6. What the code does today (power-on path)

Phone `PowerOn.run()`:
1. If ARC LINK answers over TCP at the saved address: send `/key k=screenon` (ARC then lights the screen and verifies it).
2. Else scan the phone's own subnet for port 8765 (48 threads, 500 ms), ask each responder `/state` once with the saved
   PIN and match `tvid`; on a match adopt its address and go to step 1.
3. Else, if a real MAC is known: send the magic payload to every address of the subnet (saved address first, then
   .1-.30, then the rest; at most /22 wide, wider is cut to a /24) for up to 8 rounds, and when the TV answers, step 1.
4. Else say plainly that the TV is off the network and needs its own remote once.

TV `ScreenControl.wake()`: take a screen wake lock, wait for `isInteractive`, else adb WAKEUP if authorised, else
answer HTTP 409 "The TV kept its screen off." The REMOTE status line follows `/state` replies (ON, or
STANDBY - TAP POWER ON), not UDP.

## 7. Next work (in priority order)

1. **Remote Service route for installs with no adb and no secure-settings grant** (the general case). Plan, each step
   backed by section 5.3:
   - ARC on the TV pairs itself with the Remote Service over loopback (pairing on 6467 works locally). It needs the
     6-character code: read it from the `PairingCodeActivity` window with the accessibility service (user switches on one
     toggle, ARC opens the exact Settings page; keep the service's scope to that one window and update the README and
     the service description, which currently say it reads no screen text).
   - ARC stores the resulting credential (self-signed cert + key) on the TV and serves it to paired phones over the
     PIN-protected link (a new endpoint; never over an unauthenticated one).
   - The phone connects straight to the TV's 6466 with that credential. To power on, send the **Home key (3)**; verify
     with `/state` or the announcement. The same connection carries keys, volume, app links and text (5.3). Prior
     implementation of the protocol exists in this repository's history: `AtvCert`, `AtvRemote`, `Pb` (phone, commits
     around `1e66047`) and the TV-side copy (around `5155de8`/`67d399e`), later removed; the hand-built DER certificate
     code is the reusable part.
2. **Capability learning and reporting.** Extend `Capabilities` with measured outcomes: which screen-on rung worked
   (record it in preferences and report it), whether the Remote Service credential exists, whether the TV stays reachable
   while asleep (probe from the phone), the TV's wake behaviour. The phone shows only what works and shows a plain
   "needs attention" reason otherwise.
3. **Phone lists every ARC TV it hears or finds** (announcements plus the subnet scan of step 2 above), not only the
   paired one; adding is entering the PIN. Multiple TVs and phones; remember TVs by `tv_id`.
4. **Guided first-run on the TV**, TV remote only, plain words: the accessibility toggle, optional "display over other
   apps" if a later screen-on rung needs it, and a note about the TV's own "power on after power loss" setting (not
   exposed through any Android setting; it lives in the vendor menu). Also fix the announcement's trust problem
   (secret issued at pairing, challenge-response, paired-phone list on the TV).
5. **More screen-on rungs for TVs with no adb and no Remote Service**: a transparent turn-screen-on activity (needs the
   background-launch exemption: `SYSTEM_ALERT_WINDOW`, or ARC being the default home), a full-screen-intent
   notification, CEC from an always-on box on the same HDMI chain (the box needs HDMI-CEC enabled; untested), vendor
   Wi-Fi remote protocols (the INNOQ's vendor remote sends `<phoneIp>&<androidKeycode>` as UDP broadcast text to port 10030).
6. **Housekeeping**: make `AdbKeeper.keepReachable` really switch Low Power Standby off (section 5.2), update README (no background service claim), add an in-app "ARC isn't running on the TV, open it once"
   message when the TV answers ping but not ARC LINK, let ARC release its own lock for a real-standby test, and keep
   CI hardened (the Gradle retry on Maven 429 is in `.github/workflows/build.yml`).

What cannot be done, so do not promise it: waking a TV whose Wi-Fi is off (after a mains cut or long deep standby), or
waking it with no TV-side privilege at all. Android deliberately requires an approval before an app can wake a TV or
pair with its Remote Service, and brute-forcing the pairing code would defeat that protection; do not do it.

## 8. How to test on a device (no developer skills needed on the user's side)

Tools in `tools/` (stdlib only, Python 3): `tools/atv_remote.py` (pair with the Remote Service, hold connections,
send keys) and `tools/wake_probe.py` (watch, probe ports, send the magic payload to a subnet). Set `ARC_TV_HOST` (and
`ARC_TV_MAC`, `ARC_SUBNET` for the spray) in the environment; nothing is hard-coded.

Standby test: put the TV into standby with its own remote, wait for pings to stop (that proves real standby), then try
one wake method at a time with 12+ seconds of dead pings between tests, and check `dumpsys power | grep mWakefulness` and
`dumpsys display | grep mScreenState` over adb to see the true state. Re-run a known-good control first: tests that
looked contradictory were caused by the TV having settled into a deeper state in between, or by a mains cut done in the
middle (the latter resets the TV's network and debugging state).
Update a TV without a shell to GitHub: ARC's own update prompt (UPDATE is focused on first open; OK; the system installer
dialog needs a tap on its Update button, tap coordinates differ per TV, read them from `uiautomator dump`). Read CI
without a PC network path to GitHub by opening the Actions page in the TV's browser and taking one screenshot.
Git Bash on Windows needs `MSYS_NO_PATHCONV=1` for device paths; write long scripts with an editor, not a heredoc
(backslashes get collapsed); there is no local Java compiler, CI is the compiler.

## 9. Security notes

- ARC LINK: 4-digit PIN over plain HTTP on the LAN; 5 wrong tries lock it for a minute; only local addresses are
  accepted. Any adb access and any shared Remote Service credential must be handed out only over this PIN-protected link.
- The Remote Service credential gives full remote control of the TV: store it app-private, never log it, never put it in
  an announcement.
- Wireless debugging restore (`AdbKeeper`) is conditional and needs a permission that adb grants once; review before
  shipping it to anyone but the owner.
- Never commit a PIN, address, MAC, name, key or token. Signing uses GitHub secrets `ARCHUD_KEYSTORE_B64` and
  `ARCHUD_KEYSTORE_PASSWORD` (values are not in this repository); a fork needs its own key.
