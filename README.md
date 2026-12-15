# Blacks BlackBox - [▣] ᚠᛟᚱᚲ

Android app virtualization fork focused on modern Android compatibility and practical validation workflows.

**In short**: Android 14+ support, Android 16 network/compat hardening, QoL improvements, and slight privacy hardening!


## Why this fork? + Scope

I made this fork to make the apps I actually care about usable in a virtualized setup.

- Priority target: BlackBox working in Work Profile + Instagram support

- Not everything works yet (and it might never fully do). This fork is deliberately focused on apps I use.

- I *might* take requests if an app is genuinely needed.
- No game support for now (it’s a whole different level of work) besides Hill Climb Racing and Geometry Dash Lite. (Used for testing the BlackBox).


## Changes vs BlackBox & NewBlackbox

- Work profiles now work 100% in my validation path

- Android 14+/16 compatibility hardening via additional/updated system-service hooks (e.g. Credential Manager, IME/InputMethodManager, telephony registry)

- Privacy-first behavior tightened in PackageManager surfaces, with an explicit opt-in compatibility fallback toggle (`host_signing_fallback`)

## Changelog

<details>
<summary>15.12.26 - 4.9 - Stable Beta: Browser, WebView, Backup, Restore and more!</summary>

### Adblock via VPN Toggle
The BBox now blocks ads with a DNS filter through Android’s local VPN. It checks for a new filter list when you turn it on or open BlackBox, then about every 4 hours while BlackBox stays active.

### Backup, Restore, Cloning and Android IDs
Apps can be exported as `.00z` packages, with or without their data, and restored later! I also made app discovery and APK/APKS installation more reliable. Virtual Android IDs stay the same between launches.

### WebView and Browser
Every virtual process gets its own WebView data directory. I tested an embedded login and cache flow on Android 12, plus cloned Brave 1.88.136 and Firefox 155.0.1.

### A few more things
The Freeze button can be moved by holding it, and its position is saved. I also improved Gallery and MediaStore handling.

</details>

---

---

<details>
<summary> 10.05.26 - 4.7 Update: .apks support and gallery reworked and updated slightly </summary>

### Gallery . ݁₊ ⊹ . ݁˖ . ݁

Gallery preview now exposes a ```Share to app``` sheet inside Black's B-Box. Images and videos are shared as URIs, and the selected app is started with temporary read permission when it supports the content type. (Beta, at best)

#### APKS / Split APK install
Added support for installing `.apks` bundles inside Black's B-Box.

If you have a split APK bundle, rename it to `.apks` and install it from inside Black's B-Box through the normal import flow.
</details>

---

<details>
<summary> 30.03.26 - 4.6 Update: Freezing, Device Spoofing, and Media Sharing  </summary>

### Gallery . ݁₊ ⊹ . ݁˖ . ݁

Added a ```Send to BlackBox Gallery``` share target that lets users send photos and videos from the phone’s gallery into the virtualized B-Box.

Also includes a barebones gallery app inside Black's B-Box. It even plays videos!
Barebones, but it works!

#### Freeze ₊˚｡⋆❆⋆｡˚₊

Added a freezer button that lets you instantly freeze and kill a running app.

Ending Instagram doomscrolling with a single click. It is satisfying to do to be honest.
>Settings -> ```Freeze App instantly```

Also added an auto-freeze feature that can automatically freeze apps when you leave BlackBox.
>Main view -> Snowflake button

Lastly you can choose per app whether it should be excluded from auto-freeze, so selected apps stay running while everything else is frozen automatically. A bit janky, but it works.

>Enable auto-freeze -> Long-press app in Black’s B-Box -> ```Freeze Options```

#### 𝔻𝕖𝕧𝕚𝕔𝕖 𝕊𝕡𝕠𝕠𝕗𝕚𝕟𝕘

Added device spoofing, so apps inside BlackBox can see a custom device model, manufacturer, and Android ID.
>Main view -> More options menu -> ```Device Spoofing```
</details>

---

<details>
<summary> 27.03.26 - Browser works now </summary>

Brave Browser now runs inside Black’s B-Box on Android 16 (launches successfully and reaches the home/new-tab screen).
</details>

---

## Current status

- Builds successfully with `:app:assembleDebug`
- Targets physical ARM64 devices as the primary test path
- Smoke install+launch flow validated for main + work profiles
- VPN mode intentionally disabled on Android 14+ until full forwarding is implemented, it was simply not working


## Project goals (maybe)

- Improve Android 14+/16 app compatibility (system-service enforcement + crash fixes)
- Keep validation practical: smoke install/launch runs that produce logs + screenshots
- Support both main profile and work profiles (multi-user aware)
- Prefer privacy-first defaults, with explicit opt-in compatibility fallbacks when needed


## Quick start

```bash
./gradlew :app:assembleDebug

adb devices
adb -s YOUR_DEVICE_SERIAL install --user 0 -r app/build/outputs/apk/debug/BlackBox_*_universal-debug.apk
```

Replace `0` with the Android user ID of the work profile when installing there.

The build includes `arm64-v8a` and `armeabi-v7a`; x86/x86_64 are not currently supported.


## Credits

- Black00Z - Blacks BlackBox
- ALEX5402 - NewBlackbox
- asLody - VirtualApp
- didi - VirtualAPK
- jmpews - Dobby
- hexhacking - xDL
- CodingGay - BlackReflection
- tiann - FreeReflection

Made with (a lot of) Legacy Code and AI.
