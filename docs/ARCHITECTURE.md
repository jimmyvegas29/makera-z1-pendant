# Z1 Pendant: architecture

The map of the app: what each part does, who owns which state, how screens are put together, what
goes over the wire, and the rules that aren't obvious from any one file. Read this before changing
the pendant. `docs/DEVELOPMENT.md` has the protocol research and the history behind decisions;
this file is about how the code is built today.

**Keep it current.** Any change that moves state, adds a screen, changes what's sent to the machine
or teaches a gotcha updates this file in the same commit. Symbols are named so you can grep them;
`file:line` references are as of 0.1.14 (2026-12-02) and drift, so search for the symbol if a line
doesn't match.

Paths are relative to `android/shared/src/commonMain/kotlin/com/z1pendant/` unless they start with
`android/`, `ios/`, `python/` or `docs/`.

---

## 1. The big picture

```
 Compose UI (ui/*)  ──reads flows / calls──►  AppViewModel  ──owns──►  controllers
   App.kt picks one page                       global state            FilesController  (files/)
   MainScreen, RunScreen, ProbeWizard, …       prefs + hotkeys.json    RunController    (run/)
                                                                       ProbeController  (probe/)
                                                                       AnchorsController(run/Anchors.kt)
                                                                       UpdateController (update/)
                                                                       JogEngine        (jog/)
                                                                       HotkeyRunner     (hotkeys/)
                                                    │
                                                    ▼
                                    MachineLink  (link/MachineLink.kt, interface)
                                    MakeraLink   (link/makera/, the only implementation)
                                                    │ TCP 2222, framed 86 68 … 55 AA
                                                    ▼
                         Z1 Wi-Fi board (ESP32, pass-through + file server) ─► LPC1768 (Smoothieware)

 Platform (platform/*): prefs, hotkey file, haptics, clock, file picker, updater — Android / iOS actuals.
 python/z1sim.py: a simulator of the Z1 on the same TCP protocol, used by the sim-backed unit tests.
```

- **One process-wide `AppViewModel`** (Android: `viewModels` in `MainActivity`; iOS: a lazy global in
  `MainViewController.kt`). Everything else hangs off it.
- **The machine is the source of truth.** The app keeps almost no machine state of its own: positions,
  tool, overrides, assist modes, mesh, job progress all come from each status; outputs (light,
  vacuum, blower) from `diagnose`. Local copies are optimistic (a toggle flips at once) and get
  corrected by the next read.
- **Everything the app sends is ordinary G/M-code or the Makera frame types the stock apps use.**
  No firmware changes. Moves are always absolute (`G53`/`G90`); the app never leaves `G91` behind.

## 2. Source map

| Area | Files |
|---|---|
| Shell, state | `AppViewModel.kt` (state, actions, job tracking, hotkey load/migrate, keys), `ui/App.kt` (theme, navigation, global dialogs), `Haptics.kt`, `HapticPulse.kt`, `KeyInput.kt`, `JobTime.kt`, `JobTools.kt` |
| Platform | `platform/Platform.kt` (interface + `expect`s); `androidMain/…/platform/*`, `AndroidHaptics.kt`, `update/AndroidUpdater.kt`; `iosMain/…/platform/*`, `IosHaptics.kt`, `update/IosUpdater.kt`, `MainViewController.kt`; `android/app/…/MainActivity.kt`, `ShareActivity.kt`; `ios/iosApp/*.swift` |
| Link | `link/MachineLink.kt` (interface, `MachineStatus`, `Dialect`/`GrblishDialect`), `link/StatusParser.kt`, `link/SoftLimits.kt`, `link/MachineName.kt`, `link/makera/MakeraLink.kt`, `MakeraFrame.kt`, `Discovery.kt` |
| Main screen | `ui/MainScreen.kt`, `ui/HotkeyGrid.kt`, `ui/Handwheel.kt`, `ui/JogPad.kt`, `ui/Stepper.kt`, `ui/OverrideBar.kt`, `ui/StopButtons.kt`, `ui/ResetDialog.kt`, `ui/MoveDialog.kt`, `ui/SpindleDialog.kt`, `ui/AlarmUi.kt`, `ui/JobPanel.kt`, `ui/TempUi.kt`, `ui/Icons.kt` |
| Hotkeys | `hotkeys/Hotkey.kt` (model, defaults, JSON, `foldBlowerPair`), `hotkeys/HotkeyRunner.kt`, `ui/HotkeyEditor.kt` |
| Jogging | `jog/JogEngine.kt` |
| Files | `files/FilesController.kt`, `files/RemoteFiles.kt`, `files/JobInfo.kt`, `files/ShareInbox.kt`, `ui/FilesScreen.kt`, `util/Md5.kt` |
| Run a job | `run/RunModel.kt` (pure), `run/RunController.kt`, `ui/RunScreen.kt` (also `MeshSheet`, `ToolChangePopup`, `MeasuredLine`) |
| Probing | `probe/ProbeModel.kt` (pure: setup, sequences, EdgeFit), `probe/ProbeController.kt`, `ui/ProbeWizard.kt`, `ui/ProbeArt.kt` |
| Bed map, anchors | `map/BedMap.kt`, `ui/MapScreen.kt`, `run/Anchors.kt`, `ui/AnchorsScreen.kt` |
| Temperatures | `temp/TempTrace.kt`, `ui/TempUi.kt` |
| Updates | `update/Release.kt`, `update/UpdateController.kt`, `update/Updater.kt`, `ui/UpdateUi.kt` |
| Settings, console | `ui/SettingsScreen.kt` (also `ConsoleScreen`) |
| Utilities | `util/Fmt.kt` (number formatting identical to Java's), `util/Serial.kt` (hide the serial) |

## 3. AppViewModel: state, lifecycle, persistence

### Owned objects
`link: MakeraLink`, `haptics`, `files`, `updates`, `jog: JogEngine`, `runner: HotkeyRunner`,
`probe`, `run`, `anchors`. The UI reads `link.status`, `conn`, `outputs`, `latencyMs`, `firmware`,
`jobFile` directly. The VM wires the probe's "jog enabled" into `jog.enabled` + `cancelPending`.
(The controllers' `onSend` hooks are unused since 2026-12-08.)

### State the UI reads (all StateFlows unless noted)
| Group | Names |
|---|---|
| Jog | `dialSteps` `[0.005, 0.01, 0.1, 1, 5]`, `padSteps` `[0.01, 0.1, 1, 5, 10, 25]`, `steps` (current mode's), `axes` `XYZA`, `jogPad`, `axis`, `stepIndex` (per mode) |
| Connection | `target`, `discovered`, `scanning` |
| Messages | `snack` (SharedFlow, buffer 8), `console` (last 500 lines; `←` reply, `→` sent, `▶` action, `·` info) |
| Dialogs | `confirmFor` (hotkey confirm), `spindleAsk`, `spindleStopAsk`, `resetAsk`, `meshPrompt`, `alarmSheet`, `runPick` |
| Job | `job: JobView?`, `jobTools`, `jobStarted` (new job seen; MainScreen portrait consumes it to open the drawer) |
| Temps, alarm | `temps`, `tempLimits`, `tempWarn`, `beforeAlarm`, `alarmAtS`, `haltFromMessage`, `haltTemp`, `lastAlarm` |
| Limits | `softLimits` (default `SoftLimits.Z1`, replaced from `M211` on connect) |
| Main screen | `onMainScreen` (**plain var, not a flow**), `editMode`, `arrangeOrder`, `hotkeysExpanded`, `controlsOpen`, `zeroUndo` |
| Bed map | `mapGrid`, `mapMove` |
| Settings | `hapticStrength`, `volumeJog`, `keepScreenOn`, `tickMs`, `degPerClick`, `softClamp`, `zeroHold`, `hideSerial` |
| Hotkeys | `hotkeys`, `capture` (non-null while the editor waits for "press a button") |

### Start-up order
1. Property initialisers (to ~VM:403): prefs, hotkeys loaded and migrated (may rewrite the file),
   the link and all controllers built.
2. `init`: apply haptics / jog axis / step, `applyJogConfig()`, `jog.start()`,
   `updates.startupCheck()`, launch the collectors, connect if a target is saved and `autoConnect`.
3. Collectors: `link.messages` (log; `ALARM` text; overheat/driver messages → `haltFromMessage` 9/14/41;
   `Done ATC` → temperature tool mark), `link.status` (alarm edge: open the sheet on entry, clear on
   exit; per status `trackJob`, `assistAfterJob`, `trackTemps`), `link.sent` (log), `runner.lastError`
   (→ snack), `link.conn` (below).

**Rule:** properties declared *below* `init` (`lastAlarm`, `alarmSheet`, `stopping`, `resetAsk`,
`zeroUndo`, `mapGrid`, …) are initialised after the collectors start. Declare new state the
collectors read **above** `init`.

### Connection changes (`link.conn.collectLatest`)
- Not Connected → `jog.cancelPending()`.
- Lost / Disconnected / Connecting → cancel the soft-limit read, `forgetJob()`, clear `meshPrompt`.
- Connected after Stalled ("resumed", same socket) → only `lookUpName()`. Job kept, nothing re-read.
- Fresh Connected → `checkMeshOnConnect()` then `readTempLimits()` (one coroutine), `readSoftLimits()`,
  `lookUpName()` (only when the name is blank or equals the host; `config-get sd wifi.machine_name`).
- `connect(t)` saves the target and sets `autoConnect = true`; `disconnect()` sets it false. The link
  reconnects by itself.

### Job tracking (`trackJob`, `jobEnded`)
- A job = the status carries `|P:` (except the Wi-Fi board's canned `|P:1234,50,1200`, ignored
  twice: in the parser and in `trackJob`).
- New job: `queryJobFile()` (0xB7 → path + md5), download the file once per md5, parse tools and the
  time estimate (`JobFileParser`, `JobTimeEstimator`), reset the pace and the temperature trace.
  A job seen again after a link drop is a "rejoin": no `jobStarted`, trace resumes.
- End: `|P:` missing for 3 statuses in a row → feed / spindle overrides back to 100 % (`M220S100`,
  `M223 S100`) if needed, and `M370` if a mesh is active and we're not in our own Stop or an Alarm.
  Then, at the first Idle with no job and not in our own Stop (`AssistReset`), the assist modes the
  status reports on are turned off (`M332`, `.1`, `.2`, `.4`): finished or cancelled, whoever started
  the job. Waiting for Idle lets a cancel's `$X` and a finished job's bed clean pass (M486.1) go first,
  and makes sure the spindle has stopped (M332.1 with it turning would leave the fan on). Added 2026-12-04.
- `JobView` percent and time left: estimate-based when the file was parsed (`JobTime.leftAfter` ×
  `JobPace`, pace = real ÷ estimated over 180 s, clamped 0.6–1.8), else lines, else firmware %.

### Persistence
Prefs: SharedPreferences `"z1pendant"` (Android) / `NSUserDefaults.standard` (iOS).

| Key | Default | What |
|---|---|---|
| `host`, `port`, `name` | –, 2222, host | saved target |
| `autoConnect` | true | connect at start |
| `jogPad`, `axis`, `stepIndex`, `padStepIndex` | false, X, 2, 2 | jog mode, axis, step per mode |
| `spindleRpm`, `lastSetTool` | 10000, 1 | spindle start box |
| `haptic`, `volumeJog`, `keepScreenOn`, `tickMs`, `degPerClick`, `softClamp`, `zeroHold`, `hideSerial` | 0.7, true, true, 40, 12, true, false, false | Settings |
| `map.grid` | G9 | bed map grid |
| `runTileAdded` | false | one-shot migration flag |
| `updateCheck`, `updateLastCheck`, `updateLatestJson`, `updateSkipTag` | true, 0, –, – | update checks (6 h throttle) |
| `filesSort` | Newest | Files sort |
| `probe.*` (kind, corner, axisX/Y/Z, tool, x, y, depth, tip, edge, edgeFromHere, edgeMulti, edgeCount, edgeLength, alongSign), `probe.len.<TOOL>`, `probe.setterXY` | see §12 | probing |
| `run.gridX`, `run.gridY`, `run.clearance`, `run.inset`, `run.levelBelow`, `run.anchorId` | 3, 3, 5, 3, 2.0, – | Run |
| `anchors.<machine name>` | – | anchors (JSON) |

**hotkeys.json** — Android `filesDir/hotkeys.json` (non-atomic write), iOS `Documents/hotkeys.json`
(atomic). Format `{"format":"z1pendant-hotkeys","version":1,"hotkeys":[…]}` (see §7); read leniently.
Load pipeline: `shownFirst(addRunTile(migrate(import(file))))`, falling back to `Hotkey.defaults()`.
`migrate` folds the old Light on/off and Vacuum on/off pairs (exact labels), rewrites
`G53 G0 Z0` to `Z-2`, turns the old "Spindle stop" (M5) into the Spindle toggle, and runs
`foldBlowerPair` (any M811-only + M812-only pair, any labels). It rewrites the file only if the list
changed. `addRunTile` prepends the Run tile once ever. **Import skips both** (they run at next start).

## 4. Navigation (`ui/App.kt`)

No navigation library. `App` holds local booleans and picks one full-screen page; the first match wins:

1. `editorOpen` → `HotkeyEditor`
2. `probing` → `ProbeWizard` (from the main screen, Run, or Anchors; from Run/Anchors `requireZero`
   and the done button reads "Next"; it sits before Settings/Anchors so it can open over them)
3. `mapOpen` → `MapScreen`
4. `anchorsOpen` → `AnchorsScreen` (from Settings › Run)
5. `settings` → `SettingsScreen` (tap the machine name)
6. `console` → `ConsoleScreen`
7. `vm.run.active` → `RunScreen`
8. `files || runPick` → `FilesScreen` (`pickForRun` when opened by the Run hotkey)
9. otherwise `MainScreen`

`vm.onMainScreen = !(editorOpen || settings || anchorsOpen || console || probing || mapOpen || files || runActive || runPick)`.
It gates physical keys, the automatic alarm sheet, `ToolChangePopup` and the automatic update
prompt. **A new full-screen page must be added to that expression**, or hardware keys keep jogging
the machine while it's showing.

Overlays drawn over any page: snackbar, `SpindleDialog`/`SpindleStopDialog`, `MeshSheet`
(`run.meshShow`), `ResetDialog`, `AlarmSheet`, `UpdateDialog`, the mesh prompt (not dismissable:
Clear or Keep), the hotkey confirm (lists the G-code). `ToolChangePopup` only on the main screen.

Layout switches: `LocalWide` = window ≥ 600 dp; `LocalLandscape` = ≥ 840 dp and wider than tall.

Share-in (Android `ShareActivity` → `ShareInbox`): closes Settings/Console and opens Files, unless the
wizard, Run or the editor is open. Map/Anchors aren't closed, so Files waits behind them.

## 5. Machine link and protocol

### MachineLink interface (`link/MachineLink.kt`)
Flows: `conn` (Disconnected, Connecting, Connected, Stalled, Lost), `status`, `messages` (every
non-status text line; a quiet line's `ok` is left out), `sent`, `latencyMs`, `outputs`
(light / vacuum / blower; missing key = unknown), `jobFile`. Functions: `connect`, `disconnect`,
`sendLine(line, quiet, onAck)`, `feedHold`, `resume`, `reset`, `setPollIntervalMs`,
`refreshOutputs`, `assumeOutput`, `queryJobFile`, `downloadFile`, `listDir`, `makeDir`, `rename`,
`delete`, `uploadFile`, `readFileHead`, `pendingLines`, `fsLineMax` (128 on Makera), `dialect`.

`GrblishDialect` is the only place the stock commands are spelled:

| Call | Sends |
|---|---|
| home / unlock | `$H` / `$X` |
| zeroAxes / setWorkPosition | `G10L20P0X0Y0…` / `G10L20P0X<v>…` |
| feedOverride | `M220S<n>` |
| light / vacuum / blower | `M821`/`M822`, `M851`/`M852`, `M811`/`M812` |
| spindleOn / spindleOff | `M3 S<rpm>` / `M5` |
| setTool | `M493.2 T<n>` |
| spindleOverride | `M223 S<pct to 0.01>` |
| jogTo | `G53G1<axis><pos>F<feed>` |

### Frames (`MakeraFrame.kt`)
`86 68 | len u16 BE | type | payload | CRC16 BE | 55 AA`, len = payload + 3, CRC-16/XMODEM over
len + type + payload. Command lines are 0xA2 with no newline; real-time bytes 0xA1. The decoder
resyncs on bad frames. Types handled: 0x81 status, 0x82 diagnose, 0x71 firmware, 0x90 text,
0x83/0x84/0x85 file listing, 0xB0–0xB6 transfer, 0xB7 playing file, 0x91 refused.

### Reply routing (`MakeraLink.readLoop` → `onPacket`)
1. Transfer frames → the upload/download in progress.
2. File command frames → the waiting `fsCommand`.
3. 0x81 → status (`StatusParser`), latency, `reachedAt`. 0x71 → `firmware`. 0x82 → `parseDiag`.
   0xB7 → `jobFile`.
4. Anything else is text: each line starting `ok`/`error` pops the **oldest** in-flight line (FIFO)
   and calls its `onAck`; everything else goes to `messages`.

### Line queue
- `sendLine` refuses unless Connected (reason "machine not answering" when Stalled), and calls
  `onAck(false, why)` at once.
- Window = 2 lines in flight. `expectsOk(line)` = starts with `$` or a G/M/T/F/S/axis word with a
  number. **Other lines (`config-get`, `play`, `buffer`, `resume`, `time`, `ls`) are acked the
  moment they're sent**: callers wait for the real reply on `messages`.
- A line out waits for its own `ok`/`error` (`$H` answers once homing is done, ~4 s even from home),
  logged once after 4 s. **Ack timeout 30 s, not counting homing; it counts as success**
  (`onAck(true, "")`), so a line that never gets a reply can't jam the pendant. It's long because
  giving up too early hands the late `ok` to the next line.
- **`$X` is only sent when the machine is halted** (Alarm, or just after a reset or an `ALARM: …` line): the firmware doesn't
  answer it otherwise. In other states it's a no-op that counts as success, wherever it came from.
- While homing (`$H…`, G28, G28.2) nothing else goes out: the Z1 would answer `ok` and drop the line.
- Nothing new goes out while a reset's late replies may still come.

### Polling, stall, reconnect
- `?` every `pollMs` (200 ms; 50 ms while jogging), re-sent if unanswered after 600 ms.
- `reachedAt` = the oldest unanswered query at the time a status arrives: everything sent before
  it reached the machine (TCP keeps order).
- No status for 1.5 s → **Stalled**: if any in-flight line might still be sitting in the phone's
  socket (`sentAt ≥ reachedAt`), drop the socket at once (linger 0 → RST, so it can't run late);
  otherwise keep the socket, fail the queued lines, keep the in-flight ones, accept nothing new.
  Statuses return → Connected on the same socket.
- No status for 25 s → reconnect. Reconnect loop: TCP connect (3 s), first status within 2.5 s,
  1.5 s between tries; `conn` shows Lost after the first failure.
- `outputs` cleared on each connect; `firmware`, `jobFile` on `connect()`; `status` only on
  `disconnect()`.

### Outputs (`diagnose`)
`refreshOutputs()` sends `diagnose` raw (no queue, no ok); the reply 0x82 is
`{S:…|L:…|V:…|F:spindlefan state,pwm|G:light,beep,extendin,extendout,extendout pwm|…}`.
`light = G[0]`, `vacuum = G[3]`, `blower = F[0]`. Polled every 3 s **but not while jogging**
(`pollMs < 200`). Toggles (`toggleOutput`) assume the new state at once and re-read after 1.2 s;
unknown counts as off, so the first tap turns it on.

### Real-time
`feedHold` = `!`; `resume` = the line `resume` when the state is `Pause` (an M600 pause; `~` doesn't
end it), else `~`; `reset` = send 0x18 and fail the queued and in-flight lines at once
(`onAck(false, "reset")`, once per line); the in-flight ones stay in line for up to 1 s to take their
late replies (a `$H` cut short still sends its `ok`, 80 ms after on the Z1). Real-time bytes bypass
the Stalled gate and are dropped silently with no socket.

### Status fields (`StatusParser`, `MachineStatus`)
| Field | Parsed | Used for |
|---|---|---|
| state | `state` | everything; `isIdle`, `isAlarm` |
| `MPos`, `WPos` | `mpos`, `wpos` (WPos = MPos if missing) | readouts, jog, moves |
| `F` | actual, set, override | job panel, jog "settled", pace |
| `S` | rpm, target, override; `sFields` | spindle; `[3] [6] [7] [9]` = assist vacuum / blow / bed clean / anti-static (0-based); `[4]` spindle °C, `[5]` box °C |
| `T` | tool, tlo, toolTarget | spindle guard, tool-change popup, measure tool |
| `P` | line, percent, elapsed (≥ 3 fields, not the canned one) | job |
| `O` | mesh (largest correction) | mesh chip, M370 at job end, connect prompt |
| `H` | halt code (**not homed**) | alarm text (`ui/AlarmUi.kt` `haltText`) |

`homed` is always null on stock firmware, so checks written `homed != false` pass. `|C:` and `|W:`
are not parsed.

### Soft limits (`link/SoftLimits.kt`, `AppViewModel.readSoftLimits`)
On a fresh connect, once Idle with no job: collect messages, send `M211`, parse
`X min = … / X max = …` (an unmentioned axis takes the Z1's value; "is disabled" = no limit).
Fallback: `config-get sd soft_endstop.{x,y,z}_min` with maxes −1; then the built-in Z1 box
(X −207…−1, Y −206…−1, Z −102…−1). Applied by `applyJogConfig` to the jog engine; typed moves and
the map use the same limits; `bed` = the X/Y box when both directions are known.

### Discovery (`Discovery.kt`)
UDP 3333, the board's broadcast `name,ip,port,busy,…`. Android holds a multicast lock during the
3.5 s scan; iOS needs the Local Network permission.

## 6. Main screen (`ui/MainScreen.kt`)

Always at the top: header (name, status line, state pill — tap in Alarm opens the sheet; Files,
Console, Settings icons), then the **running-hotkey banner** (only after a hotkey has run 1.5 s, with
Cancel).

Building blocks (composable lambdas inside `MainScreen`): `dro()` (4 axis rows: work position, machine
position, **move**, **zero/undo**; tap a row to pick the axis; highlight hidden in pad mode),
`stepSelector()`, `stage(size)` (Handwheel or JogPad + corner buttons: dial/pad switch top-left,
probe top-right, map bottom-right in dial mode or beside the switch in pad mode), `hotkeyActions()`
(+ and Edit/Save), `hotkeyGrid(list, cols)`.

### Portrait (phones and portrait tablets)
Scrolling column: `dro`, `stepSelector`, then:
- **Collapsed** (`hotkeysExpanded == false`): the stage (sized to the space left: phones
  0.62–0.75 × width, wide 260 dp–0.8 × width) with the expand chevron (bottom-left), then the grid
  showing **`visible.take(8)`** (15 on wide screens).
- **Expanded**: no stage; a row with the collapse chevron (disabled in edit mode) and + / Edit; the
  grid with **all** shown hotkeys. **+ and Edit only exist in the expanded state.**
- **Edit mode**: the grid shows every hotkey (hidden ones at 50 % with an eye-off badge) in
  `arrangeOrder`, with a hint line.
- Columns: 4, or 5 on wide screens.

Below the scroll, the **controls drawer** (`ControlsDrawer`): closed = a 30 dp handle ("Feed N%" ·
"Hold · Resume · Stop/Cancel"); open = `JobDetails` (full height) or `JobLine`, Feed override,
Spindle override, `AlarmStrip`, `StopButtons`. Tap or swipe the handle. It opens itself when the
machine needs attention (`needsControls`: a job, Tool, Hold, Pause, Alarm; never plain motion) and
closes itself again if it opened itself or a job ran. A new job (`jobStarted`) opens it straight to
the job details once.

### Landscape tablet
Left 48 %: `dro`, a "Hotkeys" title with + / Edit, the grid (4 columns, **all** shown hotkeys), and a
fixed panel with Feed / Spindle overrides, `AlarmStrip`, `StopButtons`. Right 52 %: step selector and
the stage. **No drawer and no job panel** (no `JobLine`/`JobDetails`/temperatures) in landscape.

### Local state that resets
`jobDetails`, `autoOpened`, `hadJob`, `moveFor` and the banner timer are `remember` state inside
`MainScreen`, so they reset whenever another page replaces it. The main scroll state is hoisted
into `App` and survives.

## 7. Hotkeys

### Model (`hotkeys/Hotkey.kt`)
`Hotkey(id, label, icon "mi:<Name>" | "tx:<text>", kind BUILTIN|GCODE|SEQUENCE (editor only),
steps, confirm=false, onlyIdle=true, showOnMain=true, triggers)`. Steps: `Builtin(action)`,
`GCode(text)` (multi-line), `WaitIdle`, `Delay(ms)`, `RunHotkey(id)`. Triggers:
`Trigger(keyCode (Android codes), longPress, device?, label)`.

Defaults: Run, Home (confirm), Unlock, Zero XY, Zero Z, Go to XY0 (`G90 / G53 G0 Z-2 / G0 X0 Y0`,
confirm), Z up (`G90 / G53 G0 Z-2`), Light, Vacuum, Blower, Spindle, Next axis (hidden).
`SAFE_Z = "-2"` because the top soft limit is machine Z −1 (`G53 Z0` alarms).

### Built-ins (`AppViewModel.builtin`)
| BuiltIn | Does |
|---|---|
| HOME, UNLOCK | `$H`, `$X` (only sent in Alarm, §5) |
| ZERO_* | zero those axes, or undo (§9) |
| HOLD, RESUME, RESET | `!`; `resume`/`~`; `vm.reset()` (halt only, no confirm, no `$X`, unlike the drawer's Stop) |
| JOG_PLUS/MINUS, NEXT_AXIS, AXIS_*, STEP_UP/DOWN | local jog control |
| FEED_UP/DOWN/100 | `M220S` ±10 (10–300) / 100 |
| LIGHT/VACUUM/BLOWER_TOGGLE | `toggleOutput` (M821/822, M851/852, M811/812) |
| SPINDLE_TOGGLE | opens the start box or the stop box (never the generic confirm) |
| RUN_JOB | opens Files to pick a job |

### Runner (`hotkeys/HotkeyRunner.kt`)
Entry is always `vm.requestRun(h, test)`: `blockReason` (→ snack + thud), then the confirm dialog if
`confirm` (not for Test or the spindle tile), then run.
- `blockReason`: needs Connected unless every step is local (axis/step builtins); `onlyIdle` needs
  Idle (applies to instant ones too); a non-instant hotkey refuses while another runs.
- **Instant** = exactly one builtin from the instant set (hold, resume, reset, jog±, axis, step,
  feed, the four toggles, Run): runs inline, no ack wait, no banner, no jog lock.
- Otherwise a coroutine: banner, jog disabled, each G-code line sent and acked (120 s; a non-ok
  aborts), `;` comments stripped anywhere, lines starting `(` dropped, `WaitIdle` = queue empty +
  300 ms then Idle (30 min max), `RunHotkey` up to depth 6. `cancel()` sends a feed hold if a job is
  active.
- Toggle tile state: `toggleState()` in `MainScreen.kt` (light / vacuum / blower from `outputs`);
  the Spindle tile uses `spindleRunning()` (RPM > 0.5, or an M3 in the last 10 s) and shows its RPM.

### The grid (`ui/HotkeyGrid.kt`)
A custom `Layout` (tile 78 dp high, 8 dp gap, `topLeft(i)` placement) with **one gesture handler for
the whole grid**, so tiles can move under the finger:
- Normal: tap = finger up within **500 ms** without moving past touch slop → run; hold **2 s** → edit
  (a ring fills after ~240 ms); 0.5–2 s does nothing; a move past slop lets the page scroll.
- Arranging: drag a tile to a slot (others slide live; a shown tile can't cross into the hidden
  group and vice versa); tap opens the editor.

**Rule: long-lived pointer handlers read changing inputs through `rememberUpdatedState`.**
`pointerInput(<constant key>)` starts once and keeps running; anything it captured directly is frozen
at its first composition. The portrait grid is the same composable instance collapsed (8 items) and
expanded (all), so before 0.1.14 its `indexAt` checked taps against the stale 8-item list and every
tile past the 8th ignored taps. Now `latestItems`/`latestCols` are read at call time by `cellW()`,
`topLeft()`, `indexAt()`. Handwheel, PadButton, Stepper, OverrideBar and HoldZeroButton use the same
pattern. The grid's `onTap`/`onLong`/`onMove`/`onLift` lambdas are still captured directly — fine
only because they close over `vm` and state holders; wrap any new callback that closes over a plain
changing value.

### Editor (`ui/HotkeyEditor.kt`)
Label, icon, kind (switching keeps the first step of that type), G-code or sequence (steps can only
move up), guards, button bindings (sets `vm.capture`), Test run (runs the unsaved draft, skips
confirm), Save (`upsertHotkey`; new ones go to the end of the shown group — on a phone with ≥ 8
shown tiles they're only visible expanded), Delete.

### Physical keys (`AppViewModel.onKey`, Android only)
`MainActivity.dispatchKeyEvent` → `KeyInput` → `onKey`. Back, Home and Power are never consumed.
Capture mode (editor) records on key-up (long = ≥ 500 ms) on any screen. Otherwise keys act only
when `onMainScreen`: short bindings fire on down (or on up when a long binding also exists; the long
one fires at 500 ms). Volume keys jog ±1 click when `volumeJog` is on and they have no short binding.
Unbound gamepad buttons are swallowed on the main screen. iOS has no key wiring.

## 8. Jogging (`jog/JogEngine.kt`, `ui/Handwheel.kt`, `ui/JogPad.kt`)

- **Inputs:** dial detents (`vm.wheelClicks`: tick, every 10th a major tick), pad presses
  (`padJog`: selects that axis, sets the step), volume keys and Jog± hotkeys (`jog.click` directly).
  Each mode keeps its own step index. A uses the same numbers as degrees.
- **Dial:** detent every `degPerClick` degrees of finger rotation (a dial-geometry setting, not an
  A-axis setting); drawn rotated by whole detents so a tick lines up with the 12 o'clock marker.
- **Pad:** nothing is sent on touch. A tap sends one step on release; after 400 ms a hold repeats on a
  fixed clock (`padRepeatMs`) with `jog.holdRate` set; release cancels pending. (A step sent on touch
  made holds stop after one step: Smoothie plans a lone move to end at a standstill.)
- **Engine tick** (every `tickMs`, default 40):
  1. Not connected, no status, Alarm/Hold/Home/Pause/Tool/Sleep → drop clicks with a thud, end the
     session.
  2. A session starts only from a settled machine (Idle, or stationary ≥ 600 ms) with an empty queue
     and **a status newer than the first click**; clicks that can't start within 1.5 s are dropped,
     never stored up.
  3. Off-path check: the jogged axis must stay on its commanded path and the others where they were
     (Z is never checked as "another axis"; a learned `zRunOffset` corrects moving-Z readings).
     Something else moved the machine → drop, thud, end.
  4. Feed from the hand speed (clicks in the last 200 ms, or the hold rate) plus a lead correction;
     a cap on how far ahead the target may run (stopping distance at 150 mm/s² + one tick + buffer);
     extra clicks are dropped (thud, max one per 150 ms).
  5. Soft-limit clamp when `softClamp` is on, limits are enabled and `homed != false` (always, on
     stock): clamp, clear pending, double-knock haptic.
  6. Send `G53G1<axis><pos>F<feed>` **quiet** (one console summary per burst via `onJogDone`).
- `cancelPending` is called by: mode switch, pad release, a hotkey starting, link not Connected,
  `reset()`, probe and Run controllers.
- Config defaults: X/Y 3000 mm/min, Z 1000, A 1800 °/min; Z1 soft box until `M211` arrives.

## 9. Zero, moves, spindle, overrides, stop, alarm, job panel, temperatures

- **Zero/undo:** the row's zero button (connected + Idle) sends `G10L20P0<axis>0` and remembers the
  previous work value. Pressed again while the axis still reads 0 and the machine hasn't moved
  (0.0015 mm), it restores (`G10 L20`) — a DRO recall. Multi-axis zeros undo only if every axis
  qualifies. `zeroHold` makes it a 1.5 s hold.
- **Typed moves** (`MoveDialog`, `planMove`/`runMove`): Go to = `G90 G0 <axis><v>` (work); Move by =
  `G53 G0 <axis><machine end>` (never G91). Refused past the soft limits (XYZ) and without a status
  ≤ 1 s old.
- **Spindle box** (`SpindleDialog`): presets 4k–13k, RPM field; refuses when not Idle, a probe or no
  tool is in, tool ≥ 1000, RPM > 13000. A tool problem offers T1–T99 and Set tool (`M493.2 T<n>`).
  Start = `M3 S<rpm>` (tile stays "on" 10 s while it spins up; marks own motion because the firmware
  reports Run while the spindle turns). Running → `SpindleStopDialog` (M5).
- **Overrides** (`OverrideBar`): feed 10–200 % on the bar (hotkeys reach 300), 5 % steps, `M220S`,
  debounced 500 ms and held on screen until the status confirms; spindle in RPM around the target,
  50 %–200 % (max 13000 RPM), `M223 S`. Tap a non-100 value for "Back to 100%?".
- **Stop** (`StopButtons` → `ResetDialog` → `stopAndClear`): halt (0x18), wait for Alarm (≤ 2 s)
  + 300 ms, `$X`, `M370` if a job ran; `stopping` suppresses the alarm sheet and a duplicate M370.
  `clearAlarm` = `$X`, or `stopAndClear` if a job is still open.
- **Alarm** (`ui/AlarmUi.kt`): `haltText` maps `|H:` codes (1 by hand, 2 homing, 3 probe, 9 spindle hot,
  10 soft limit, 13 e-stop, 14 PSU hot, 15 not homed, 21–26 limit/motor, 41 spindle driver, …).
  `AlarmStrip` in the drawer; `AlarmSheet` opens by itself on entering Alarm when on the main screen
  and not stopping. Clear is disabled while an overheat is still at its limit.
- **Job panel** (`ui/JobPanel.kt`): `JobLine` (%, bar, time left) and `JobDetails` (file, banner slot
  = `TempBanner` + `MeasuredLine`, %, line N of M, Mesh chip → `MeshSheet`, tool-change card,
  elapsed / left / done at, feed / spindle / state, tool list with "in ~N min", `TempCard`).
- **Temperatures** (`temp/TempTrace.kt`): spindle = `sFields[4]`, box = `[5]`; limits from
  `config-get sd temperature_control.{spindle,power}.max_temp` (default 70 / 60); one sample per 2 s
  per job, tool marks on `Done ATC`; warning within 5 °C of a limit (1 °C hysteresis) during a job.

## 10. Files

- **Wire** (`MakeraLink`): file commands `ls -s` / `mkdir` / `mv` / `rm` as 0xA2 lines with spaces sent
  as 0x01, one at a time, **≤ 128 bytes** (a Wi-Fi board bug mixes longer lines with leftovers),
  replies 0x83 (listing chunk) / 0x84 (done) / 0x85 (failed), 8 s timeout (30 s for `rm`).
- **Download:** stop-and-wait 0xB0 `download <path>\n` → 0xB1 md5 → 0xB2 packet count (≤ 1024 ×
  8 KB) → 0xB3 seq each → 0xB4; 0xB5 aborts; each request 5 tries × 1.5 s. `readFileHead` stops early.
- **Upload** (the board drives it): `time <epoch>` first, then 0xB0 `upload <path>\n` + 0xB1 md5, answer
  the board's 0xB2 (count + 4096-byte packets) and 0xB3 seq requests; 0x91 / early 0xB5 = busy
  (retried 15 s); cancel/failure sends 0xB5 so the board deletes the partial file. Paths must start
  `/sd/`.
- **`FilesController`:** starts at `/sd/gcodes`; read-only when not connected or a job is running/held/
  paused/tool-changing/homing; the playing file (and its folders) can't be changed. Rename and new
  folder clean names (`cleanName`) and refuse clashes (case-insensitive). Move via `moveSafely`
  (detours through a short temp name when `mv` would exceed 128 bytes; undoes on failure). Upload
  waits up to 10 s for the link (the picker often drops it), ≤ 64 MB, exact-name clash →
  Replace / Keep both / Cancel. Job info reads the header only.
- **`FilesScreen`:** header (or "N selected" bar), breadcrumbs (drop targets), sort chips, read-only
  banner, upload strip, list with hold-to-select and drag-to-move (handled on the Initial pass so the
  list doesn't scroll; auto-scroll near the edges), file sheet (Run / Job info / Rename / Delete),
  upload sheet, share dialog.

## 11. Run a job

`vm.run` (`run/RunController.kt`), UI `ui/RunScreen.kt`, logic `run/RunModel.kt`.

- **Entry:** the Run tile or a file's Run → `FilesScreen(pickForRun)` → `vm.run.open(path)`: downloads
  the file, computes `Toolpath.extents` (G1/G2/G3 end points, Z-only plunges included, so drilling files have a box), `cutsBeforeToolChange`, tools and
  time, the CAM offset, Anchor 1 and `zprobe.max_z` (default 100).
- **Reset every run:** step, origin (Current), Z probe, scan at start, leveling, measure tool (on),
  laser state, scan state. **Remembered:** grid X/Y, clearance, inset, level-below, last custom anchor.
- **Step 0 Origin:** Current (sends nothing), Anchor 1 + offsets (`G10L2P0X..Y..`), Custom anchor +
  offsets (+ optional saved Z), Where the spindle is (`G10L20P0X0Y0`), Custom · 3D probe (opens the
  probe wizard with `requireZero`). Lines sent once per choice (`originKey`), only when Idle.
- **Step 1 Checks:** laser banner, Probe Z at start (locked on for Anchor 1 / an anchor without Z),
  Scan margin (now, and/or at start), Auto leveling (height, inset, points), Measure tool at start.
- **Step 2 Assist:** switches that send at once: vacuum `M331`/`M332`, blow `.1`, bed clean `.2`,
  anti-static `.4`; state from `|S:` fields 3/6/7/9. They stay armed in the firmware until M332[.n] or
  power-off (any later M3 starts the vacuum / blower), so the app turns them off when a job ends (§ Job tracking).
- **Step 3 Run:** time, tools, the precheck list in machine order, start blockers (`startBlock`:
  measuring, not ready, file not loaded, no cutting moves, off the bed, too narrow to level, laser needed but the file cuts
  before its first M6).
- **Start:** `M370`, then each of `RunCommands.startLines` as `buffer <line>\n`, then
  `play <path, spaces as 0x01>`. Without leveling one `M495 X..Y..[C..D..][O..F..]P1`; with leveling
  `M670 Z<levelMaxZ>`, the scan/Z M495 (no P), the leveling `M495 … A..B..I..J..H..P1`, `M670 Z<max_z>`.
- **Laser check** (`withLaser`): anything needing the laser (Z probe, scan, leveling) first makes
  sure T0 is in and measured (`probe.loadLaser`: `M493.2 T0` + `M491`, or `M6 T0`) and compares the
  setter reading with the laser probe's learned length.
- **Measure tool at start** (`ToolMeasure.plan`): the stock Z1 skips `M6 Tn` when Tn is already in,
  so when the job's first tool is the one in the spindle (or the file cuts before its first M6) Run
  sends `M491` first, waits for `Done ATC`, compares TLO (`|T:` field 2) and shows
  "Tn measured: …" (`MeasuredLine`). With a different first tool the change measures it; with the
  laser routine first, the first M6 does.
- **During the job:** `ToolChangePopup` (state Tool; Continue = `M490.2`), M600 pause → `resume`,
  Mesh chip → `MeshSheet` (`M375.1`), mesh prompt on connect (a non-empty grid while Idle: Clear =
  `M370` or Keep), `M370` at job end.

## 12. Probing

`vm.probe` (`probe/ProbeController.kt`), model `probe/ProbeModel.kt`, UI `ui/ProbeWizard.kt` +
`ui/ProbeArt.kt`.

### Setup (`ProbeSetup`)
Fields: `kind` (Outside / Inside corner, Hole, Block, Top only, Edge), `corner`, `axisX/Y/Z`, `tool`
(3D probe, rod, laser — laser forces Top only), `x`/`y` (start offset, or search distance), `depth`
(side depth), `tip` (2.0), `edge` (side: axis + the direction it moves in), `edgeFromHere`,
`edgeMulti`, `edgeCount` (2–8), `edgeLength`, `alongSign`. Derived: `doX/doY/doZ`, `fromHere` (edge started beside the part), `multi`,
`depthFromZero` (Z off but touching sides: the work Z0 stands in for the top), `startProblem`,
`travelCheck` (edge touches), `makeraCommand()` (`M480.n` for full-axis corners and block, hole).
All fields are saved; **axes are turned back on and nothing but the probe is "picked" each time the
wizard opens**; calibration is required again each time.

### Sequences (`ProbeSequences`, all machine coordinates from the start position)
- Feeds: fast 100, slow 50, retract 1, second search 3, Z search 108, plunge 300 mm/min.
- `top()`: `G38.2 Z-108 F100`, up 1, `G38.2 Z-3 F50`, (Set mode: `G10 L20 P0 Z0`), back to start Z.
- `side(axis, dir, search)`: fast touch, back 1, slow touch, back 1; returns the ball centre.
- `plunge()`: `G53 G1 Z<top − depth> F300` (top = measured, else work Z0).
- Outside corner: top; out past each side, plunge, touch in, up, back; ends over the corner.
- Inside corner: top; into the pocket diagonally, plunge once, out to each wall; ends over the corner.
- Hole: starts inside at depth, no Z; per axis touch −, then + (searching 2×), centre = mean, width =
  b − a + tip.
- Block: top; per axis out −x, plunge, touch, up, over to +x, plunge, touch, up;
  centre = mean, width = b − a − tip.
- Edge: top first (out, plunge, touch in, up; multi-point goes back out and up between touches) or
  **Start from here** (no Z; straight in, back to the start line). Multi-point is measure only;
  `EdgeFit` = least squares, angle, per 100 mm, straightness, a plain-words shape.
- Makera's own routine (`M480.n`) is used only for Set work zero with a full axis set on corners /
  hole / block; everything else runs the pendant's sequences through `LinkIo` (send waits for ok,
  probe waits for `[PRB:…:1]`).

### Controller
- Load the probe = `M6 T9999` (all probe types in the wizard, laser included); calibrate = `M491`;
  progress followed from echoed lines (`G38.6 … P1` → calibrating, `[PRB:` → setter Z and XY,
  `M492.3` → checking, `Done ATC` → done). Probe length checked against the learned one (±0.5 mm).
- The calibration survives a **Stalled** link (same socket, nothing missed); any other state but
  Connected (Lost, Disconnected, Connecting: a reconnect can be to another Z1) clears it, and the
  load / calibration in progress with it.
- `start()`: needs Connected + Idle and no `startProblem`; captures offsets, disables jogging, runs,
  then (own sequences, Set mode) writes X/Y with `G10L20P0` from a fresh Idle status. Z0 is written
  mid-run at the top touch. A miss forces recalibration. Stop = halt (needs Unlock after).
- Results are reported in the old zero's work coordinates; Undo restores X/Y only (Z0 belongs to the
  tool that set it); Measure-only results can be set as zero afterwards; Save as anchor.

### Wizard steps
1. Probe and operation (progressive reveal; Next names what's missing). Changing the operation unpicks
   side / start / touches / way.
2. Check the probe (in the spindle? calibrated? length matches?).
3. Move the probe into place (readout, steps, dial or pad, map button, per-kind hint).
4. Settings (distances are from where the probe is parked; travel check; Set work zero / Measure only).
5. Probing → result (step list with `ProbeRunArt`, Stop; result, undo, set, save as anchor, probe again).

## 13. Bed map and anchors

- **Bed map** (`map/BedMap.kt`, `ui/MapScreen.kt`): the soft-limit X/Y box (else the Z1's), a 5/9/17 grid
  (names like "Grid C3"), anchors with X and Y, X0 Y0, the tool setter (drawn, not a target). Marks
  within 0.01 mm merge. Move here = `G90`, `G53 G0 Z-2` (Safe Z, on every time it opens), `G53 G0 X Y`;
  progress polled every 60 ms; Stop = halt. Reached from the main screen and the probe wizard's step 3.
- **Anchors** (`run/Anchors.kt`, `ui/AnchorsScreen.kt`): named machine-coordinate points (X, Y, Z each
  optional; Z is the G54 Z offset from `$#`). Stored as JSON in `anchors.<machine name>` (memory only
  if the name is unknown). Set by probing a corner or edge (reads `$#`), from the spindle, or typed;
  Re-probe compares. Run's Custom anchor sends `G10L2P0X..Y..[Z..]`.

## 14. Updates (`update/*`, `ui/UpdateUi.kt`)

Checks GitHub's latest release at start (6 h throttle, can be turned off; Settings › App › Check now).
Android downloads the APK, verifies size + SHA-256 (GitHub `digest`), package, versionCode and signing
certificate, installs via `PackageInstaller`. iOS only opens the release page. Installs are blocked
while a job runs or the machine isn't Idle/Alarm.

## 15. Android vs iOS

| | Android | iOS |
|---|---|---|
| Prefs / hotkey file | SharedPreferences / `filesDir`, non-atomic | NSUserDefaults / `Documents`, atomic |
| Clock | `elapsedRealtime` | `systemUptime` |
| Hardware keys, volume jog | yes | not wired |
| Discovery | multicast lock | Local Network permission |
| Haptics | Vibrator primitives → amplitude → predefined | Taptic impacts |
| File picker | `OpenDocument` (no Cancel button) | document picker (copy) |
| Hotkey export/import | system pickers | stub ("not available yet") |
| Updates | download + install | open the release page |
| Share-in | `ShareActivity` | – |
| Test hooks | debug-build intent extras (`host`, `port`, `name`, `testclicks`, `updateurl`, …) | `-testpad` launch argument |
| Orientation | portrait; free on ≥ 600 dp | iPhone portrait, iPad all |

## 16. Simulator and Python tools

`python/z1sim.py` (+ `z1sim_probe.py` mixin, `z1proto.py` framing) speaks the same protocol on TCP
2222: status lines with the same fields, `diagnose` (light, vacuum, blower), jobs from `--sd`
(`play`, `|P:`, 0xB7, M600 pause/resume, real manual tool changes waiting for `M490.2` —
`--tool-ok S` continues by itself), a made-up part for probing (G38.x, M480.n, M491, M493.1 with
per-tool lengths, M495), the Wi-Fi board's file commands and transfers, soft limits after `$H`,
`M211`, `$#`, assist modes, mesh (`M370`, `M375.1`, `--boot-mesh`), heat model (`--heat`).
Options: `--name`, `--model z1|air`, `--port`, `--speed`, `--tool-ok`, `--sd`, `--latency-ms`,
`--no-broadcast`, `--no-m211`, `--m211-one-line`, `--spindle-max`, `--spindle-temp`.
Test hooks sent as lines: `simfreeze <s>` (the sender's own link goes silent), `simfreezeall <s>`
and `simdropall` (every *other* client goes silent / has its socket closed: send them from
`z1client.py` to stall or drop the pendant without touching the phone), `simxfer drop <seq>`,
`simdriverfault`, `simprobe dead|ok|len|skew|lean|bow`.
Like the firmware's `Kernel::get_state()`, the state is Idle only with the queue empty **and the
spindle off**: with the spindle on it reads Run, moving or not (added 2026-12-04).

**Differences from the real Z1:** `buffer` keeps only the last line (see §19); `M670` isn't
implemented; 0x71 is sent every 5 s; async messages go to only one client; constant-speed motion with
no acceleration and fresh positions every status; starts with T1, not homed.

Tools: `z1client.py` (discover, read-only probe, second-client test, send a line, tiny jog — moves
need `--motion`), `z1upload.py` (upload / download / discover / subnet scan; tested by
`test_z1upload.py` against the sim), `fsprobe.py`, `job_queries.py`, `make_status_test.py`,
`sim_hot_demo.py`.

## 17. Tests (`android/shared/src/androidUnitTest/kotlin/com/z1pendant/`)

Run `./gradlew :shared:testDebugUnitTest` from `android/` (about 200 tests). Sim-backed tests start
`python/z1sim.py` on their own port in `@Before` and skip (`assumeTrue`) without Python; each has its
own private `FakePlatform`. Gradle runs test classes one after another (ports are reused).

| Kind | Classes |
|---|---|
| Pure | RunModelTest, LaserCheckTest, AnchorsTest, ProbeTest, MapTest, JogEngineTest, JogPadHoldTest, JobTest, JobTimeTest, TempTraceTest, SpindleTest, SoftLimitsTest, FilesParseTest, FmtTest, HotkeyJsonTest, BlowerToggleTest, MakeraFrameTest, MachineNameTest, SerialTest, UpdateTest, AndroidHapticsTest |
| Sim | MakeraLinkSimTest, SoftLimitsSimTest, FilesSimTest, JobSimTest, JobProgressSimTest, TempSimTest, MeasureToolSimTest, MeshPromptSimTest, SuspendResumeSimTest, ProbeSimTest, AnchorsSimTest, MapSimTest |
| Live (opt-in) | LiveFilesTest, LiveDownloadTest (`Z1_LIVE_HOST`…), UpdateTest live (`LIVE_GITHUB=1`) |

## 18. Build and release

- Modules: `:app` (Android shell) and `:shared` (KMP: Android + iosArm64 + iosSimulatorArm64, static
  framework `Shared`). AGP 8.13, Kotlin 2.2, Compose MP 1.9; SDK 35 / min 31; JVM 21 → bytecode 17.
- Version: `android/gradle.properties` `pendantVersionName` / `pendantVersionCode`, also in
  `ios/iosApp/Info.plist` (CI overwrites it from the tag). `BuildInfo.VERSION` is generated for the
  update check.
- Release APK: `./gradlew :app:assembleRelease` (R8), signed with the maintainer's debug keystore.
  **Every release must use the same key** or phones and the in-app updater refuse it.
- Release: commit, tag `vX.Y.Z`, publish a GitHub release with `z1-pendant-<ver>.apk`. Publishing
  triggers `.github/workflows/ios-ipa.yml`, which builds the unsigned `.ipa` on a Mac runner and
  attaches it (`gh workflow run ios-ipa.yml -f tag=vX.Y.Z` to redo it).
- iOS dev builds: `ios/build_and_install.sh <TEAM_ID>` (free Apple ID: reinstall every 7 days).

## 19. Known issues (found while mapping, 2026-12-02; not fixed yet)

1. **Sim can't run a leveling start:** `buffer` keeps only the last line and `play` runs it as an M495,
   so the four buffered leveling lines end as `M670 Z…` and the precheck silently does nothing in the
   sim. No test covers a leveling/scan start.
2. **"Confirm Laser Probe" doesn't carry on:** a WRONG verdict clears `afterLaser`, so
   `laserRemember()` marks the laser OK but the user has to tap Start (or Scan) again.
3. **With leveling, `P1` goes to the leveling grid's inset corner**, not the toolpath corner (Studio's
   single M495 goes to the toolpath corner).
4. `readConfig` only completes on "is set to <number>": a missing key waits the full 4 s
   (`zprobe.max_z` on the sim), and two reads of the same key at once overwrite each other's wait.
5. `readMesh` ends at any `ok`, and the measure/scan steps treat any `Done ATC` as their own.
6. `runMakera` indexes `after[0]` without checking: no status after a Makera run would throw instead
   of reporting (unlikely).
7. A late 0x84 `ok` after an `fsCommand` timeout could be taken as a G-code ack (FIFO matching).
8. Downloads stop at 8 MB, uploads allow 64 MB: a playing file over 8 MB gets no tool list or estimate.
9. Landscape never consumes `jobStarted`; rotating to portrait mid-job pops the details open.
10. Small UI inconsistencies: the jog pad's centre says "mm" for A; the feed bar is 10–200 % but
    hotkeys go to 300 %; `Icons.kt` lists "Cyclone" twice; the Sequence editor can only move steps up.
11. Stale text: the `ProbeWizard` kdoc's step order; `shared/build.gradle.kts` and DEVELOPMENT.md say
    the Xcode project isn't in the repo (it is); DEVELOPMENT.md lists the assist `|S:` fields 1-based.

## 20. Rules for changing the code

- New full-screen page → add it to `vm.onMainScreen` in `App.kt`.
- Long-lived `pointerInput` / `LaunchedEffect` loops read changing values via `rememberUpdatedState`.
- New VM state read by the `init` collectors → declare it above `init`.
- Machine commands go through `link.dialect` (or `RunCommands` / `ProbeSequences`), absolute
  coordinates only; never leave `G91` or a modal state behind.
- A line that isn't G/M/$ is acked on send: wait for its reply on `link.messages`.
- Don't make the drawer open itself for Run/Home, and don't judge "the machine started / finished what
  we sent" from the next status. With Wi-Fi latency one or two replies are already on their way when
  a line goes out, and they show the machine from before it: the pendant's own quick jog taps looked
  like someone else's motion (user videos 2026-12-04/08). See DEVELOPMENT.md "Controls drawer".
- G-code numbers use `Fmt.scaledPlain`, display numbers `Fmt.fixed`.
- Hotkey file changes keep old files loading (add a migration in `migrate`, keep `HotkeyJson`
  backwards compatible, cover it in `HotkeyJsonTest`).
- New features start as a mockup in `mockups/`, reviewed before code.
- Update this file and `docs/DEVELOPMENT.md` in the same change.
