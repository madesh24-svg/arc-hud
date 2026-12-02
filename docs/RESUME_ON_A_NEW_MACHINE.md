# Resuming ARC on a new machine

Everything you need to pick this project up from nothing: access, signing, building, installing, first checks.
Read `HANDOVER_POWER_ON.md` next for what was measured and what to build. No secret, address, PIN or personal path
belongs in this repository; this document describes where each one lives, not its value.

## 1. Checklist

| Need | Why | Replaceable? |
|---|---|---|
| Push access to this repository | everything ships by pushing to `main` | yes, any new token or login works |
| The app signing key (or a decision to make a new one) | updates only install over an older build if signed with the same key | **only the original file keeps existing installs updating**; a new key means one reinstall per device (section 4) |
| `adb` (Android platform-tools) | install, inspect and test on a TV | yes |
| Python 3 and `openssl` | the test tools in `tools/` | yes |
| A Java/Android SDK | **not needed**: CI compiles | optional, only for local builds |

## 2. Get the code

    git clone https://github.com/madesh24-svg/arc-hud.git
    cd arc-hud

Layout: `app/` is the TV app (`io.archud`), `link/` the phone app (`io.archud.link`), `docs/` this and the handover,
`tools/` test scripts, `.github/workflows/build.yml` the CI. Version numbers follow the CI run: build N = version 1.0.N.

## 3. GitHub access

Nothing has to be exported from the old machine; the old credential is not meant to travel. Create a new one:

- **Fine-grained personal access token** (GitHub: Settings, Developer settings, Personal access tokens): select only this
  repository, with Contents read and write, **Workflows read and write** (pushes change the CI file), Actions read (to
  read build results) and Metadata read. A classic token needs `repo` and `workflow`.
- Or skip tokens: sign in through Git Credential Manager (browser sign-in), `gh auth login`, or an SSH key.
- Store the token in the operating system's credential store, never in a file in this repository, never in a command that
  is saved in shell history, never in a commit message.
- **Revoke the previous machine's token** from the same GitHub page once the new one works, so nothing is left behind on
  a machine you no longer control.

The CI does not use your token. Its signing secrets are separate repository secrets (next section).

## 4. The signing key

Android installs an update only if it is signed with the same key as the installed app. CI reads the key from two
repository secrets (Settings, Secrets and variables, Actions):

- `ARCHUD_KEYSTORE_B64`: the PKCS12 keystore, base64 on one line
- `ARCHUD_KEYSTORE_PASSWORD`: its password; the build uses it as both the store and the key password, alias `archud`

GitHub never shows a secret's value after it is saved, so keep the original keystore and its password somewhere private
**outside this repository** (a personal password manager or encrypted drive).

**If you still have the original keystore:** only set the two secrets again if they are missing. Nothing else changes and
every installed app keeps updating in place.

**If you do not, or want a clean start:** make a new key and replace the secrets.

    keytool -genkeypair -alias archud -keyalg RSA -keysize 2048 -validity 10000 -storetype PKCS12 -keystore archud.p12
    base64 -w0 archud.p12        # paste this as ARCHUD_KEYSTORE_B64; the password you chose is ARCHUD_KEYSTORE_PASSWORD

Then push any change. Consequence, once per device: Android sees a different app, so the new build cannot be installed
over the old one. Uninstall ARC (TV) and arc-link (phone) first, install the new build, pair again with the PIN. On a TV
you also redo the adb Allow tap and the accessibility toggle, and the TV gets a new ID. Nothing else is lost.
Check which key signed a release with `apksigner verify --print-certs arc-hud.apk` (Android build-tools).
Never commit a keystore, a password or a base64 blob; `*.jks`, `*.p12` and the signing folder are already git-ignored.

## 5. Building and releasing

Push to `main`. CI builds both apps, signs them, and publishes a release `build-N` with `arc-hud.apk` (TV),
`arc-link.apk` (phone) and `oui.tsv.gz` (device-name list). Latest TV APK:
`https://github.com/madesh24-svg/arc-hud/releases/latest/download/arc-hud.apk`.

- Read the result on the Actions page of the repository (`/actions`). A failure with "429 Too Many Requests" while
  resolving Gradle dependencies is a Maven Central download flake; CI already retries up to 3 times on download errors only.
  A real compile error fails at once and the annotation on the run names the file and line.
- There is no required local compiler. When you do not have one, check strings and brace balance by eye or with a script
  before pushing, and let CI be the compiler.

## 6. Installing and updating on devices

- **TV, first install:** `adb install -r arc-hud.apk`, or download it on the TV and open it. Then `adb shell pm grant io.archud
  android.permission.ACCESS_COARSE_LOCATION` (Wi-Fi name) if you want the HUD to show it.
- **TV, updates:** ARC's own prompt. Open ARC; when it offers "Update to ARC HUD 1.0.N", UPDATE is already focused:
  press OK; the system installer's Update button then needs a tap (find its coordinates with `uiautomator dump`). An app update
  turns the accessibility service off: switch it on again (the settings page, or
  `settings put secure enabled_accessibility_services io.archud/io.archud.ArcAccessibility` then
  `settings put secure accessibility_enabled 1`).
- **Phone:** install `arc-link.apk` once by hand (some phone makers block installing from a shell); after that it updates
  itself from the same release. Pair it with the TV's address and the 4-digit PIN shown under ARC SETTINGS, ARC LINK.
- Do not `force-stop` ARC on a TV to test; Android then refuses to restart it until someone opens it (see the handover).

## 7. A TV for development

1. Turn on developer options (Settings, About, tap the build number) and network or wireless debugging; `adb connect <TV_IP>:5555`.
2. In ARC on the phone, REMOTE, tap ENABLE REAL KEYS; on the TV tick "Always allow" **and check the box is ticked** before OK.
3. Once, from a computer: `adb shell pm grant io.archud android.permission.WRITE_SECURE_SETTINGS`. After that ARC restores
   wireless debugging after a power cut. ARC is meant to switch Android 14's Low Power Standby off by itself, but that did not
   take effect on the tested Google TV: for now run `adb shell settings put global low_power_standby_enabled 0` once.
4. Read what the TV reports: POST `/state` with the PIN in header `X-Pin` to `http://<TV_IP>:8765/state`; look at
   `caps=` and `tvmac=` (empty on Android 11+ is normal).
5. Test wake with `tools/wake_probe.py` and `tools/atv_remote.py` (environment variables are listed at the top of each
   file) following the standby procedure in the handover, section 8.

## 8. Keeping this repository clean (it is public)

Before every push, scan the staged files and the history for: personal paths or user-profile folders, employee or
account IDs, the company name, IP and MAC addresses, TV names, PINs, tokens, keys and passwords. Use placeholders such as
`<TV_IP>`, environment variables, and relative paths in docs and tools. Commits use the GitHub no-reply author address.
Stage files by name rather than `git add -A`. Delete screenshots of a TV after reading them: they show accounts and
Wi-Fi names.

## 9. Where things are

| Question | Where |
|---|---|
| What must the product do? | `HANDOVER_POWER_ON.md` section 2 |
| What was measured, and what cannot work? | handover section 5 |
| What to build next? | handover section 7 |
| How to test on a device? | handover section 8, this file section 7 |
| How releases are signed and published? | this file sections 4 and 5 |
| Test tools | `tools/atv_remote.py`, `tools/wake_probe.py` |
