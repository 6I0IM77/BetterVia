# BetterVia (Modified Fork)

This repository is forked from [JiGuroLGC/BetterVia](https://github.com/JiGuroLGC/BetterVia), based on upstream 2.6.0. Original author: JiGuro.

- Version: **2.6.0** (versionCode `20270101`)
- Upstream sync: aligned with upstream 2.6.0 (Via 7.7.0 support, CustomTabs modern floating, new launcher icon, new online preview UI, etc.)
- Requirements: LSPosed / LSPatch, module scope: Via browser

## Changes Compared With Upstream

1. **Liquid Glass Backdrop**
   - Added a "Liquid glass backdrop" switch for toolbar, menu cards, and panels.
   - Adjustable backdrop blur, refraction strength, and highlight strength, rendered in real time from the page/wallpaper behind the glass.
   - Added a "Highlight outline" switch under Modern Floating → Material (on by default): draws a full highlight stroke around the entire liquid-glass contour; turning it off keeps only the directional edge highlight.
   - On light and pure-white pages, an inner dark contrast band is added automatically so the highlight outline stays visible against white backgrounds; dark pages keep the original look.
   - Via's native search bar is left unchanged.

2. **Backdrop Refresh Rate**
   - Added four options: `60 Hz`, `120 Hz`, `144 Hz`, and `Follow screen`.
   - The frequency is shown in each option, with "Follow screen" as the rightmost/default option.

3. **Adaptive Text & Icon Contrast**
   - Text and icons on glass surfaces automatically switch to white on dark backgrounds and dark ink on light backgrounds.
   - Fixed delayed icon tinting when the toolbar is swiped quickly.

4. **Website Icons for Homepage and Bookmarks**
   - Added a "Use website icons" switch under Appearance.
   - Loads real favicons for homepage shortcuts and bookmarks with caching and list refresh.
   - Homepage icons are rendered with a rounded-rectangle mask (16% padding, 27% corner radius).

5. **APK Icons in Downloads**
   - Added a "Show App Icon in Downloads" switch under Basic.
   - Parses downloaded APK files and displays their app icons, with caching and fallback.

6. **Collapse Toolbar to a Ball**
   - Added a "Collapse toolbar to a ball on menu long-press" switch under Basic.
   - Long-pressing the rightmost menu icon animates the toolbar into a liquid-glass ball; tapping opens the standard Via menu; long-pressing the ball expands the toolbar.
   - The ball keeps its original size and renders the live liquid-glass backdrop; its menu icon is a refined left-aligned staggered three-line design (long / short / medium).
   - The ball icon does not adapt to backdrop brightness; it follows system light/dark mode (white in dark mode, soft charcoal at 70% opacity in light mode).

7. **Custom Ball Margins**
   - Added a "Ball margins" submenu under Basic with right and bottom margin sliders (0–120 dp).
   - Includes "Restore default margins" (right 18 dp, bottom 33 dp).

8. **App Icon & Versioning**
   - Redesigned launcher icon (blue/orange folded-ribbon design).
   - Version name is 2.6.0; versionCode is 20270101.

9. **Other Source Changes**
   - Completed `SecurePasswordStorage` implementation (upstream contains a placeholder comment).
   - Added search index entries for new settings.

## Installation

1. Download the APK from Releases and install it.
2. Enable the module in LSPosed / LSPatch and scope it to Via.
3. Restart Via and open Via Settings → Module.

## Build From Source

```bash
./gradlew assembleDebug
```

Requires Android SDK and JDK 11. Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Credits & License

- Upstream: [JiGuroLGC/BetterVia](https://github.com/JiGuroLGC/BetterVia)
- Original author: JiGuro
- Please follow the upstream usage statement and license (`LICENSES/`).
