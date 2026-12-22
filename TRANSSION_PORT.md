# Glass Layer Transsion: port notes

Package / applicationId: `com.miko.ghost`. Hook entry point: `...xposed.ModuleMain` (libxposed API 101+, scope: SystemUI).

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

## `1.3.0-transsion.15`: Dynamic Island

New settings tab **Dynamic Island** (same page layout as Dock: switch, option card, slider card, pinned preview) and
`xposed/systemui/DynamicIsland.kt`. It re-applies the changes of a modded `TranSystemUIPlugin.apk` as hooks. The
changes were found by a method level diff of the original and the modded `classes.dex`:

| Plugin method | What the mod changes | Here |
| --- | --- | --- |
| `IslandWindowControllerImpl.getWindowLayoutParams()` | `params.y += (int)(density * 4.7f)` | **Vertical position** slider, -20 to +40 dp, default 4.7 dp |
| `a.a.e0(Z, p7.f, ViewGroup)` | `+ density * 2.0f` on the paths returning the raw cut-out y | same slider, scaled by 2 : 4.7 |
| `attachIslandWindow()` | the landscape check before `addWindow()` is removed | **Show in landscape** (experimental) |
| `DisplayHandler.processActiveInfos`, `d7.b.invokeSuspend`, `m7.m.emit` (kind 1) | branches on the landscape flag / flow Boolean are forced | same option: `d7.a.b` and `d7.b.g` are forced false, `m7.m.emit` kind 1 never sees true |
| `b7.x.s()` | animation durations 600 to 450, 250 to 450, 180 to 230, 120 to 150 | **not ported**: constants inside a long method, no hook boundary |
| `LaunchableView` + injected `com.claude.mod.CoverFade`, `a7.b.d` | cover fade effect on live capsules | **not ported** |

The island lives in a plugin APK with its own class loader, so `HookEnv.findClass` cannot see it. `DynamicIsland`
hooks the `BaseDexClassLoader` constructors and, after every new loader, probes it for
`IslandWindowControllerImpl`. The first loader that has it gets the real hooks. Both switches default to off.

- The slider moves the live window (`WindowManager.updateViewLayout`) without a SystemUI restart. The switch and the
  slider need the island to be attached once; the landscape option takes effect the next time the island attaches or
  the screen status flow emits (rotate once, or restart SystemUI).
- `a.a`, `d7.a`, `d7.b`, `m7.m` are R8 names of the plugin build the mod was made from. They are matched by
  signature, and a build that names them differently only loses the part that needs them (log:
  `DynamicIsland: ... not found in this plugin build`). The position hook uses the unobfuscated controller class.
- Log lines: `DynamicIsland: plugin found in ...`, `window y shifted by ... px`, `landscape allowed (...)`.
- Not run on a device, not compiled here.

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
  `IconGlassView` background, which the outline path clips to the icon tile. XOS only supplies the tile path now: the
  glass inside it is drawn by the module (`ComposeLiquidGlass.drawView` with the `launcher_icons` surface style), so the
  page shows the same glass sliders as a folder tile (blur, refraction, reflection, rim, shadow), stored per surface as
  `launcher_icons_<param>`.
- Not verified on a device: whether the launcher's union blur applies to a `CellLayout` child added this late, and
  whether the blurred sample includes the icons above the tile. Log: `LauncherIcons icons: hooking CellLayout.onLayout`
  and, from the module's own hooks, whether `LauncherIcons: 1 hooks` shows up in the hook report.

## `1.3.0-transsion.18`

Clock widget and AI Suggestions widget, hooked from the launcher dex (`launcher-need-hook`, XOS Launcher 17.3.0.505).
New file `xposed/launcher/LauncherWidgets.kt`; the old name-based Suggestions branch in `LauncherPanels` is removed.

- Where the stock card comes from: both widgets sit in one `SmoothRoundWidgetLayout` (the host's
  `getSmoothRoundWidgetLayout()`).
  - AI Suggestions (`SuggestionLauncherAppWidgetHostView` / `SuggestionWidgetHostViewV2`): `getContentView()` builds the
    layout with `setGaussianEnable(true)`, `setLiquidEffectEnable(true)`, `setTranCanvasEnable(true)`. The look the
    widget has today is XOS's union blur + `widget_suggestion_bg_color` + the liquid rim (`SmoothRoundLiquidDrawable`,
    drawn in `onDrawForeground`).
  - Clock (`SystemLauncherAppWidgetHostView`, providers `AnalogClockWeatherWidgetProvider`,
    `AnalogClockWeatherWidget2Provider`, `DigitalAnalogClockWeatherWidgetProvider`): the layout is the same, but the
    rendered view (`AnalogClockWeatherRender` / `AnalogClock2WeatherRender`, root `clRoot`) calls
    `setBackgroundColor(color_analog_xos_clock_bg)`, an opaque cream fill over the whole card. That fill is the clock
    "background".
- Why the glass is not a background drawable: `SmoothRoundWidgetLayout.dispatchDraw` runs `setBackgroundColor(mDefaultBgColor)`
  on every frame while the gaussian feature is off, and `Companion.onResume` paints `widget_suggestion_bg_color` back, so
  a drawable on the layout is replaced right away. The glass is drawn from a hook on `SmoothRoundWidgetLayout.draw`
  (body before the stock draw, `GlassSheet` edge after it), only for the two layouts the module owns.
- Ownership is decided once per layout from its ancestors: the nearest host must be a Suggestion host, or a System host
  with a clock provider, and the layout must be that host's own `getSmoothRoundWidgetLayout()`. The per-card layouts in
  the Suggestions RecyclerView and the dock overlay are left alone.
- Stock look off, once per layout: `setDefaultBgColor(0)`, `setGaussianEnable(false)` (also clears the union render
  effect), `refreshLiquidEffect(false)`, `TrUnionGaussianBlurHelper.disable*`. `setLiquidEffectEnable`,
  `refreshLiquidEffect` and `setGaussianEnable` are gated to `false` while the glass owns the layout. Switching the page
  off hands back the default fill colour, the gaussian flag, the liquid rim and the cream clock fill.
- Clock: the rendered view is replaced on every refresh, so each new child of the layout is checked on the next draw and
  its solid `ColorDrawable` fill (covering at least 90% of the card, depth <= 2) is taken off. Drawable-resource dials
  (themed clocks) are artwork and stay. The wash on the clock is white (`CLOCK_TINT_SCALE` 0.6), because the hands and
  numerals are black.
- Settings: new page "Clock widget" in the Launcher group (`GlassPage.LAUNCHER_CLOCK`, toggle `launcher_clock`, tint
  `launcher_clock_tint`, default 50, style inherited from the Launcher page). "AI Suggestions" keeps its page and tint;
  its "Content blur" option no longer changes anything (the layout's own blur is what the glass replaces).
- Not verified on a device. Log lines (filter `LauncherWidgets`): `<kind> widget: glass owns <class>`, `stock gaussian,
  liquid rim and fill switched off`, `clock: stock fill #.. removed from <class>`, and one `clock view tree` dump. If the
  clock still shows an opaque layer, the tree dump names the view that carries it.

## `1.3.0-transsion.19`

Shade / notification lag, without changing how anything looks. Three independent parts:

- `LiquidGlassShader`: pixels deeper inside a card than both the refraction band and the rim reach are the plain
  backdrop sample (offset, rim, lift and shade are exactly zero there), so the shader now returns that right after the
  first `shape()` call instead of running four more `shape()` evaluations and three more image samples. About 55-60%
  of a notification card or tile takes that path. The band keeps the full path (one sample fewer: green and alpha used
  to be two identical `image.eval` calls). Checked against a port of the old shader on random shapes and styles: output
  identical.
- `CapturePacing`: "Full" no longer means one backdrop capture per panel refresh. Each capture is a window-manager call,
  a compositor screen capture and a blur, and it invalidates every glass view, so at 90/120 Hz the shade was spending
  its frame budget on capturing a wallpaper that does not move. Full is now capped at 60; Balanced / Saver / Ultra are
  unchanged.
- `BackdropCapture`: idle backoff (SystemUI and other non-launcher clients only, `BackdropClient.allowsIdleBackoff`).
  The full rate is kept for 600 ms after any touch (`TouchTracker`), any glass view moving (`ComposeLiquidGlass.checkMoved`),
  a changed capture area or a new client. After that each capture is checksummed (CRC32 of a read-back copy, never on the
  full-rate path); while the screen behind the glass is identical the previous frame and its blur are re-sent and the
  next capture is delayed 50, 100, then 150 ms. 150 ms stays under the 400 ms a glass view counts as alive, so views keep
  repainting and nothing drops out. Any difference, touch or movement goes straight back to the full rate. If the
  read-back is not possible the backoff switches itself off. The launcher process is excluded on purpose: its gate watches
  consecutive captures to notice the shade covering it.
- Not measured on a device. If something behind the glass looks one step late, lower `MAX_IDLE_MS` or `IDLE_STEP_MS` in
  `BackdropCapture` (or raise `ACTIVE_WINDOW_MS`); setting `allowsIdleBackoff` to `false` in `ComposeLiquidGlass`
  turns the backoff off completely.

## Folder tiles were never detected (`folders=0`)

The report showed `GlassPerf folders=0` although the page had many folders. Cause, read from
`launcher-need-hook` (XOS Launcher 17.3.0.505): nothing in that APK calls `FolderIcon.drawBackground`, the
method the folder glass was hooked on. A home-screen folder tile paints its background as a delegated cell
drawing: `PreviewBackground.delegateDrawing` calls `CellLayout.addDelegatedCellDrawing(this)`, and
`CellLayout.onDraw` then calls `PreviewBackground.drawUnderItem(Canvas)` -> (XOS)
`TrFolderPreviewBackground.drawUnderItem`, which translates the canvas and draws the stock tile.

- `LauncherGlass` now hooks `drawUnderItem(Canvas)` on both `PreviewBackground` and `TrFolderPreviewBackground`.
  The owner tile is read from `mInvalidateDelegate` / `mInvalidateView`; while the folder glass is on, the stock
  tile is skipped (only once the tile has resolved its geometry, so a tile with unreadable offsets keeps its
  stock background instead of going empty). Log: `folder: stock preview background skipped`.
- The glass body is now drawn from `FolderIcon` / `TrFolderIcon.dispatchDraw` **before** the stock call (the
  canvas is the tile's own, the space `mPreviewOffsetX/Y` and `mPreviewWidth/Height` are reported in) and the
  edge pass stays after the preview icons. The body serial in the shape state keeps the two hooked classes from
  painting one frame twice. `drawBackground` stays hooked for builds that still call it.
- The tile registers in the folder frame loop again, so at-rest repaints and `GlassPerf folders=` work.
- Not verified on a device. Check the report for `folder: drawUnderItem hooks=2` at install time and then
  `folders=` above 0 in `GlassPerf`.

## Wallpaper group and lockscreen clock shrink

- New **Wallpaper** group (icon `ic_section_wallpaper`) with one page, **Dim** (`GlassPage.WALLPAPER_DIM`, toggle
  `wallpaper_dim`, amount `wallpaper_dim_amount`, default off / 0). `xposed/systemui/WallpaperDim.kt` calls
  `WallpaperManager.setWallpaperDimAmount` (hidden SystemApi, reflection). The value rides on the wallpaper itself, so
  the home screen and the lock screen are dimmed together and every glass surface stays as bright as before. The call
  needs `SET_WALLPAPER_DIM_AMOUNT`, which privileged SystemUI is expected to hold; a refusal is logged once as
  `WallpaperDim: cannot call setWallpaperDimAmount ...` and nothing else changes. Off writes 0 back. Not verified on a
  device.
- `ClockGearSync` no longer replaces the gear the system asks for. The old code forced every
  `KeyguardClockInteractor.switchClockGear` call to the gear named by `key_switch_gear_to_small`, which is what kept
  the clock tall with ioslock installed when notifications were scrolled or the media card opened. Now those calls pass
  through, so XOS's own shrink (notifications, lockscreen media and album art) reaches the SystemUI clock again, and
  ioslock's scroll gear still arrives through the setting, which the observer keeps applying. Not verified on a device;
  filter the log for `ClockGearSync: switchClockGear`.

## Build

Push to GitHub and run the "Build APK" workflow (JDK 21, AGP 9.5, compileSdk 37). Add the `KEYSTORE`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` secrets to keep a stable signing key.

## Dim sliders, dialog dim and stale shade background

Two sliders on the **Glass style** page only (section "Dim"): **Quick tiles dim** (default 20) and **Launcher dim** (default 0).

- Quick tiles dim is a black layer under the tint, carried by `LiquidGlassStyle.dim` and mixed into the shader tint
  in `LiquidGlassShader.update`. `GlassConfig.reload` sets it on the surface styles of `QUICK_TILES_DIM_SURFACES`
  (tiles, footer, brightness, media, notifications, heads-up, lockscreen notifications, volume, volume panel,
  dialogs), so every call site that already passes `surface.style` gets it. The old per-site darkening is gone:
  `TranssionGlassOverlay.tintFor` no longer scales the tile colour, and `NotificationGlass` no longer adds the fixed
  24-alpha black wash or the RGB darkening (`darkenNotificationTint`), so nothing stacks with the new dim.
- Launcher dim: `LauncherGlass` draws the launcher root through a layer and lays black over it with `SRC_ATOP`, so
  icons, folders, dock and widgets darken but the wallpaper does not (the old full-screen black rect dimmed the
  wallpaper too). The Launcher page keeps its separate "shade dim".
- Dialog dim bug: XOS `AnchorDialog.setContentView` sets the window `dimAmount` itself, which darkened the shade glass
  behind a quick tiles dialog. `DialogGlass` now clears `FLAG_DIM_BEHIND` / `dimAmount` in `onStart` (before the window
  is added) while dialog glass is on.
- Stale shade background: read from TranSystemUI, `StaticBlurController.setPanelBlurBackground` ->
  `TranBlurControllerImpl.blur(view, useCache, group, keyguard, callback)` reuses `cacheBitmap` (the screenshot of the
  last open) and swaps in the new blurred screenshot when the coroutine finishes. `ShadeBackdrop` drops that cache and
  forces `useCache` off when the panel blur view is closed or transparent (not for the lockscreen wallpaper blur),
  draws nothing in `PanelBlurView.draw` until `StaticBlurHelper.enableBlur / enableTranssionBlur / disableBlur` hands
  over the new picture (900 ms safety timeout), and resets the glass backdrop frames.
  `ComposeLiquidGlass` now also rejects frames captured before the reset (`minFrameAt`), because a capture already
  in flight used to bring the old frame back, and skips a reset while a dim window holds frames.
  The earlier reset hooks (`expandNotificationsPanel`, `setVisibility` on the shade window) target names that are not
  in this ROM, so they never fired; they stay as extra triggers. New triggers: the XOS panel blur request and the shade
  window blur going from 0 to above 0. Log (filter `ShadeBackdrop`): `panel blur reset on open, cached screenshot dropped`.
- Not compiled or run on a device. If the panel background stays blank after opening, raise nothing: the 900 ms timer
  puts it back; if the old picture still shows, check that `ShadeBackdrop` reports hooks > 0 in the hook report.

## Round buttons, tile tint, stale glass after the shade / a tile dialog

- Lag and dark glass: `ComposeLiquidGlass.isLauncherRoot` only checked that a kept-alive view lived in the root, and the
  XOS tiles / media card / volume slider call `keepAlive` in SystemUI, so the shade window was treated as a launcher
  root. The launcher gate then rejected its frames while the window had no focus (all the time the shade is opening and
  while a tile dialog is up), `launcherCovered` dropped the capture to 1 fps and the backdrop was a frozen frame from
  before the cover (the previous app, or the dimmed dialog). The gate now only runs where `excludeOwnWindows` is set,
  which is the launcher process.
- Tile tint is white (no theme accent). The wide tiles (`TrQSTileView.isBigTile()`, Wi-Fi and mobile data) get no tint.
- The round button inside a wide tile (`TrIconFrame`) and the output switcher of the media card (`getPhoneIcon()`) are
  glass buttons of the Footer buttons page (surface FOOTER, footer tint, active footer tint, `footer` toggle).
- Notification buttons (Reply, Mark as read, the expand button; buttons under `NotificationActionListLayout` /
  `ExpandableNotificationRow` / `NotificationContentView`) are attached to the FOOTER surface in `ButtonGlass`.

## Lockscreen flashlight / camera shortcuts

On XOS these are `com.transsion.keyguard.quickaffordance.TrLaunchableImageView`. The view has no background drawable: it
paints a flat circle with `mCirclePaint` (colour `mCircleColor`, radius `mCircleRadius` around `mCenterX` / `mCenterY`)
in `onDraw`, so the view underlay on the AOSP binder never had anything to replace. `LockscreenShortcutGlass` now hooks
that `onDraw`: glass circle first (surface LOCKSCREEN_SHORTCUTS), then the stock circle with its colour alpha scaled by the
shortcut tint, then the icon. While there is no backdrop frame yet the stock colour is left as it is.

## Shade reset vs dialogs, own dims, Widget page, opened folder

- `ShadeBackdrop` no longer treats a tile dialog as the shade being opened. XOS re-requests the panel blur and the
  shade window blur goes down and up again while a quick tiles dialog is shown and when it closes. Dropping the cached
  screenshot then made XOS take a new one with the shade and its scrim on screen (much darker background after the
  dialog opened) and hiding the blur view showed the wallpaper for a moment after it closed. `SystemUIDialog.onStart` /
  `onStop` are tracked, and none of the open handling runs while a dialog is up or within 1.5 s after one.
- Own dim sliders (default 20): Lockscreen notifications dim (Lockscreen notifications page), Heads-up dim
  (Heads-up page), Lockscreen media dim (Media page). `GlassConfig` takes HEADS_UP and LOCKSCREEN_NOTIFICATIONS out of
  the Quick tiles dim group and adds the surface key LOCKSCREEN_MEDIA (the media style with its own dim). The same
  media player views live in the quick settings and on the lockscreen, so `ViewGlassUnderlay` got `surfaceKeyOf`:
  `MediaGlass.mediaSurfaceKey` picks LOCKSCREEN_MEDIA when the player sits under a NotificationStackScrollLayout /
  Keyguard container.
- Widget page (Launcher tab, `launcher_widgets`, tint `launcher_widgets_tint`) replaces the Clock widget and AI
  Suggestions pages (their enum entries and prefs stay, unused). On: every widget background is glass (clock, calendar,
  Spotify and the other Suggestions cards, any widget host); the stock fill (solid ColorDrawable / GradientDrawable over
  the card) is taken off, wash is black in dark mode and white in light mode. Off: only the backmost panel of the
  Suggestions widget is glass, as before. `LauncherWidgets` owns the layouts: inside a Suggestions host the host's own
  `getSmoothRoundWidgetLayout()` is the backmost panel and every other SmoothRoundWidgetLayout is a card.
- Opened folder: `installFolderPanel` compared the class name with `Folder`, but XOS opens `TrFolder` (subclass of Folder
  through `TrFolderStub`), so it never matched. It now checks `isInstance(Folder)`.

## Round 4: rim, widgets, folder panel, lockscreen media, shortcuts, dialog

- Rim: the glass shader draws the rim, glare and shade itself (the iOS-look tuning in LiquidGlassShader). Folders, pills
  and widgets still ran the old GlassSheet edge pass over their content and scaled `rimWidth` with `rimScale`, so they
  had two rims and a different width than the tiles and the dock. `LauncherShapes.EDGE_PASS = false` turns the pass off
  (folder edge, pill edge, widget edge) and all three use the surface style untouched.
- Widgets: the rendered root of a widget (`clRoot` of the square clock sets `setBackgroundResource(bgImageResId)`, other
  widgets a colour) keeps its fill but is made translucent (`Drawable.alpha` = Widget tint), because that fill is the
  stock black (dark) / white (light). Solid fills deeper in the tree are still removed. Full-cover solid ImageViews are
  dimmed through `imageAlpha`. The glass wash is dropped while a stock fill is kept as the wash. The first 8 widget view
  trees are logged (`LauncherWidgets: widget view tree of ...`).
- Opened folder: `Folder.dispatchDraw` (TrFolder calls it through super) draws a glass panel behind the icon grid:
  the transformed bounds of `mContent` + 14 dp, radius 32 dp, FOLDER surface, so it grows and fades with the open
  animation. The old view-underlay attach stays for a plain `Folder` only.
- Lockscreen media: `DozeTracker.statusBarState` (StatusBarStateControllerImpl.setState). `MediaGlass.mediaSurfaceKey`
  returns LOCKSCREEN_MEDIA while the state is KEYGUARD, for the view-based and the compose media draw.
- Lockscreen flashlight / camera (`TrLaunchableImageView`) now follow the Footer buttons page (FOOTER surface, footer
  toggle, footer tint) instead of the lockscreen shortcuts toggle.
- Dialog: DEFAULT_DIALOG_TINT 60 -> 30 (the dialog panel was a tint of 60 plus the 20 dim, nearly black, next to a tile
  glass at 30, so it looked like a new dim after the open animation). `ShadeBackdrop` drops PanelBlurView.blur
  requests while a dialog is up (and for 0.8 s after), so XOS neither takes a new, darker screenshot nor falls back to
  the wallpaper blur when the dialog closes.

## Round 5 (on top of 8b290ad): freeze and reset in SystemUI

- The root-transition freeze (`frames[previous] = frozen(previousFrames[previous] ...)`) and the `previousFrames`
  maintenance in the Accept branch are launcher gate machinery. In SystemUI they replaced the shade's frame by one up to
  350 ms older at the moment a dialog appeared (the old background reappearing for a few frames). They only use the older
  frame with `excludeOwnWindows` now; SystemUI freezes the current frame.
- `resetBackdrop` keeps a frame that is at most 450 ms old (the capture loop is running because the tiles are kept
  alive, so it is the screen as it is) and only prewarms / wakes the capture. It used to throw it away, which left the glass
  without a backdrop for the first second or two after the shade opened. An older frame is still dropped, then
  `prewarm()` requests the new picture as before.
- The dialog backdrop without the shade window is the `overShade` handling of 8b290ad; it is not duplicated here.

## Tile dialog glass matches the tiles

- A tile dialog (XOS `AnchorDialog`: media output, Wi-Fi, mobile data) drew its card through `ViewGlassUnderlay`,
  which passed a transparent tint to the shader and drew the dialog's dark stock background at 30% over the glass.
  The result was about 56% of the wallpaper brightness, almost the same as the shade background (60%), so the dialog
  blended into the shade. `ViewGlassUnderlay.attach` now takes `tintColor`: the glass shader gets that colour as its
  whole tint and the stock background is set to alpha 0 instead of being drawn over the glass. `DialogGlass` passes
  the white tile tint (`tileTint`, like `TranssionGlassOverlay.tintFor`) for the card, `AnchorBackgroundView` and the
  dialog groups of a tile dialog. `AnchorDialog` subclasses are always treated as tile dialogs (TILES surface, shade
  window left out of the backdrop), even before `ShadeGlass.isDimmingShade()` reports the scrim dim.
- Not compiled or run on a device here. Check the log for `DialogGlass: ... overShade=true` and that the dialog card
  is as bright as the tile it came from.

## Tile dialog backdrop never takes the shade window

- `ComposeLiquidGlass.excludeLayers` kept a glass-bearing window below the chosen root in the capture (`glassBelow`).
  In SystemUI that kept the notification shade window, with its scrim and stock blur, in the backdrop of a tile dialog,
  so the dialog glass was as dark as the shade background. The shade window was only left out when `overShade` was set
  for the chosen root, which missed the frames where the chosen root was not the dialog yet or the flag was not set.
  The shade window (`WindowLayers.NOTIFICATION_SHADE_LAYER`) is now left out for every chosen root: the shade glass
  samples what is behind it, and a window above the shade (a tile dialog, the volume panel) samples the same picture.
- `DialogGlass` treats every `AnchorDialog` subclass as a tile dialog even when the Dialogs page is off, because its
  card glass is drawn by `TranssionGlassOverlay` from the Tiles page. `overShade` is still set for the log.
- Not compiled or run on a device here. Check the log for `ComposeLiquidGlass: dialog backdrop without the shade
  window = true` and that the tile dialog glass matches the tile it came from.

## iOS folder and dialog glass, smooth tile moves

- Screenshots showed three gaps in the iOS tiles layout: the 2x2 connectivity folder and its expanded dialog were drawn
  with flat translucent paint instead of live glass (the tiles behind showed through and their labels doubled under
  the card labels), the dialog appeared and vanished with no transition, and tiles that had not been measured yet in a
  layout pass were skipped by `IosLayout.collect`, so they stayed at their stock position under the iOS grid.
- `IosFolderView` now draws its card with `ComposeLiquidGlass.drawView` (TILES surface, `tileTint`, fallback flat
  body) and keeps it alive while attached; `IosFolderDialog` draws every card with live glass (`tileTint`, or
  `activeTileTint` when the tile is on), uses a stronger scrim (`SCRIM_ALPHA = 150`), fades and rises the cards in
  (260 ms, `PathInterpolator(0.2, 0, 0, 1)`), fades them out on close (180 ms), and only removes the view after the
  close animation. Icons, labels and colors follow the animation progress.
- `IosTiles` slides a tile from its previous cell to the new one (240 ms, ease-out cubic). The slide moves layout
  bounds only and never touches `translationX/Y`, `alpha` or `scale` of the stock views, so the stock open/close
  animation keeps its own motion. It starts only after the new cell stays unchanged for 90 ms (`SETTLE_MS`) and only
  when `stockBusy()` reports no transition on the tile or its containers (alpha/scale/ancestor translation not at
  rest); otherwise the tile is placed at once with no slide. A running slide snaps to its cell when a transition
  starts, and a repeated layout pass for the same cell leaves the slide alone (no restart, no shake). Tiles in a
  container but not in the plan collapse to zero size. `IosLayout` falls back to the last laid-out size when
  `measuredWidth/Height` is still 0.
- Compiled with `./gradlew assembleRelease` on JDK 21 + Android SDK 37 (BUILD SUCCESSFUL). Not run on a device: no
  phone attached and no `/dev/kvm` for an emulator. Check the log for `IosTiles.folder_glass` / `folder_dialog_glass`
  draws and that the folder cards blur the wallpaper, the dialog opens/closes smoothly and tiles do not shake when
  the page is opened or rearranged.

## Lockscreen clock: drop shadow and the date above the clock

- The date ("Sun, Dec 20") was missing with the clock glass on. Cause (read from `KeyguardClockView` / `TimeTextView`
  in the SystemUI dex): the date and the weekday are `TimeTextView`s too (`viewType` 1 and 2, the digits are 0) and
  `TimeTextView.onDraw` draws their text only through the `TranUnionRenderEffectProxy`. `ClockUnionBlur` recognised
  every proxy built under a `TimeTextView` frame as a clock proxy and dropped its cross-window/backdrop blur (radius
  0), which left the date's content layer transparent.
- `ClockUnionBlur` now hooks `TimeTextView.initRenderEffect` to know which view builds a proxy, and treats only
  `viewType == 0` (hour, minute, colon) as the clock. `initRenderEffect` first runs in the constructor, before
  `setViewType`, so a `setViewType` hook (type != 0) drops the stale proxy state and runs `initRenderEffect()` once
  more: the date and weekday keep the stock XOS blur and are drawn as on a stock lockscreen. Log (once):
  `ClockUnionBlur: TimeTextView viewType=.. is the date/weekday, kept the stock XOS blur`. If the stack has no
  `initRenderEffect` frame the old stack check is still used.
- New soft drop shadow under the glass digits. `ClockMasks.build` takes the glyph shapes it already draws (the date is
  clipped out of them) and blurs them a second time, much wider (`SHADOW_BLUR_DP` = 14 dp sigma), into
  `ClockMask.shadow`. `ClockGlassShader` samples it moved down (`SHADOW_OFFSET_DP` = 7 dp), in black at
  `SHADOW_OPACITY` (0.34) times the Shadow slider, and puts it under the glass and under the passed-through date
  pixels. A render effect cannot draw outside the view, so the shadow fades out over the last 1.5 blur radii before
  each view edge instead of being cut by it.
- The Shadow slider (global style, per-surface override) is now on the "Lockscreen clock" page and in its preview;
  0 builds no shadow layer at all. `ClockGlassSettings.shadow` carries it, so a change re-applies the effect without
  a new mask unless the shadow is switched on or off.
- The AGSL source compiles in Skia (checked outside the device) and the changed files parse. Not built with Gradle and
  not run on a device. Check on the lockscreen: the date shows above the digits, the shadow sits under the digits and
  not under the date, and it does not end in a hard line at the bottom of the clock view.

## iOS tiles v6: touch response, aligned swipe, folder members, still icons

- The expanded folder no longer draws the liquid bridges between its cards (the smooth-union `NECK_SHADER` and
  everything that fed it are gone). The cards still grow out of their folder buttons one after the other with the
  same bounce and squash, as solid glass shapes.
- Folder buttons and dialog cards no longer draw the stock icon drawable. The stock glyph is an animated vector; drawn
  by a view other than its own tile it appeared in the folder's top-left corner (or as a bare dot, or not at all) after
  a toggle. `IosTileRef` now paints a private copy of the drawable, white and run to its end state, into a 96 px
  bitmap whenever the tile's state signature changes, and the folder and dialog only draw that bitmap inside their own
  circle. The circle's colour fades between off and on over 200 ms.
- The folder's small cell is filled in order by mobile data, Bluetooth, hotspot, NFC (VPN only takes a free cell), so
  NFC sits next to hotspot. A tile switched off in the iOS editor leaves the folder and its dialog, and the small
  buttons close up. While the editor is open every folder button carries its own small on/off badge (top-right
  corner of the button; `IosTilesEditor.Cell.child`), and hidden members stay in place, dimmed.
- Touch response (`IosTilesPress.kt`): a held tile grows by 7 % (16 % for the small folder buttons) with a small
  overshoot, springs back with a bounce and glows softly while held (radial light under the finger plus a thin brighter
  edge). Used by resized tiles (whole shape, `ResizedTouch`), the folder card and its buttons, and the dialog cards.
  A swipe is never taken by a single tile: resized tiles and the folder no longer ask the panel to stop intercepting,
  so a swipe that starts on them moves the whole control center up or down (the tile gets a cancel and settles back).
  In the expanded dialog a vertical swipe moves all cards together (`IosPress.rubber`, growing resistance) and they
  spring back with a bounce. Round stock tiles keep the stock grow and bounce; their icon frame's touch listener is
  wrapped (`GlowTouch`) only to add the glow, which `TranssionGlassOverlay` paints over the frame's circle.
- Swipe alignment: the stock code offsets every tile it knows by an amount that follows the tile's stock grid
  position, and does not know the folder at all, so tiles of one row drifted apart and the folder stayed behind. A
  pre-draw listener on the control center's window (`IosTiles.alignBlocks`) puts the `translationY` of every block back
  to zero while the panel is settled, so all blocks travel together with the panel. Blocks that are growing into a
  new shape keep their own motion.
- Not run on a device here; the iostiles sources were compiled against android.jar with stubs for the hook layer.
  Check the log line `IosTiles v6` and that a toggled folder button keeps its glyph inside the circle.

## iOS tiles v7: Focus tile, 4x2 blocks, stock glow, tile text

- Folder: pressing the small buttons (mobile data, Bluetooth, hotspot, NFC) expands the dialog instead of toggling; the
  three big buttons still toggle. Stretched to 4x2 in the editor the folder draws all tiles as equal round buttons
  (`IosFolderView.setWide`), each toggling on a tap. The folder and the 2x2 tiles take the corner radius of the media
  card (`IosTiles.cardRadius`, learnt from the overlay's media draw, 28 dp before that).
- The media card can be stretched to 4x2 as well (`place(..., block = true)` measures it to its exact cells; its natural
  size is the first one seen). `IosLayout.plan` puts a block stretched over the whole width on the top rows first.
- The editor stretches a tile live while the handle is dragged (`host.resize` on every shape change); the grow
  animation of `settle()` overshoots a little (`STRETCH`). Folder and media step through 2x2 / 4x2 only
  (`IosTiles.WIDE_SHAPES`), the other tiles through 1x1, 1x2, 2x1, 2x2.
- Dialog close: the folder dialog closes with a plain ease that starts at full speed. The opening overshoot played
  backwards pushed every card away from its button first and made the close start late.
- Long press in the dialog crashed SystemUI: the tile's own `Expandable` is anchored to the hidden, zero-size tile
  view. `IosTileRef.click/longClick` now build an `Expandable` from a visible anchor (the folder), or pass none.
- `IosGlow`: a hook on the panel's `dispatchTouchEvent` only reads the touches; the block under the finger (media
  card, one of the two sliders, an unstretched tile) gets the glow, painted on the overlay of the panel content.
  Stretched tiles, the folder and the dialogs keep painting their own glow with their grow and bounce.
- Stretched tiles: glyphs are tinted white in both states; the ringer tile's circle never turns blue; the plain
  on/off second lines are dropped; tall tiles have the icon circle centred (as big as the one of a wide tile) and
  the text centred at the bottom; the title takes two lines and shrinks until it fits (`TranssionGlassOverlay`).
- Focus: the Do Not Disturb tile reads "Focus" with chevrons. A tap offers `IosFocusDialog` (Do Not Disturb, Personal,
  Work, Sleep); picking one switches the system's do not disturb on (Sleep, Work and Personal use the mode of that
  name when the system has one, otherwise Sleep = alarms only, the others = priority only) and the tile shows the
  name. A tap while it is on switches it off. Not run on a device: check `IosTiles v7` in the log.
