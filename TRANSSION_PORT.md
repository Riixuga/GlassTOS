# Glass Layer Transsion: port notes

Package / applicationId: `com.miko.glasslayer.transsion`. Hook entry point: `...xposed.ModuleMain` (libxposed API 101+, scope: SystemUI).

The module degrades gracefully: when a hook target does not exist on the device, that installer reports
"no hooks matched" and stays inactive instead of crashing. Open the app, go to Status, request a hook report
and check which mods have hooks > 0.

## Status against TranSystemUI.apk (class and method names checked in dex, behaviour not yet tested on device)

| Status | Mods |
| --- | --- |
| Targets found | BackGesture, BouncerScrim, ChargingRipple, DialogGlass, QsOpenMotion, SliderGlass, UnlockRipple, DisplayRootTracker, DozeTracker, TouchTracker |
| Partly found, needs replacement hooks | QsTileGlass, NotificationGlass, VolumeGlass, VolumePanelGlass, PowerMenuGlass, BouncerGlass, LockscreenClockGlass, LockscreenShortcutGlass, MediaGlass, SwitchGlass, ButtonGlass, ShadeGlass |
| Compose target missing, XOS uses View path | BrightnessGlass, QsFooterGlass, StatusBarChipGlass, TransitionGlass |

## Done in this fork

- The module now also loads in the launcher process (`LauncherModule`, packages in `META-INF/xposed/scope.list`).
  The real package names, read from the shipped APKs, are `com.transsion.launcher3` (XOS Launcher 17.3.0.505),
  `com.transsion.livewallpaper.page` (Wallpapers 1.0.16.344) and `com.transsion.livewallpaper.custompictorial`
  (Custom Pictorial 1.0.16.160). The earlier guesses (`com.transsion.hilauncher`, `com.transsion.wallpaper`, ...)
  matched nothing, so the launcher looked unhooked. Those processes get the class-agnostic installers
  (`ViewGlassUnderlay`, `ButtonGlass`, `SliderGlass`, `SwitchGlass`) and keep live backdrop capture enabled, unlike
  Settings where it is switched off.
- The lockscreen clock is **not** in the wallpaper APKs: the live-wallpaper packages only ship the wallpaper
  catalogue. The clock is `com.transsion.keyguard.clock.ui.KeyguardClockView` (a `RelativeLayout`) inside
  `com.android.systemui` (classes3.dex), created by a `(Context, ClockInfo) -> KeyguardClockView` factory.
  `LockscreenClockGlass` now watches that view from its constructor, so the existing wallpaper-mask glass runs on it.
- `LauncherGlass` (launcher process) draws the two surfaces the user asked for:
  - Dock / dockbar: `com.android.launcher3.TrHotseatBackgroundHelper.drawRoundRect(Canvas, float, int, boolean)`
    paints the pill with `fillPaint` + `borderPaint` instead of a background drawable. The hook clears both colours
    for the duration of the call and draws `ComposeLiquidGlass.drawView` over the helper's own `rectF`, with the
    radius from `getThirdRadius()` clamped to half the short side.
  - Folder: `com.android.launcher3.folder.Folder` overrides `getBackground()` to return its `mBackground`
    `GradientDrawable`, so the open folder panel is attached to `ViewGlassUnderlay` on `onAttachedToWindow` and gets
    the same treatment as a SystemUI card (stock alpha reduced, glass drawn underneath, radius from the drawable).
- `SurfaceProbe` logs the launcher/wallpaper view class names that look like glass surfaces (dock, folder, blur,
  wallpaper, clock, ...) once each. It draws nothing; it exists so the launcher and wallpaper hooks can be pointed
  at the real XOS classes after one run (filter the LSPosed log for `SurfaceProbe`).
- NotificationGlass hooks `TrNotificationBackgroundView.onDraw` as well as the AOSP base class. The XOS subclass
  overrides `onDraw`, so hooking only the base class misses it. A per-thread guard prevents double drawing when the
  override calls super.
- Notification corners: XOS leaves `mCornerRadii` at zero, so the radius is resolved from the background drawable,
  then the row, then the platform `notification_corner_radius` (28dp fallback). Clipped rows keep square edges,
  and a row only keeps a square bottom when the next row in the same container starts where it ends, because XOS
  leaves `mBottomIsRounded` false and trusting it squared the bottom of every card. Clipped rows keep the full card
  shape and are cut by the canvas clip instead of losing their corners, which is what squared the cards behind a stack.
- Notification tint in the shader only replaces the background colour layer. Rows without one keep their stock
  tint through the background alpha; tinting them in the shader too is what made the shade look grey.
- Notification tint is passed into the glass shader instead of being painted as an opaque path on top, which used to
  wash the blur out on light (system) notification surfaces.
- The QS "open animation" mod (QsOpenMotion) was removed, along with its setting, so opening the shade is instant.

## Diagnostics

NotificationGlass logs each distinct event once (hook reached, or the exact reason glass is skipped). Check the hook
report in the app or the LSPosed log, filter "NotificationGlass".

## `1.3.0-transsion.9`

- Dock, root cause found in the launcher dex: `SmoothRoundWidgetLayout` (the `mHotseatBgOverlay` instance) fills its
  own canvas with `getContext().getColor(mDefaultBgColor)` at the start of `dispatchDraw`, then draws its children and
  restores. That fill is what covered the glass, even after the overlay background was hidden by `tintInGlass`. The
  overlay's `dispatchDraw` is now replaced with `ViewGroup.dispatchDraw` (reflection, same instance) while glass is
  available, so the icons still draw and only the stock fill disappears. The stock background is still hidden through
  `ViewGlassUnderlay`. Log: `dock: stock fill skipped on the overlay`.
- Folder: glass is now attached to `Folder.mBackground` (the `FolderPagedView` panel) as well as to `Folder` itself.
- Notification rows in the shade were skipped by their own surface flag: the report shows
  `enabled=false` for `notifications` and `lockscreen_notifications` while heads-up works, i.e. the module is being told
  those two pages are off. The skip line now prints every input (`module`, `notifications`, `headsUp`, `keyguard`,
  `onKeyguard`) so a single log settles it.

## `1.3.0-transsion.10`

Hook positions taken from the launcher-glass module that was hand-written for this ROM (`com.riixuga.launcherglass`,
`1.0`), read back from its dex:

- Dock: the visible pill is `TrHotseat.mHotseatBgOverlay`, a `SmoothRoundWidgetLayout` added under the hotseat. Its
  `draw` only clips and then delegates, and its `dispatchDraw` fills the whole canvas with
  `context.getColor(mDefaultBgColor)` — that fill is what covered the glass. `LauncherGlass` now hooks
  `SmoothRoundWidgetLayout.draw`, and for a view whose parent chain contains `Hotseat` it draws the glass from the
  overlay's own canvas and returns without the stock frame, so no per-frame reflection into `dispatchDraw` is needed
  anymore. Radius comes from `mCornerRadius`, clamped to half the short side. Log: `dock: glass drawn on the hotseat overlay`.
- Dock fallback (`TrHotseatBackgroundHelper.drawRoundRect`) is still hooked for builds without the overlay, and its
  two Paints are cleared while the hotseat owns an overlay so the pill is not painted twice. The hotseat `onDraw`
  hook now only records `mIsSuportBackground` / `mIsSmoothRoundBGSupport` / `mHotseatBgOverlay` for diagnostics.
- Folder icon: `FolderIcon.drawBackground(Canvas)` (inherited by `TrFolderIcon`) is the method that paints the tile's
  preview background. The glass is drawn there over the bounds the preview background reports through `getBounds`,
  and the stock shape is skipped for that frame. `TrFolderIcon.isUnionEnable()` now returns `false` so XOS's own
  union effect does not paint behind the glass. Log: `folder: glass drawn on the folder tile`.
- `TrUnionGaussianBlurHelper.disableCrossWindowBlur(View)` and `disableUnionBlur(View)` are called once per replaced
  view; without that the launcher's own cross-window blur sits behind the glass and reads as a grey panel.
- The open folder panel (`Folder` / `Folder.mBackground`) keeps the underlay attachment from `.9`.

## `1.3.0-transsion.11`

- Folder icon: both the AOSP `FolderIcon` and the XOS `TrFolderIcon` are hooked now (the previous build only hooked the first class that existed, which was the base class, so an overridden `drawBackground` in `TrFolderIcon` never ran). Stock blur helper calls are each wrapped so a missing method cannot abort the others.
- Dock: `underHotseat` now matches the ROM's own check (direct parent class name, walking its superclass chain for `Hotseat`) before falling back to the parent chain, and logs the overlay's parent when it is not a hotseat so a missing dock can be traced.
- System notifications (flashlight/timer/recorder) and stacked rows no longer keep their stock fill: `NotificationGlass`
  hides the whole background when there is no colour layer to clear (it used to be faded to the tint level, which read
  as a black card), and the tint now always goes into the glass shader.
- The media player's stock black background is swapped for a transparent stand-in while the glass draws (`MediaGlass`),
  instead of being kept at 30% under the glass. The stock drawable comes back when the media page is off.
- `NotificationUnionBlur` sets the XOS row union blur radius (the same `TranUnionRenderEffectProxy` the clock uses) to
  0 while the notification glass is on, so the stock blur behind a collapsed stack is gone and comes back when the page
  is off. Only the radius calls are hooked, the shade panel blur is untouched.
- (still pending device log) lockscreen media remains stock; notification centre / QS blur reduction and dimming remain
  via ShadeGlass defaults.

## `1.3.0-transsion.12`

Launcher dock and folder tiles are now replaced by glass **shapes** (`xposed/launcher/LauncherShapes.kt`) and the
stock surfaces are switched off by the hooks in `LauncherGlass.kt`.

- Bug fixed: the old `LauncherGlass.drawGlass` passed `FloatArray(4)` as radii to `ComposeLiquidGlass.drawView`, which
  builds `Path.addRoundRect(..., radii, ...)` and needs 8 values. It threw on every call, `Guard` swallowed it, and the
  dock/folder only ever showed the dark fallback. Shapes now pass `FloatArray(8)`.
- `ComposeLiquidGlass.drawView` takes an optional `shape: Path?` (local to `left/top`) so a folder tile can be clipped to
  the IconShape outline instead of a rounded rect. The shader still measures refraction against the rounded box.
- A shape = body (liquid glass, dark translucent fallback while no backdrop frame exists) + `GlassSheet` edge pass
  (outer shadow, bevel, specular sheen, glint toward the light, far-side depth), drawn over the icons.
- Dock hooks: `TrHotseatBackgroundHelper.drawRoundRect` (record geometry, body if no overlay, skip stock paints),
  `SmoothRoundWidgetLayout.draw` (hotseat child only: body on the overlay, stock blur off, stock draw skipped),
  `TrHotseat.onDraw` (after: fallback body, serial check), `TrHotseat.dispatchDraw` (after: edge pass).
- Folder hooks: `TrFolderIcon`/`FolderIcon.drawBackground` (body on tile bounds + clip path, stock skipped),
  `TrFolderIcon.isUnionEnable` -> false, `dispatchDraw` (after: edge pass).
- Hooks are looked up with `declaredIn`, which stops at framework classes, so a missing override can no longer become a
  hook on `View.draw` / `ViewGroup.dispatchDraw`.
- Stock is only skipped while the body pass succeeded; if its guard trips the stock dock/folder is drawn again.
- Switches: `LauncherShapes.stock` (true keeps stock underneath, for comparing), `dockCornerDp`, `folderCornerDp`
  (0 = radius reported by the launcher). Module off or live glass off hands the stock surfaces back.
- Not verified on a device. Open question: whether the launcher process may capture the screen at all and whether that
  capture includes the launcher's own window (the glass would then sample itself). Filter the LSPosed log for
  `LauncherGlass` and `BackdropCapture`.

## `1.3.0-transsion.13`

Lockscreen clock blur now follows Glass Layer instead of the XOS constants.

- Where the stock blur really lives: `TimeTextView.initRenderEffect()` in TranSystemUI (classes3.dex) creates a
  `TranUnionRenderEffectProxy`, calls `setApiMode(1)` and then `enableBackdropBlur()` + `enableLocalBlurRadius(240f)`
  in the `EDIT` environment or `enableCrossWindowBlur()` + `enableGlobalBlurRadius(80f)` otherwise (0x43700000 = 240.0,
  0x42A00000 = 80.0). `setBlurRadius` on the blur helpers (keyboard, installer) never reaches this view, so the earlier
  guess could not work for the clock.
- New `ClockUnionBlur` hooks `enableGlobalBlurRadius(F)` / `enableLocalBlurRadius(F)` on the proxy and passes the
  "Lockscreen clock" surface blur radius (`GlassConfig.surface(PrefKeys.LOCKSCREEN_CLOCK)`) instead of 80f/240f. The
  clock proxy is recognised by the `TimeTextView` frame on the stack, because its package is not stable enough to hook a
  class name. Blend colours are left untouched: the clock text is drawn with them.
- Radius changes apply live: `LockscreenClockGlass.refresh()` re-sets the radius on still-live clock proxies, and puts
  the recorded XOS values back when the clock page is switched off. Log (once each):
  `ClockUnionBlur: clock cross-window blur radius 80.0 -> ..` / `clock backdrop blur radius 240.0 -> ..`.
- When the clock glass is on, each radius call also asks `LockscreenClockGlass` to redraw its tracked views. The XOS
  effect landed on the same clock view, and the forced apply (clearing `applied` first) puts the Glass Layer shader
  back on top, so the clock is drawn with our glass rather than only with a matching-radius XOS blur.
- The stock XOS union blur itself is now dropped too: `ClockUnionBlur` also hooks `enableCrossWindowBlur` /
  `enableBackdropBlur` on clock proxies and skips them while the clock glass is active, so the clock is not blurred
  twice. If our glass fails to build its mask, the XOS blur (and stock radius) is restored for fallback. Recognising
  a proxy as a clock proxy now happens only once per proxy instance instead of taking a stack trace on every call.

## Known conflicts / next work

- Launcher status after `1.3.0-transsion.8` (hooks written from the dex, not yet seen on a device). The dex shows
  `TrHotseat.onDraw` -> `super.onDraw` -> `TrHotseatBackgroundHelper.drawRoundRect(canvas, scale, columns, flag)`
  guarded by `mIsSuportBackground`, so the helper path is real. `mHotseatBgOverlay: SmoothRoundWidgetLayout` is a
  second layer that draws after `onDraw` and can bury the glass, so the hotseat is now hooked too: the overlay is
  attached with `tintInGlass` (stock drawable alpha 0, tint inside the shader) whenever it owns a background, and the
  helper path is skipped for that hotseat to avoid drawing the pill twice. The same `tintInGlass` flag is used for
  folders, whose stock `mBackground` GradientDrawable was covering the glass.
- Log line `LauncherGlass dock: supports=.. smoothRound=.. helper=.. overlay=..` reports which dock path this build
  uses; `dock: glass attached on <class>` confirms the overlay took over. If nothing appears, the module is not loaded
  in `com.transsion.launcher3` yet (scope change needs one reboot).
- Launcher hook targets that are still untouched: `TrNewAZCategoryFolderBlurBackgroundController` (all-apps folder
  blur), `com.transsion.launcher3.gaussian.TrGaussianBlurHelper` (launcher's own gaussian blur),
  `com.android.launcher3.popup.PopupBlurHelper` (long-press popup) and `TrWorkSpace`.

- XOS has its own glass/blur pipeline (`DepthUtil`, `TranBlurController`, `PanelBlurView`, and
  `TrNotificationBackgroundView.setLiquidGlassDrawable`). It can overlap with this module's glass on notifications and panels.
- XOS View targets for the rewrites: `BrightnessSliderView` / `TrBrightnessSliderView` / `ToggleSeekBar` (brightness),
  `ChipBackgroundContainer` / `OngoingPrivacyChip` (status bar chips), `TransitionAnimator` /
  `GhostedViewTransitionAnimatorController` (transitions). The QS footer class still has to be located
  (probably under `com.transsion.systemui.controlcenter`).
- Volume: `TrVolumeDialogImpl`; power menu: `TrGlobalActionsDialogLite`.

## `1.3.0-transsion.14`

- Stacked / grouped notifications: the dark sheet was not a notification background at all, it is XOS's own
  glass and the group header fill. `NotificationChildrenContainer.updateHeaderForExpansion(true)` puts an opaque
  `ColorDrawable` on the group header, and the summary row keeps XOS's `LiquidGlassShadow` (`glassDrawable`).
  The header fill is now hidden for the frame (alpha 0, drawn back when the page is off) and the glass is drawn
  on the header; whenever the stock fill is hidden the draw hook drops `glassDrawable` for that frame, which is
  what removes the dark card behind a stack.
- System notifications (flashlight/timer/recorder): the whole stock fill is hidden now, not only the colour layer.
  Keeping the other layers at `mDrawableAlpha` was what still read as a thick tint under the glass.
- Media player: the stock background swap is repeated on every `TransitionLayout.dispatchDraw`, not only once in
  `bindPlayer`. The artwork loads asynchronously afterwards and sets its scrim background again, which brought the
  black tint back under the glass on the lockscreen. XOS's own player glass (`glassDrawable`, or `mGlassDrawable`)
  is dropped for the frame while the media glass draws, and put back right after.
- Lockscreen media seek bar: a tap reached the bar but a drag did not, because the swipe gesture above the player
  intercepted the move. The bar now asks its parents to stop intercepting while the finger starts on it (its own
  touch listener still runs first), so the progress can be dragged. Log: `MediaGlass: seek bar <class> drag enabled`.
- Not verified on a device yet. If a stack is still dark, check the log for
  `NotificationGlass: XOS glassDrawable hidden while Glass Layer draws` on that row; if the media card is still
  black, check whether the lockscreen player is `MediaControlPanel` (the log line above) or a separate XOS view.

## `1.3.0-transsion.15`

The device log settled the lockscreen issue: `NotificationGlass: skip: ComposeLiquidGlass.drawView returned false
on lockscreen_notifications`. The keyguard and the shade hand the top window over, so a row is drawn before its own
root has a captured frame and `frameFor` returned null. It now falls back to the last accepted frame, so the glass is
drawn from a slightly older wallpaper instead of failing and letting the stock dark glass come back.

- Rows without a colour layer (flashlight/recorder, stacked and expanded rows) get a light 24-alpha wash instead of the
  old black tint level, which read as a thick dark card.
- The group container and child background classes are logged once each for a summary row (`NotificationGlass: group
  container: ...`, `group child N: ...`), and the media panel logs its player/album/background classes once
  (`MediaGlass: panel ...`). Those lines name the XOS views the "Silent" section header, the expanded mute prompt and
  the lockscreen media player actually use, so the next hook can target them instead of guessing.
- Still open (needs those log lines or a decompiled TranSystemUI): the dark "Silent" section header and the
  expanded "Mute ... notifications?" panel, and whether the lockscreen media player is `MediaControlPanel` or a
  separate XOS view.

## `1.3.0-transsion.16`

The .15 log showed the header / prompt hook never installed and that the stock XOS glass could be drawn after
our onDraw, so removing it for a single frame did not keep it off the card.

- Group / expanded header: `NotificationHeaderView` is in `android.widget` on the platform, not `android.view`. The
  hook had never matched, so the opaque fill `NotificationChildrenContainer.updateHeaderForExpansion(true)` puts on the
  header (the dark bar above a stack and the dark expanded prompt) was never hidden. The glass is now drawn there.
- Row tint: only a row that carries a colour layer gets its own colour. On XOS rows without one (flashlight/recorder,
  system notifications) `mNormalColor` is a grey fill, which was passed into the glass at the tint level and read as a
  thick tint. Those rows keep the light 24-alpha wash. Stacked and expanded rows are covered by the same change.
- XOS `glassDrawable` on notification rows is taken out for as long as the notification page is on and put back when
  that page is switched off (it used to be restored at the end of every frame, so a draw that ran after our onDraw drew
  the dark glass back over the glass). Log: `NotificationGlass: XOS glassDrawable hidden while Glass Layer draws`.
- Media player: the same persistent removal for `TransitionLayout.glassDrawable` / `mGlassDrawable` while the media
  page is on, restored when it is off. Log: `MediaGlass: XOS glassDrawable hidden while the media glass draws`.
- Union (GPU) blur: the radius is now also set to 0 for the lockscreen media player proxies (classes matching
  `MediaControlPanel` / `TransitionLayout` / `MediaViewController` / `MediaHierarchyManager` / `com.android.systemui.media.`)
  while the media page is on, not only for notification rows. Log: `NotificationUnionBlur: media union blur radius .. -> 0`.
- Seek bar drag: a global wrapper on every `SeekBar` asks its parents to stop intercepting while the finger starts on
  the bar, so the lockscreen player progress can be dragged even when the media controller class is not matched.
  Log: `SliderGlass: seek bar <class> drag enabled`.

## `1.3.0-transsion.17`

Home-screen icon glass, from XOS's own dormant classes in `classes3.dex` (`com/transsion/launcher3/applib`):

- `IconGlass` / `IconGlassView` / `IconGlassPre` / `IconGlassRun` / `IconGlassOutline` ship in the launcher APK but
  nothing references them, and every public entry point (`schedule`, `IconGlassView.attachSelf`) returns early while
  `ZthGlow.force()` is false. That reads `/data/user/<n>/com.transsion.launcher3/files/zthglow.flag`, which is only
  written by an XOS settings switch (`ZthGlow.bind`, view id `zth_glow_item`) that is not in the shipped build.
  `IconGlass.update(CellLayout)` is the one method without that gate: it rebuilds one rounded `Path` per icon from the
  icon's `TextView.getCompoundDrawables()[1]` bounds (radius `0.175 * width`) into a single `IconGlassView`, and lays
  that view out under the icons. `IconGlassView` extends the obfuscated `bm3` (`TrGaussianWrapper`), so it gets XOS's
  union blur with `setClipToOutline(true)` and `IconGlassOutline` supplying the path.
- New `xposed/launcher/LauncherIcons.kt` drives that path instead of writing the flag file: it hooks
  `CellLayout.onLayout(boolean,int,int,int,int)` (after), attaches its own pre-draw listener per page, calls
  `IconGlass.update(page)` there (which also creates the `IconGlassView` on the first frame) and re-runs only when the
  page is shown. `IconGlassPre` is not used, since only its listener logic was needed and the class is unreachable
  from the module's side.
- Hotseat pages are skipped by class name: the dock already carries the module's own glass shape, and XOS tiles there
  would draw a second glass on top of the pill.
- Switching the page off removes the `IconGlassView` child and the listener again; calling `update` from the module is
  the only thing that creates it, so nothing would clean it up otherwise.
- Settings: a new "Icons" page in the existing Homescreen/Launcher group (`GlassPage.ICONS`, token
  `GlassToggle.LAUNCHER_ICONS` -> pref `launcher_icons`, level `GlassLevel.ICON_TINT` -> `launcher_icons_tint`,
  surface `GlassSurface.ICONS`). The toggle is on by default like the other launcher pages; the tint defaults to 0 and,
  when raised, writes a translucent white wash (`0.35 * level`, the same scale as the dock/folder tint) as the
  `IconGlassView` background, which the outline path clips to the icon tile. Style/blur sliders are not exposed because
  the blur radius is XOS's own (`DockBlurPrefs.folderRadius`, i.e. the stock folder blur percentage).
- Not verified on a device: whether the launcher's union blur applies to a `CellLayout` child added this late, and
  whether the blurred sample includes the icons above the tile. Log: `LauncherIcons icons: hooking CellLayout.onLayout`
  and, from the module's own hooks, whether `LauncherIcons: 1 hooks` shows up in the hook report.

## `1.3.0-transsion.18`

Only the layer that is on screen keeps its glass (`xposed/glass/BlurFocus.kt`). Opening the notification shade on the
home screen was the worst case: the shade covers the launcher, but the launcher kept repainting its dock pill, every
folder tile and every icon tile from the backdrop capture on every display frame.

- `BlurFocus` holds the two inputs. `launcherCovered` is written by the launcher backdrop gate in
  `ComposeLiquidGlass` (`GateVerdict.Cover` / `Reject` -> true, `Accept` -> false), i.e. whenever the notification
  shade, quick settings or the keyguard take the launcher's window focus. `locked` is written by the new
  `KeyguardFocus` from `StatusBarStateControllerImpl.setState(int)`: `1` (`KEYGUARD`, keyguard with the shade closed)
  sets it, `0` (`SHADE`, unlocked) and `2` (`SHADE_LOCKED`, shade pulled down over the lockscreen) clear it, so the
  QS and notification glass on the lockscreen is not suspended with it.
- `LauncherShapes.quiet` = `BlurFocus.launcherCovered`. While it is set, `LauncherGlass` draws nothing at all for the
  dock (helper, overlay, hotseat body and edge) and for folder tiles (body and edge), and `LauncherIcons` skips the
  `IconGlassView` draw. Deliberately not folded into `LauncherShapes.active`: that hands the stock pill back, and the
  stock XOS union blur would then run behind the shade, which is the work this drops. The blur guard keeps its vetoes
  (`blurGuardOn` still follows `active`), so XOS does not switch its own blur back on.
- The at-rest frame loops stop with it: `FolderGlassShape` stops its `Choreographer` loop and `IconTiles.doFrame`
  stops too, so the launcher stops repainting itself behind the shade. With no draw left, `ComposeLiquidGlass` no
  longer keeps the capture alive (its refresh rate already dropped to 1 fps while covered) and `BackdropCapture` goes
  idle.
- Recovery: `ComposeLiquidGlass.watchFocus` runs one `View.hasWindowFocus` per frame (no capture, no drawing) while
  the cover lasts. Once the launcher window holds the focus again it clears the cover, invalidates the tracked views
  and calls `BackdropCapture.captureNow`, which registers the client, restarts both frame loops and redraws the glass.
  A launcher that was detached while covered drops the cover instead, so its next draw decides again.
- SystemUI: while `BlurFocus.locked` is set, `GlassConfig` only allows the lockscreen surfaces (clock, pill,
  shortcuts, lockscreen rows, media, heads-up) plus what is opened from the lockscreen (bouncer, fingerprint, volume,
  volume panel, power menu, dialogs, toasts, status bar chips). `tiles`, `footer`, `brightness`, `shade_background`,
  `notifications` and `transitions` get their glass back when the screen is unlocked.
- Not verified on a device (the module was not built here: no Android SDK in this workspace). Check the log for
  `ComposeLiquidGlass: launcher covered=..`, `launcher shown again, glass resumed` and
  `KeyguardFocus: state=.. lockscreen-only=..`; if the dock or the icons lose their glass and it does not come back,
  the missing line says which step failed.

## `1.3.0-transsion.19`

Three fixes on top of `.18`, all launcher-side.

- The pills are gated too. `.18` only closed the dock, the folder tiles and the icon page; the home screen Search
  pill, the AI Suggestions cards and the page indicator kept drawing their live glass behind the shade. `PillBody.draw`
  and `PillEdge.draw` in `LauncherPills` now read `LauncherShapes.quiet` as well, so every `GlassPills.attach`
  surface (search pill, AI suggestions, page indicator, App Library cards) follows the same cover.
- The glass is no longer simply dropped when it stops: its last frame is kept as a still (`xposed/glass/GlassStill.kt`).
  When the cover starts, `ComposeLiquidGlass.cover(true)` captures the launcher's **own window layer** once
  (`ScreenCaptureBridge.captureLayer`, the same `ScreenCapture.captureLayers` path the backdrop uses, but with the
  launcher window as the captured layer instead of the display, so the shade is not in the picture). Every glass view
  then draws its crop of that bitmap in view coordinates while the glass is off: dock helper / overlay / hotseat body,
  folder tile, icon page and pills. `cover(false)` (the launcher holds the focus again, or accepts a new frame)
  clears the still and the bitmap, and the live glass takes over again. So the dock, folders, icons and pills show
  their last glass frame while the shade is open or closing, and switch back to live glass when it is gone.
- `LauncherShapes.quiet` is `BlurFocus.launcherCovered && !GlassStill.pending`. The capture takes a few frames; the
  glass keeps drawing until the still lands (`pending`), so the picture really is the live glass, not a blank frame.
  A capture that fails leaves `pending` false and no still, i.e. the old blank-until-resume behaviour.
- Not verified on a device. Check the log for `GlassStill: N still(s) from a WxH window capture` and
  `GlassStill: still dropped`; `GlassStill: window capture unavailable` or `layer capture failed: ...` means the
  launcher refused the layer capture, and the shapes stay blank until the glass resumes as before.

## `1.3.0-transsion.20`

Lockscreen notifications and their expand pill came back.

- The cover from `.18` suspends the shade page while the keyguard is up (`BlurFocus.allowed` on
  `notifications`), but a notification row on the keyguard belongs to the *lockscreen* page. `NotificationGlass`
  still required `notificationsActive` for every row it drew, so with the cover on, the lockscreen cards - and the
  expand pill on them - were switched off entirely even though the lockscreen page was on.
- Rows now follow the page they are on: `rowActive(pinned, onKeyguard)` picks `headsUpActive`, the new
  `lockscreenNotificationsActive` for keyguard rows, or `notificationsActive` for shade rows. It is used by
  `drawNotificationGlass` (`enabled`), by `pageActive` (so the keyguard rows are not restored back to stock glass),
  by `hookHeaderDraw` (via `rowOf`, so group headers on the lockscreen keep their glass) and by the expand pill
  hook (`NotificationExpandButton.updateColors`).
- `NotificationUnionBlur` keeps XOS's own row blur switched off when either notification page is on
  (`notificationsActive || lockscreenNotificationsActive`), otherwise the stock blur would show again behind the
  lockscreen glass.
- Not verified on a device (no Android SDK here, only a `kotlinc` syntax pass). Check the log for
  `NotificationGlass: onDraw reached on ...` and `KeyguardFocus: state=1 lockscreen-only=true`.

## `1.3.0-transsion.21`

The lockscreen notification pill keeps its glass in an app without Compose.

- `ComposeLiquidGlass.isAvailable` also required a Compose class (`LayoutCoordinates.localToScreen`), so
  `GlassConfig.isActive` stayed false in an app that does not ship Compose - the iOS lock screen's `PillView`.
  `drawView` is a plain View path (`getLocationOnScreen`), so only the backdrop capture is required now; the
  DrawScope entries still bail out through `localToScreen` themselves. The launcher already avoided this property
  for the same reason (`LauncherShapes.active`).
- `IosLockGlass` hooks `PillView.onAttachedToWindow` directly when the class is found, for a `PillView` that
  overrides it without calling `super`, and logs `IosLockGlass: pill glass attached (...)` once.
- Not verified on a device. Check the log for `IOSLock IosLockGlass: N hooks` (a `0` means the `View` hooks
  did not match) and `IosLockGlass: pill glass attached`, then for `ComposeLiquidGlass: ...` draws.

## Build

Push to GitHub and run the "Build APK" workflow (JDK 21, AGP 9.5, compileSdk 37). Add the `KEYSTORE`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` secrets to keep a stable signing key.
