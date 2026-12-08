<div align="center">
  <img src="design/screens-readme/logo.svg" width="84" height="84" alt="Dailies icon" />
  <h1>Dailies</h1>
  <p><strong>One home for every daily web puzzle you play.</strong><br/>Material 3 Expressive Android app &amp; offline-capable Web PWA — no accounts, no analytics, no ads.</p>
  <p>
    <a href="https://github.com/molamolaguy/Dailies/releases/latest"><strong>Download Latest APK</strong></a> ·
    <a href="https://molamolaguy.github.io/Dailies/"><strong>Open Web App</strong></a> ·
    <a href="RELEASE_NOTES.md">Release Notes</a> ·
    <a href="GUIDE.md">How It Works</a>
  </p>
</div>

<p align="center">
  <img src="design/screens-readme/1-hub.png" width="200" alt="Daily Hub: Today's Progress hero card, Play all, expandable Today's result dropdown on completed cards, and floating navigation dock" />
  <img src="design/screens-readme/2-calendar.png" width="200" alt="My Results: monthly completion calendar with Solved, Failed, and Missed days, Current and Plays streak summaries, and Score stats" />
  <img src="design/screens-readme/3-recap.png" width="200" alt="My Results: weekly recap card, Score History with Solved/Failed/Missed filters and expanded result grid, and View achievements button" />
  <img src="design/screens-readme/4-themes.png" width="200" alt="Settings: 14 Material 3 Expressive preset themes including Brushed Champagne Gold and Star Ruby on pitch-black AMOLED with theme-tinted rims" />
</p>

---

## Highlights

- **Add any daily game by link or title** — Type a title to search **947 built-in daily games** on the full-screen Add / Edit Game page (with Android Predictive Back), or paste / share any URL (including Wordle, Connections, Strands, Nerdle, Globle, Farflung, Nintendoku, Pokedoku, TimeGuessr, Bandle, and LinkedIn games). Dailies scrapes the live and rendered page to fill in the game's title, icon, category, target format / par, concise how-to-play description, daily reset time, and published time zone, while catching duplicate or redirected game links and running biweekly Wi-Fi link checks to adopt moved URLs automatically.
- **Exact time-zone reset clocks & alerts** — Stores each puzzle's reset in the zone the game publishes it in (`local`, `UTC`, fixed `UTC±offset`, or any IANA zone like `America/New_York` or `Europe/Berlin`) and converts it to your phone's local clock across DST changes. Optionally checks weekly for game page updates and suggests schedule fixes if puzzle numbers drift.
- **Play all & ad-free built-in player** — Tap **Play all** to run through every unplayed game in sequence, or switch games from the player's top bar. Includes a built-in blocker (~310,000 ad/tracker domains, 21,900 URL rules, and 47,000 cosmetic rules) with a per-site shield toggle, cookie-banner hiding, dark mode for bright game sites, per-site page zoom, pull-to-refresh, and Wi-Fi asset preloading after reset.
- **Automatic result logging, card summaries & screenshot OCR** — Quietly captures results when you tap a game's **Share** or **Copy** button or when a game reaches its end screen (including delayed finish animations, CSS opacity-revealed stats modals, below-the-fold result buttons, `aria-label` buttons, and two-step share menus), while ignoring live in-game progress counters, Unlimited / Practice rounds, and reopening already-logged games without re-prompting. Completed Daily Hub cards include an expandable **Today's result** dropdown with your score summary, share grid, and one-tap **Copy**, and on-device OCR reads results straight from screenshots for games without a Share button.
- **My Results: calendar, recaps, history & achievements** — Track **Solved**, **Failed**, and **Missed** days separately across a monthly completion calendar per game with **Current** & **Plays** summaries, win rate, average score, play time, and personal bests; swipe through weekly and monthly recaps; search and filter day-grouped **Score History** (`All`, `Solved`, `Failed`, `Missed`); share all of today's solved results in one formatted digest; and open the full-screen **Achievements** page below Score History to track **19 two-tier achievements + 5 secret achievements**.
- **Reset notifications & streak reminders** — Get notified right when a game's new puzzle drops (bundled cleanly when multiple games reset together), plus optional global or per-game streak reminders before reset when a streak is on the line and independent front-toast timers when in-app banners stack.
- **100% local & private** — Everything stays on your device with atomic backups, 60-day **Recent changes** undo, 30-day **Trash**, manual or scheduled weekly `.json` backups, `.csv` history export, and `dailies://add` link / QR code game-list sharing.

---

## Themes, App Icons & Unlockables

Dailies is built with **Material 3 Expressive** typography (`Google Sans Flex`), Dark / Light / Match-phone modes, Android 12+ **Material You** wallpaper colors, pitch-black **AMOLED** surfaces with subtle theme-tinted card hairlines and soft inner controls, **14 preset color themes** (12 built-in palettes — Iris, Ocean, Forest, Sunset, Rose, Teal, Amber, Crimson, Cobalt, Sage, Plum, Slate — plus unlockable **Brushed Champagne Gold** and **Star Ruby**), custom color seeds, and **Daily Random Theme** rotation. Choose from **19 launcher icon options**: an automatic **Theme**-matching follower plus 18 distinct visual icon styles (including customizable 3-color **Custom** icons).

<p align="center">
  <img src="design/icons/app-icon-styles.png" width="820" alt="18 Dailies launcher icon styles: Default, Midnight, 12 color palettes, Mono, Brushed Champagne Gold, Star Ruby, and Custom" />
</p>

---

## Install (Android 7.0+)

1. Open the **[latest release](https://github.com/molamolaguy/Dailies/releases/latest)** on your phone and download `Dailies-<version>.apk`.
2. Open the downloaded APK and allow installation when Android prompts.

Every public release is signed with the same key, so updates install cleanly over your existing copy and keep all games, streaks, history, and settings.
- **In-app & hourly background updates**: Dailies checks GitHub silently in the background whenever opened (and every hour with system notifications when **Settings → About → Check for Updates** is enabled), letting you download and install new releases directly inside the app.
- **Obtainium**: Point [Obtainium](https://obtainium.imranr.dev/) at `https://github.com/molamolaguy/Dailies` for external background update checks.

<details>
<summary>Signing certificate SHA-256</summary>

```text
5F:1C:D5:43:10:F2:A0:B3:10:13:39:7B:C3:2E:34:C2:B4:02:80:10:FF:C3:2E:F9:F9:1F:17:7E:68:B9:1A:BF
```
</details>

---

## Web App (iPhone, iPad & Desktop)

Dailies also runs in any browser as an installable, offline-capable PWA at **[molamolaguy.github.io/Dailies](https://molamolaguy.github.io/Dailies/)**:

- **iPhone / iPad (Safari)**: Tap **Share → Add to Home Screen**, then launch Dailies from your Home Screen for a full-screen standalone app.
- **Desktop & Android browsers**: Use your browser's **Install Dailies** prompt, or bookmark the page.

The web app shares the exact same Daily Hub, **My Results** calendar, stats, recaps, achievements, and themes. Games open in a new tab; when you switch back, Dailies prompts **Finished?** with **Solved / Failed / Missed / Paste**. Move data freely between Android and the web app via **Settings → Data & Backup → Save Backup / Import Backup**. Details in [web/README.md](web/README.md).

---

## Build from Source

Requires **JDK 17+**, **Android SDK (API 37)**, and **Node.js 18+** (for Hub JS unit tests and the Web PWA build).

```bash
# Run Kotlin unit tests, Hub JS tests, Android Lint, and build the debug APK
./gradlew testDebugUnitTest testHubJs lintDebug assembleDebug

# Build and verify the zero-dependency Web PWA in dist-web/
node web/build.mjs && node web/check-build.mjs
```

The debug APK is written to `app/build/outputs/apk/debug/`. Architecture details, release signing, CI workflows, and ad-block list compilation (`tools/build_adblock.py`) are documented in [GUIDE.md](GUIDE.md).

---

## License

Licensed under **GPL-3.0** ([LICENSE](LICENSE)). Bundled ad-block filter lists, fonts, and icon assets retain their respective licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
