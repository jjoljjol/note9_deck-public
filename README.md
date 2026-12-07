# Note9 Deck + Drawing Pad + Home WoL Relay

> A local system-management tool for **one Galaxy Note9 and one Linux laptop owned by the same person**. Only the owner's devices on the owner's home network and the owner's Tailscale account can use it. No port forwarding, no auth bypass, no hidden behaviour.
>
> **내가 소유한 Galaxy Note9 1대 + 내가 소유한 Linux 노트북 1대를 위한 로컬 시스템 관리 도구.** 내 홈 네트워크 + 내 Tailscale 계정으로 인증된 내 기기만 쓴다. 포트포워딩 없음, 인증 우회 없음, 몰래 동작 없음.

Turn an old Galaxy Note9 into three things in one device:

- **Icon deck** — finger taps run PC actions (Stream Deck style).
- **Drawing pad** — S Pen drawing tablet with pressure, tilt and hover sent to the PC.
- **Home WoL relay** — while the Note9 stays at home, it wakes the laptop with Wake-on-LAN on the home network (Phase 3, parked — see below).

## Status / 현재 상태 (2026-12-06)

Version **0.2.0-phase2** (versionCode 2). This is the state the public repo launches from.

| Item | Status |
|---|---|
| Deck keys F13–F20 end-to-end (phone → PC action) | ✅ Verified — F13 full screenshot proven 2026-12-05 |
| Tablet detected by libinput / Hyprland | ✅ Verified — `Note9 Pen Relay`, 71.08×146.28 mm |
| Hover moves the cursor without clicking | ✅ Verified — user confirmed 2026-12-05 |
| Pressure in Krita | ✅ Verified — user confirmed 2026-12-05 |
| Krita crash fix (pen leave-proximity) | ✅ Verified — user confirmed 2026-12-06, no crashes while drawing |
| Phone drawing area ↔ notebook canvas area matching | ✅ Fixed 2026-12-06 — aspect-preserving mapping, user confirmed a circle is a circle |
| Krita 6.0.5 (drawing) | ✅ Verified — stable, user confirmed 2026-12-06 |
| Xournal++ 1.3.8 (memo / note-taking) | ✅ Verified — works fine, user confirmed 2026-12-06 |
| LAMY EMR pen (third-party stylus) | ✅ Verified — works; S Pen must be ejected from the Note9 first |
| F14 area screenshot, F16 hold-repeat, F18 lock, battery % | ⏳ Not yet verified on hardware |
| F19 suspend / F20 poweroff | ⏳ Deliberately untested (disruptive) |
| Hover-menu firing in Krita | ⚠️ Intermittent, uncharacterized (reported 2026-12-06) |
| Public repo launch | 🎯 Monday 2026-12-07 |

## Scope / 범위

| Phase | Contents | Status |
|---|---|---|
| **Phase 1 — Deck** | BLE HID Keyboard F13–F20, 3×3 deck, key-listener daemon + scripts, battery report, screen stays on | ✅ Implemented, F13 proven |
| **Phase 2 — Drawing** | Digitizer HID (Report ID 2), pressure curve `pow(p, 1.3)`, hover cursor, fullscreen canvas, pen-relay virtual tablet, aspect-preserving mapping | ✅ Implemented and verified (this release, 0.2.0-phase2) |
| Phase 3 — WoL relay | Charging-based auto-switch, WoL magic packet, Tailscale-only endpoint | ⏳ Parked — wake tests failed (see WoWLAN); RelayManager logic done, auto-switch off |

Principles: the PC executes via a userspace key-listener daemon — the phone only sends keys. Icons live on the phone (Vector Drawables). No polling; a HID report is sent only when a button is pressed or the pen moves. Low power first.

> **Hyprland binds are NOT the mechanism.** An earlier version drove the deck through Hyprland `bind`s, but on this Hyprland 0.57.2 (Lua config) build the binds register yet never execute — proven with a trivial `touch` bind that never fired, and `hyprctl dispatch` fails the same way. The binds were removed. The deck now works through `key-listener.py` (below). Do not re-add Hyprland binds expecting them to work. / **Hyprland 바인드는 동작 방식이 아니다.** 예전에는 Hyprland 바인드로 덱을 동작시켰지만, 이 Hyprland 0.57.2(Lua 설정) 빌드에서는 바인드가 등록은 되는데 실행이 안 된다(trivial `touch` 바인드도 실행 안 됨, `hyprctl dispatch`도 같은 문제). 바인드는 제거했고, 지금은 `key-listener.py`가 동작시킨다. 바인드를 다시 넣어도 동작하지 않는다.

## Repository layout / 구조

```
deck.yaml                  # Deck definition (buttons, relay config) — single source of truth
                           # ⚠️ This copy holds REAL values (Wi-Fi MAC, Tailscale IP, home SSID).
                           #    Before any public-repo sync, replace them with placeholders
                           #    (AA:BB:CC:DD:EE:FF, 100.x.y.z, YOUR_HOME_WIFI).
scripts/                   # screenshot-full/area, mute-toggle, volume +/-, poweroff-delayed,
                           # wake-laptop.sh (Phase 3 test)
key-listener.py            # Notebook daemon: reads the Note9 keyboard device, runs the
                           # mapped script/action per key (F13–F20). systemd user service.
pen-relay.py               # Notebook daemon: reads "Galaxy Note9 Stylus", forwards events to
                           # the stable uinput virtual tablet "Note9 Pen Relay". systemd service.
libinput-tablet-test.c     # Diagnostic: lists libinput devices and tablet capability.
                           # Build: gcc libinput-tablet-test.c -o libinput-tablet-test -linput -ludev
install-notebook.sh        # PC-side installer (copies files, chmod +x, dependency check).
                           # NOTE: it still adds the old Hyprland binds and does NOT install
                           # the two daemons — install them manually (see Quick start step 1b).
hyprland-deck.conf         # Legacy Hyprland binds (F13–F20). NOT used — kept for reference only.
hyprland-deck.lua          # Legacy Hyprland Lua binds. NOT used — kept for reference only.
                           # Deck keys are handled by key-listener.py, not by Hyprland binds.
android/                   # Android app (com.note9deck, minSdk 29 = Note9 / Android 10)
  app/src/main/java/com/note9deck/
    MainActivity.kt        # Finger vs S Pen routing, screen stays on, BLE init
    BleHidManager.kt       # BLE HID Keyboard (Report ID 1) + Digitizer (Report ID 2)
                           # + Battery Service 0x180F + manual HID GATT service 0x1812
    DeckView.kt            # 3x3 grid, parses assets/deck.yaml (no hardcoding)
    DrawingView.kt         # S Pen only, local preview + Digitizer HID (Phase 2)
    RelayManager.kt        # WoL relay logic (Phase 3 activation pending)
  app/src/main/assets/deck.yaml   # Copy of deck.yaml bundled in the app
  app/src/main/res/drawable/ic_*.xml  # 9 icons stored on the phone
```

## Quick start / 빠른 시작

### 1a. PC (CachyOS / Hyprland) — scripts

```bash
git clone https://github.com/jjoljjol/note9_deck-public.git
cd note9_deck-public
./install-notebook.sh
```

The installer copies the files to `~/note9-deck`, makes the scripts executable, and checks for `grim`, `slurp`, `wpctl`, `hyprlock`, `notify-send`. (`hyprlock` is not installed by default — `sudo pacman -S hyprlock`. Until then, F18 lock falls back to `loginctl lock-session`.)

> The installer still contains the old Hyprland-bind step from Phase 1. Those binds are not used (see above) — the deck works through the daemon in step 1b. A future installer update will remove the bind step.

### 1b. PC — the two daemons (required, manual for now)

Copy the daemons and create the two systemd user services:

```bash
cp key-listener.py pen-relay.py ~/note9-deck/
chmod +x ~/note9-deck/key-listener.py ~/note9-deck/pen-relay.py
```

`~/.config/systemd/user/note9-deck-listener.service`:

```ini
[Unit]
Description=Note9 Deck key listener
After=graphical-session.target

[Service]
ExecStart=/usr/bin/python3 %h/note9-deck/key-listener.py
Restart=always
Environment=WAYLAND_DISPLAY=wayland-1
Environment=XDG_RUNTIME_DIR=/run/user/%U
Environment=DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/%U/bus

[Install]
WantedBy=default.target
```

`~/.config/systemd/user/note9-deck-pen-relay.service`:

```ini
[Unit]
Description=Note9 Pen Relay (virtual tablet)

[Service]
ExecStart=/usr/bin/python3 %h/note9-deck/pen-relay.py
Restart=always
RestartSec=3
Environment=XDG_RUNTIME_DIR=/run/user/%U

[Install]
WantedBy=default.target
```

Then enable and start both (adjust `%U` / the runtime-dir paths if your UID is not 1000):

```bash
systemctl --user daemon-reload
systemctl --user enable --now note9-deck-listener.service note9-deck-pen-relay.service
systemctl --user is-active note9-deck-listener.service note9-deck-pen-relay.service
```

Why two daemons: the Bluetooth HID devices renumber their `/dev/input/event*` nodes on every reconnect, so nothing may hardcode an event number. Both daemons find their device **by name** (`Galaxy Note9 Keyboard`, `Galaxy Note9 Stylus`) in `/proc/bus/input/devices` and re-discover it after a Bluetooth drop. `key-listener.py` turns key presses into script runs; `pen-relay.py` forwards pen events to the stable virtual tablet `Note9 Pen Relay` (see Phase 2).

### 2. Note9 (Android app)

1. Open `android/` in Android Studio (no Android SDK is bundled in this repo).
2. Replace the placeholders — **keep the two `deck.yaml` copies identical** (`deck.yaml` and `android/app/src/main/assets/deck.yaml`):
   - `AA:BB:CC:DD:EE:FF` → the laptop's Wi-Fi MAC (Phase 3 / WoWLAN target)
   - `YOUR_HOME_WIFI` → home Wi-Fi SSID (Phase 3)
   - `100.x.y.z` → the laptop's Tailscale IP (Phase 3)
   - Also replace the notebook Bluetooth controller address placeholder in `BleHidManager.kt` (`NOTEBOOK_BT_ADDRESS`) with your laptop's Bluetooth address — the phone initiates the HID connection to this address.
3. Build and install the debug APK on the Note9.
4. Grant Bluetooth permissions, turn Bluetooth on, and pair the Note9 with the PC (BlueZ). The app advertises as **"Note9 Deck"** (HID service 0x1812).
5. Tap a deck button — the matching script runs on the PC via the key-listener daemon.

Build (notebook, command line):

```bash
# JDK 17 is required. Android Studio's bundled JBR is Java 25, which Gradle 8.2 rejects —
# set the Gradle JDK to 17 in Studio, or build from the terminal:
JAVA_HOME=/usr/lib/jvm/java-17-openjdk ANDROID_HOME=$HOME/Android/Sdk ./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

`gradlew` + `gradle-wrapper.properties` (Gradle 8.2) are in the repo. `gradle-wrapper.jar` is not (binary, not stored here) — regenerate it with `gradle wrapper --gradle-version 8.2` (needs JDK 17), or let Android Studio create it when opening the project.

### 3. Keyboard test without the phone (PC only)

```bash
# Verifies the script itself; the daemon path is verified after BLE pairing.
~/note9-deck/scripts/screenshot-full.sh
ls -l ~/Pictures/Note9Deck/
```

## Buttons / 버튼

| Button | HID | Daemon action (key-listener.py) | Press |
|---|---|---|---|
| 전체 (screenshot) | F13 | `screenshot-full.sh` | tap |
| 영역 (area) | F14 | `screenshot-area.sh` | tap |
| 뮤트 | F15 | `mute-toggle.sh` | tap |
| 볼륨− | F16 | `volume-down.sh` | tap / hold to repeat |
| 볼륨+ | F17 | `volume-up.sh` | tap / hold to repeat |
| 잠금 | F18 | `hyprlock` if present, else `loginctl lock-session` | tap |
| 절전 | F19 | `systemctl suspend` | long-press 1 s |
| 종료 | F20 | `poweroff-delayed.sh` (3 s grace) | long-press 1.5 s |
| 드로잉 | NONE | UI: toggle fullscreen canvas | tap |

Finger vs S Pen: `MotionEvent.getToolType()` — `TOOL_TYPE_FINGER` → deck, `TOOL_TYPE_STYLUS` → drawing. Never mixed.

## Phase 2 — Drawing / Digitizer

**Phase 2 — 드로잉 / 디지타이저.** S Pen events go to the PC as a BLE HID Digitizer (Report ID 2), alongside the Phase 1 keyboard (Report ID 1). The local preview on the phone is unchanged.

### BLE HID on this phone — read this first

On this Galaxy Note9 (Android 10), `BluetoothHidDevice.registerApp()` **succeeds but the system does not expose the 0x1812 HID service** in the GATT database (verified with nRF Connect and `dumpsys bluetooth_manager`: only Generic Access/Attribute, a Samsung vendor service, and Battery 0x180F appear). The app therefore adds its own manual HID GATT service `0x1812` to the same GATT server that already exposes the Battery Service:

- HID Information `0x2A4A`: `[0x11, 0x01, 0x00, 0x03]` (bcdHID 1.11, country 0, flags remote-wake + normally-connectable)
- Report Map `0x2A4B`: the HID descriptor (174 bytes, see below)
- HID Control Point `0x2A4C`: write, no response
- Protocol Mode `0x2A4E`: `[0x01]` (report protocol)
- Keyboard Report `0x2A4D` (Report ID 1, Input) and Digitizer Report `0x2A4D` (Report ID 2, Input), each with CCCD `0x2902` and Report Reference `0x2908`

`registerApp()` is still called (harmless here, may work on other phones), but the app does not depend on it. The **working report path is classic HIDP via `hidDevice.sendReport()`**; the manual 0x1812 service is what makes the device discoverable as a HID device. The phone initiates the HID connection to the bonded notebook (`NOTEBOOK_BT_ADDRESS` in `BleHidManager.kt`) with a retry loop, and re-attempts at most once per 5 s (throttled — pen events used to spam reconnects dozens of times per second while disconnected).

### Digitizer report layout / 디지타이저 리포트 구조

On the wire the digitizer report is 10 bytes: 1 byte Report ID + 9 bytes payload. (`BluetoothHidDevice.sendReport()` takes the report data *without* the Report ID — the Android stack prepends the ID byte. The code passes the 9-byte payload with `id = 2`. The keyboard report is 8 bytes payload + Report ID 1 = 9 bytes on the wire.)

| Byte(s) | Field | Range / 값 |
|---|---|---|
| 0 | Report ID | `2` (added by the Android stack, not in the payload) |
| 1 | Buttons | bit0 Tip Switch, bit1 Barrel Switch, bit2 In Range |
| 2–3 | X (little-endian) | 0..32767 |
| 4–5 | Y (little-endian) | 0..32767 |
| 6–7 | Pressure (little-endian) | 0..4095 |
| 8 | Tilt X (signed) | −127..127 |
| 9 | Tilt Y (signed) | −127..127 |

The HID descriptor is **174 bytes** (keyboard collection, Report ID 1; digitizer/pen collection, Report ID 2). The digitizer X/Y axes declare Physical Minimum 0, Physical Maximum 71 mm (X) / 146 mm (Y) — the Note9 screen size — plus Unit `0x11` (SI Linear, mm), Unit Exponent 0. This matters: without a physical size the kernel reports axis resolution 0 and **libinput ignores the tablet entirely** ("missing tablet capabilities: resolution"). Pressure and tilt declare no physical scaling (resolution 0, correct for non-spatial axes).

- **Pressure / 필압:** Android 0.0–1.0 → `pow(p, 1.3)` → 0..4095, so mid-pressure is kept alive (master spec §3).
- **Tilt / 틸트:** Android has no `AXIS_TILT_X/Y`; the code decomposes `AXIS_TILT` (0..π/2) and `AXIS_ORIENTATION` (−π..π): `tiltX = tilt·sin(orientation)`, `tiltY = −tilt·cos(orientation)`. Tilt is clamped to ±90° and scaled to ±127 (the HID Usage Tables convention; the descriptor declares Logical Minimum −127 / Maximum 127). The master spec §3 says "−90..90 as-is", but the code scales instead — if the Krita test shows wrong tilt, change the scaling in `BleHidManager.kt` (and flip the signs if the tilt direction looks reversed).
- **Hover / 호버:** Tip Switch OFF, In Range ON — the cursor moves, no line is drawn. **Fixed 2026-12-05:** Android dispatches stylus hover to `View.onHoverEvent()`, not `onTouchEvent()`; the app now overrides `onHoverEvent()` and routes it to the same pen logic (`handlePenEvent`). Before this fix hover never arrived at all, so the pen only reacted on touch and felt like a mouse that clicks everything. Verified: hover shows `TOOL_PEN=1`, X/Y moving, `TOUCH=0`, pressure 0; touch shows `TOUCH=1` + pressure. The pen is recognised as a mouse-like pointer — that is correct and expected; pressure and tilt are what make it a pen.
- **Barrel button / 펜 버튼:** bit1. The spec default is right-click (`pen_button: right_click` in `deck.yaml`); the host app decides what it does.
- **No duplicate reports / 중복 전송 없음:** byte-identical consecutive reports are skipped (§8 low-power rule). A pen held still sends nothing; the pen-up report always differs (Tip/In Range bits), so it is always sent.

### The tablet on the notebook (pen-relay)

The Bluetooth stylus device renumbers its `/dev/input/event*` node on every reconnect, and libinput ignored it anyway (resolution 0 — the BlueZ SDP cache still holds the old descriptor without physical size; unpair + re-pair would refresh it, deferred). So `pen-relay.py` reads `Galaxy Note9 Stylus` **by name** and forwards EV_KEY/EV_ABS/EV_SYN to a stable uinput virtual tablet **`Note9 Pen Relay`** (ABS X/Y 0..32767 with resolution X=461, Y=224; pressure 0..4095; tilt −127..127). libinput detects it (`tablet=1`) and Hyprland lists it as a tablet (71.08×146.28 mm). Krita sees a standard system tablet — no per-app integration is needed.

### Krita crashes — fixed and verified

**Krita 6.0.5 segfaulted 3 times on 2026-12-05** (21:40:00 / 21:40:45 / 21:41:26) in Qt6 `QGuiApplicationPrivate::processTabletLeaveProximityEvent` → `QPointingDevicePrivate::pointById` — Qt dies when the pen leaves proximity (`TOOL_PEN=0`). Each crash was preceded by `Can't send tablet event with no proximity surface, ignoring`.

**Fix deployed 2026-12-05 21:43:** `pen-relay.py` now **drops `BTN_TOOL_PEN=0`** — the virtual tablet stays `TOOL_PEN=1` once the pen has entered proximity, so Qt never receives the leave-proximity event that crashes it. Stroke end is `TOUCH=0`, so drawing is unaffected; the cursor simply stays at its last position when the pen is out of range.

**✅ Verified 2026-12-06:** the user drew circles in Krita (including with a LAMY pen) and confirmed "크리타 앱은 크게 문제가 없는거 같아" — no crashes during the session; Krita kept running, no new core dumps.

**Also:** Krita launched from SSH aborts on startup (`KisOpenGLModeProber` → `QGuiApplication` → `createEventDispatcher` → `qFatal`). **Launch Krita from the app launcher, not from SSH.** (The same abort happens with `QT_QPA_PLATFORM=xcb`.)

### Area matching / 화면 비율 보정 — fixed 2026-12-06

The HID space is a 0..32767 square. The first attempt mapped the drawing view into a centered 16:9 rectangle of that square (`LETTERBOX_TO_TARGET_ASPECT = true`, Y band 7168..25599), assuming the host preserves the aspect ratio. It did not work: a circle drawn on the phone still came out stretched ~1.5× horizontally in Krita (reported 2026-12-06 11:04 and 11:08). Turning the letterbox off (full HID range, 11:05) did not fix it either.

The real cause, measured 2026-12-06: the app is portrait-locked and the `DrawingView` is **portrait 1080×1928** (uiautomator bounds `[0,253][1080,2181]`, aspect 0.56), while the notebook screen is landscape 16:9. Mapping a portrait view onto a landscape screen without aspect compensation stretches everything horizontally.

**Fix (2026-12-06 11:20, `BleHidManager.kt`):** `mapPenXY` now preserves the phone view's aspect inside the HID square — X maps into the middle 56% of the range (7209..25558), Y uses the full range. The view aspect is a single named constant, `VIEW_ASPECT_RATIO = 1080f / 1928f`. `LETTERBOX_TO_TARGET_ASPECT` stays `false`.

**✅ Verified 2026-12-06:** the user drew a fresh circle after the fix and confirmed it is now a circle ("됐다").

Tradeoff, stated honestly: drawing now uses a narrower portrait strip centred on the screen, not the full screen width. That is the correct aspect-preserving behaviour for a portrait tablet on a landscape screen — the alternative is a distorted circle.

### Verified drawing apps / 검증된 드로잉 앱

**Krita 6.0.5 (drawing / painting)** — stable, no crashes while drawing (user confirmed 2026-12-06). Hover and pressure work. One open item: hover occasionally fires a menu in Krita (reported 2026-12-06 11:04, intermittent, uncharacterized — it is not clear whether the pen is purely hovering or lightly touching, or which menu is involved).

**Xournal++ 1.3.8 (memo / note-taking)** — works fine for memo and note use (user confirmed 2026-12-06: "이건 큰 문제가 없는데?"). Hover activation works there, and the user judges Xournal++ the more optimized side for pen use — it is a pen-first app, so hover and pen handling feel smoother than in Krita (a full painting app, where hover-menu firing was flaky). Recommendation: Xournal++ for notes and memos, Krita for painting.

### Pens / 펜

The digitizer is **standard Wacom EMR, not Samsung-locked**: a third-party EMR pen works too. Verified 2026-12-06 — a **LAMY EMR pen** works well, not just the Note9 S Pen.

**Caveat (Note9-specific):** to use a third-party EMR pen, the S Pen must first be **ejected from the Note9** — the digitizer only accepts pen input once the S Pen is undocked. This is Note9 hardware/firmware behaviour, not an app bug. It differs from Galaxy Tab, where the S Pen attaches magnetically and there is no internal slot gating the digitizer, so third-party EMR pens work without an eject step.

### Phase 2 acceptance checklist / 인수 기준

- [x] Digitizer HID descriptor added (Report ID 2; keyboard Report ID 1) — code done, first Gradle build succeeded 2026-12-05 (JDK 17 + Gradle 8.2 + SDK 34, `./gradlew assembleDebug` → `app-debug.apk`, 7.25 MB, v0.2.0-phase2) after fixing 3 latent compile errors (`registerApp` argument order, `REPORT_ID` Byte→Int, `AXIS_TILT_X/Y` → `AXIS_TILT` + `AXIS_ORIENTATION`)
- [x] Hover moves only the cursor, draws no line — verified 2026-12-05 (user confirmed)
- [x] Pressure works in Krita — verified 2026-12-05 (user confirmed)
- [x] Virtual tablet detected by libinput / Hyprland — verified 2026-12-05
- [x] No Krita crash on pen lift (draw + lift several times) — **verified 2026-12-06** (user confirmed)
- [x] Circle drawn on the phone is a circle in Krita (area matching) — **fixed and verified 2026-12-06** (user confirmed)
- [ ] Fullscreen canvas toggle works — not yet verified
- [ ] Tilt direction/scale correct in Krita — not yet verified

## Power rules / 저전력 규칙

- **Screen stays ON while the app is in the foreground** (`FLAG_KEEP_SCREEN_ON`). The original 5-second auto-dim was removed at the user's direction (2026-12-05) — a dimming screen hides the deck labels and covers the drawing canvas. There is no screen dimming in this release.
- No polling. HID reports are sent only on button presses / pen movement.
- Battery is reported via Battery Service 0x180F; below 20% the app logs a warning to lengthen the advertise interval.
- Keep the battery at 40–80%. Do not leave the charger plugged in at 100%.

## Wake on Wi-Fi (WoWLAN) — no Ethernet cable

This laptop has no Ethernet cable plugged in, so wired WoL does not apply.
The Wi-Fi card (MediaTek MT7925, driver `mt7925e`) advertises WoWLAN magic-packet
support, and `deck.yaml` targets the Wi-Fi MAC instead.
Enable it once (needs root):

```bash
sudo iw phy phy0 wowlan enable magic-packet
```

**Parked.** Wake tests all failed on 2026-12-05 (broadcast, NetworkManager-magic, and unicast magic packets — delivery to the awake laptop was verified with tcpdump, but the sleeping laptop never woke). The notebook suspends in `s2idle` only (`/sys/power/mem_sleep` offers no deep S3), and the mt7925e WoWLAN path in s2idle is suspected broken or gated by BIOS. By the user's decision, the wake problem is fixed last. The notebook stays on when the user goes out (screen off + lock), so Tailscale access always works. Phase 3 (relay auto-switch, Tailscale-only WoL endpoint) stays off until the wake path works.

> ⚠️ `deck.yaml` in this repo holds **placeholders** (`AA:BB:CC:DD:EE:FF`, `100.x.y.z`, `YOUR_HOME_WIFI`). The private repo holds the real values (Wi-Fi MAC, Tailscale IP, home SSID) — never copy real values into a public sync.

## Security / 보안

- This tool is for the owner's devices only. It adds no feature for anyone else's device.
- All remote access is via the owner's Tailscale account only. No port forwarding; SSH is key-only and never exposed directly.
- Wake-on-LAN sends the standard magic packet (6× `0xFF` + MAC ×16 = 102 bytes, UDP `255.255.255.255:9`, 3 retries, 5 s apart) to the owner's laptop on the owner's home network only.
- Checking the PC's status means the owner connecting to their own PC (Cockpit / SSH). Nothing is collected or sent in the background.

## Phase 1 acceptance checklist / 인수 기준

- [x] `note9-deck` folder on the PC, scripts executable (`chmod +x scripts/*.sh`)
- [x] F13 keypress saves a full screenshot to `~/Pictures/Note9Deck/` — verified 2026-12-05 via the key-listener daemon
- [x] Deck works end-to-end (phone HID keyboard → kernel device → daemon → script)
- [ ] F14 area screenshot, F15 mute, F16/F17 volume (incl. hold-repeat) verified on hardware — partially seen in daemon logs, effect not cleanly verified
- [ ] F18 lock verified (needs `hyprlock`; falls back to `loginctl lock-session`)
- [ ] Battery % is reported to the PC (Battery Service)
- [ ] Screen stays on in the foreground (implemented; long-session battery impact not measured)
- [ ] Back button in drawing fullscreen returns to the deck (implemented, not yet re-confirmed on hardware)

Phase 2 and Phase 3 checklists are in the master spec (`NOTE9-DECK-MASTER-FOR-MUSE-SAFE.md`, §9).

## Known limits / 알려진 한계

- Snapshot pushes cannot include binary files or preserve Unix file modes — run `chmod +x scripts/*.sh` after cloning, or use `install-notebook.sh` (it does this).
- Gradle wrapper: `gradlew` + `gradle-wrapper.properties` (Gradle 8.2) are in the repo. `gradle-wrapper.jar` is not (binary, not stored here) — regenerate it with `gradle wrapper --gradle-version 8.2` (needs JDK 17; Android Studio's bundled JBR is Java 25, which Gradle 8.2 rejects — set the Gradle JDK to 17 in Studio), or let Android Studio create it when opening the project. / Gradle 래퍼: `gradlew`와 `gradle-wrapper.properties`(Gradle 8.2)는 레포에 있음. `gradle-wrapper.jar`는 바이너리라 미포함 — `gradle wrapper --gradle-version 8.2`로 재생성(JDK 17 필요. 스튜디오 내장 JBR은 자바 25라 Gradle 8.2가 거부함 — 스튜디오 Gradle JDK를 17로 설정)하거나 스튜디오가 프로젝트를 열 때 생성하게 한다.
- `install-notebook.sh` still adds the old Hyprland binds and does not install the two daemons — install them manually (Quick start step 1b) until the installer is updated.
- The real Bluetooth stylus still has axis resolution 0 because BlueZ caches the old SDP descriptor (the virtual tablet is the working path). Unpair + re-pair would refresh it — deferred, needs confirmation on the phone.
- Hyprland 0.57.2 (Lua config) binds register but never execute on this build, and `hyprctl dispatch` fails the same way. The deck does not use Hyprland binds. Whether the user's other `exec_cmd` binds are affected is unknown — not asserted here.
- Hover occasionally fires a menu in Krita (reported 2026-12-06, intermittent, uncharacterized). Xournal++ does not show this problem.
- Volume/mute effect was seen in daemon logs but not cleanly verified on hardware; F14, F16 hold-repeat and F18 lock are untested on hardware.
- F19 suspend / F20 poweroff are disruptive and untested on hardware. Test only when the user explicitly wants them.
- WoL auto-switch (Phase 3) is parked by design in this release.

## Post-launch ideas / 런치 이후 아이디어 (not in this release)

These are planned or proposed, **not promised for the launch**:

- **Galaxy Tab support** — the app core (BLE HID + EMR digitizer) is standard Android and should mostly apply to a Galaxy Tab, whose larger landscape screen would suit drawing better. But the Note9-hardcoded values (digitizer physical size 71×146 mm, portrait `VIEW_ASPECT_RATIO`) must be made dynamic (read from the device at runtime). The user owns a Galaxy Tab S8 Ultra (14.6").
- **Hover-to-activate menus (with dwell)** — hovering the pen over a menu activates it, so menus can be navigated without tapping. It must be deliberate (hover + hold still briefly), not instant activation on any hover pass — otherwise it repeats the Krita hover-menu firing problem. Xournal++ already handles hover activation; Krita is the side that needs the deliberate design.
- **Pen side-button as eraser** — the barrel button (`BUTTON_STYLUS_PRIMARY`) is already sent in the digitizer report as bit1 (Barrel Switch), so this is an app-side mapping (configure Krita/Xournal++ to map the barrel button to eraser). Blocked for now: the Note9's own device setting intercepts the button press and launches the S Pen settings mode, so the button never reaches the app. The device setting (Settings → S Pen → button action) must be changed first; the phone settings need investigation before implementing.
- **Remappable deck hotkeys** — deck buttons defined by a config file mapping F13–F20 to actions, so functions can be swapped (e.g. app-launch hotkeys). Scope, config format and UI are not yet agreed.

## License

Apache License 2.0 — see `LICENSE`. / 아파치 라이선스 2.0 — `LICENSE` 파일 참조.
