# Universal Downloader

Aplicativo Android (Kotlin + Jetpack Compose) para baixar vídeos e extrair áudio (MP3)
a partir de links de várias plataformas. Funciona de verdade: identificação real do link,
download com progresso, junção de vídeo+áudio com FFmpeg e extração de MP3.

> Status: **v1.1.0 (versionCode 14)**: the app updates itself from the
> GitHub releases (signed release APK with a stable key). Everything from
> v1.0.11 is kept. History below.

## v1.1.0 — automatic app updates + stable release signing (2026-12-07)

### How the auto-update works
1. **Check, about once a day.** On app start and from a daily background
   job, the app asks GitHub
   `https://api.github.com/repos/Michaeldcs/universal-downloader/releases/latest`.
   - It is anonymous and free: no token, no cookie, no login, no paid
     service.
   - Checks are limited to one per 24 h (`UpdatePolicy.shouldCheck`). The
     anonymous GitHub API allows 60 requests per hour per IP, far above
     this.
   - It reads `tag_name` and picks the `.apk` asset. Drafts, pre-releases
     and APK links that are not this repo's own release downloads on
     github.com are ignored.
   - Versions are compared as **numbers** (`1.1.0 > 1.0.11`), never as
     text.
2. **Download in the background**, on **Wi-Fi / unmetered networks only**,
   so mobile data is never spent. The APK is large (it bundles yt-dlp,
   Python and FFmpeg), and Android stops a background job after
   10 minutes, so the download **resumes** where it stopped. Before use,
   the file is checked:
   - it is complete;
   - it is the same package (`com.universaldownloader`);
   - its versionCode is higher;
   - on Android 9+, it has the **same signing certificate** as the
     installed app. If not, the user is told why, and that version is not
     retried.
3. **Install with PackageInstaller**, never in the middle of a download:
   - **A download queued or running blocks the install.** So does a quick
     download being prepared. The install restarts the app, which would
     kill the download, so it waits; it is retried when a download finishes
     and whenever the app goes to the background. Even tapping "Instalar"
     waits for the download.
   - **While the app is on screen, it does not install by itself**, because
     installing closes the app. It shows "Atualização pronta — toque para
     instalar" and installs when you leave the app, or at once if you tap.

### What Android allows (plainly)
- **A normal app cannot install an update silently on Android 8–11.** The
  system always shows its own confirmation. The app is built so that this
  is exactly **one confirmation**:
  - shown directly if the app is on screen;
  - otherwise a notification "Atualização pronta — toque para confirmar"
    (Android blocks background apps from opening screens).
- **Android 12+:** the app asks for `USER_ACTION_NOT_REQUIRED`, which
  Android grants to an app **updating itself** after the user has allowed
  "install unknown apps" for it. The update may then install with no
  prompt. Android decides; if it still asks, it is one tap.
- **Once only: "Permitir desta fonte".** The first time, Android requires
  the user to allow this app to install apps (Settings → "Instalar apps
  desconhecidos"). The app shows a notification that opens that screen.
- **After an update the app is closed and not reopened automatically.**
  Open it again to use the new version.
- `REQUEST_INSTALL_PACKAGES` is restricted on Google Play. This app is
  distributed through GitHub, where it is fine.

### New code
- `core/update/UpdateLogic.kt` (pure, unit-tested): version parsing and
  numeric comparison, the release-JSON parser (`MiniJson`, so no new
  dependency; Android's `org.json` cannot run in JVM tests), APK-asset
  selection and URL check, the once-a-day check gate, and the install gate.
- `update/` (Android): `AppUpdater` (check, resumable download, APK
  verification, PackageInstaller session, notifications), `UpdateWorker`
  (CHECK / DOWNLOAD / INSTALL jobs) and `UpdateInstallReceiver` (not
  exported: "Instalar" taps and installer results).
- Hooks: `DownloaderApplication.onCreate` (schedule and check),
  `MainActivity.onStart/onStop` (on screen / off screen) and
  `DownloadWorker` (a download finished, so a waiting install may run).
- Manifest: `REQUEST_INSTALL_PACKAGES` and the receiver. A FileProvider is
  not needed: the APK is streamed into the PackageInstaller session.
- The yt-dlp self-update (`YtDlpEngine.maybeUpdateYtDlp`, daily) is
  **unchanged**. There are no other changes: no feature, screen, icon, app
  name, package name or dependency was touched.

### Release signing (STABLE key): exact setup
Every APK must be signed with the **same** key, or Android refuses to
install it over the previous one, and auto-update cannot work. Until now
CI built **debug** APKs, signed with a throwaway key generated on every
run. From v1.1.0, CI builds a **release** APK signed with your own key.

**1. Create the keystore (once, on your computer; requires a JDK):**
```bash
keytool -genkeypair -v \
  -keystore universal-downloader-release.jks \
  -alias universaldownloader \
  -keyalg RSA -keysize 4096 -validity 36500 \
  -dname "CN=Universal Downloader, O=Michaeldcs, C=BR"
```
It asks for a keystore password (choose a strong one). With current JDKs
the keystore is PKCS12, and the key password is the **same** as the
keystore password (keytool does not ask for it separately). **Keep the `.jks` file and the passwords safe and
backed up.** If they are lost, no future update can install over the
existing app.

**2. Turn the keystore into one base64 line:**
- Linux: `base64 -w 0 universal-downloader-release.jks > keystore.b64`
- macOS: `base64 -i universal-downloader-release.jks -o keystore.b64`
- Windows PowerShell:
  `[Convert]::ToBase64String([IO.File]::ReadAllBytes("universal-downloader-release.jks")) | Set-Content keystore.b64`

**3. Add four repository secrets.** On GitHub: repository → **Settings →
Secrets and variables → Actions → New repository secret**.

| Secret name | Content |
|---|---|
| `UD_KEYSTORE_BASE64` | the whole content of `keystore.b64` (one line) |
| `UD_KEYSTORE_PASSWORD` | the keystore password from step 1 |
| `UD_KEY_ALIAS` | `universaldownloader` (the `-alias` from step 1) |
| `UD_KEY_PASSWORD` | the key password (with a PKCS12 keystore, the same as the keystore password) |

**4. How the workflow uses them** (`.github/workflows/build-apk.yml`, job
`build`):
1. It decodes `UD_KEYSTORE_BASE64` into `$RUNNER_TEMP/release.jks` (outside
   the repository) and sets `UD_KEYSTORE_PATH`.
2. It runs `./gradlew assembleRelease` with the other three secrets as
   environment variables, which `app/build.gradle.kts` reads.
3. It checks the APK with `apksigner verify` and uploads it as the artifact
   **`UniversalDownloader-v1.1.0`** (the name comes from `versionName`).
4. On a pushed tag `v*` (for example `git tag v1.1.0 && git push origin
   v1.1.0`), it also **publishes the GitHub Release** with
   `UniversalDownloader-v1.1.0.apk`. That release is what the app's
   updater reads. The tag must equal `versionName`, or the job fails.
- If a secret is missing, the job **fails with a clear error**. The Gradle
  build never falls back to a debug key for a release APK.
- The `live-tests` job (`testDebugUnitTest`) needs no secrets and is
  unchanged.

**Local release builds:** create `keystore.properties` in the project root
(it is git-ignored, like `*.jks`):
```
storeFile=/path/to/universal-downloader-release.jks
storePassword=...
keyAlias=universaldownloader
keyPassword=...
```

**Once only: uninstall the debug build.** The installed debug APK (v1.0.11
or older) is signed with a different key, so Android will not install the
release APK over it. Uninstall the app once and install
`UniversalDownloader-v1.1.0.apk`. This **erases the download history**
(the list in the app); files already saved to the phone stay where they
are. After that, every newer release installs over it automatically.

**To ship the next update:** raise `versionCode` and `versionName` (for
example 15 / "1.1.1"), push to `main`, then push the tag `v1.1.1`. Phones
on v1.1.0+ pick it up within about a day, on Wi-Fi.

### Verification (honest)
- Ran here (Kotlin 2.0.20 + stubs, no Android SDK): **135 tests, all
  pass**:
  - UpdateLogicTest 9 (new): numeric versions, release JSON and APK
    choice, foreign/draft/pre-release rejection, once-a-day gate, the
    "never during a download" gate, file checks, JSON parser;
  - UpdateWiringTest 5 (new): source checks of version, signing,
    workflow, manifest and hooks;
  - the 121 tests of v1.0.11.
- The **signing block of `app/build.gradle.kts` was run here** in a plain
  Gradle 8.14.3 project, with stand-in `assembleDebug`/`assembleRelease`
  tasks:
  - debug builds without secrets;
  - a release build without secrets fails with the message above;
  - a missing keystore file is reported;
  - environment variables and `keystore.properties` both work.
- The workflow YAML parses, and its version extraction returns `1.1.0`.
- **Not proven here:**
  - the real AGP release build and signing, the `apksigner` step and
    release publishing: CI with the secrets is the proof;
  - all Android update code (`update/`, hooks, manifest), which was not
    compiled here (no Android SDK);
  - the whole flow on a real phone: the check, the Wi-Fi download and
    resume, the "Permitir desta fonte" step, the confirmation (or no
    prompt on Android 12+), waiting for an active download, and the update
    installing over v1.1.0. This needs v1.1.0 installed and a newer
    release (for example v1.1.1) published.
- The same 39 network/OkHttp tests as before cannot run here. CI's live
  tests still run from a datacenter IP.

## v1.0.11 — folders by source platform + download from a notification (2026-12-07)

### What changed for the user
- **"Todos"** now shows **folders**, one per source platform, instead of
  one flat list: "YouTube • 12 vídeos", "X • 1 vídeo", and so on. Tapping a
  folder opens that platform's videos (newest first). The arrow at the top
  of an open folder goes back to the folder list, and so does tapping a
  filter chip.
- **"Vídeos"**: all videos in one flat list, as before.
- **"Áudios"**: unchanged. Its filter line is byte-for-byte the same, and
  a unit test checks that.
- **Only videos go into folders.** Audio downloads appear only under
  "Áudios", as before.
- A folder appears by itself with the first video from that platform and
  disappears when its last video is removed.
- Downloads still in progress appear under "Baixando agora", as before. They
  join their folder when they leave that section.

### Folder-name rule (`core/model/SourceFolders.kt`)
1. If the link's host is listed in `SourceFolders.PLATFORMS` (exact host or
   any subdomain), the folder is named after that platform. Covered:
   YouTube, Facebook, Instagram, X, TikTok, Pinterest (any country domain),
   Vimeo, Dailymotion, Reddit, Twitch, Threads, Kwai, Bilibili, SoundCloud,
   Bluesky, Rumble, Streamable, Tumblr, LinkedIn and Kick. The platforms'
   own video hosts (googlevideo.com, twimg.com, fbcdn.net, pinimg.com, …)
   are included for direct-file links. **Adding a platform is one line.**
2. Otherwise the folder is the site's **domain**, lowercase, without
   `www.`/`m.`/`mobile.`. Two-part country suffixes are kept, e.g.
   `https://videos.site.com.br/x` → `site.com.br`.
3. If there is no sensible name (not a web link, an IP address, `localhost`,
   a one-word host), the folder is **"Outros"**.

Look-alike hosts are not mistaken for platforms: `notyoutube.com` stays
`notyoutube.com`, and `youtube.com.evil.example` becomes `evil.example`.

### Where the folder comes from
The folder is **derived from the source link that Room already saves for
every download** (`sourceUrl`). No new database column and no migration.
So downloads made before v1.0.11 are grouped immediately, with no
re-download, and folders survive restarts. A persisted platform field was
considered and rejected: it would need a migration and a backfill, and
would add nothing.

### What was deliberately not changed
- **System back button:** an open folder closes with the arrow on the
  screen, not with the system back button. The Home and Browser pages sit
  in one pager, and a back handler on Home could take the Browser's back
  press. So the v1.0.9 back/PiP behaviour stays exactly as it was.
- **Everything else is the same as v1.0.10:** Liquid Glass components
  (the folders reuse `GlassSurface` and `GlassIconButton`), QualityPolicy
  720p floor / 2160p cap, anonymous-only downloads, video/audio only, no
  DRM circumvention, and no new dependency.

### Download from a notification (SnapTube-style, reimplemented)
SnapTube was used only as a behaviour reference. Nothing was copied; the
mechanism is built from standard Android APIs: NotificationCompat,
RemoteInput, notification buttons, a BroadcastReceiver, a foreground
service (Android 8–9 only) and WorkManager.

**How it works**
1. **The link reaches the notification.**
   - **Android 8–9:** while the app is in the background, a small service
     watches the clipboard. Copying a **link** in any app pops up
     "Link copiado" with *Colar* / *Outro link* / *Fechar*. Copied text with
     no link shows nothing.
   - **Android 10 and newer:** when you leave the app, a quiet
     "Baixar um link" notification is posted. *Colar link* reads the
     clipboard; *Digitar link* opens a text field in the notification, where
     the keyboard's own clipboard can paste the link. (Why this differs:
     see the limits below.)
2. **Choose before downloading.** Once a link is pasted, the notification
   shows *○ Vídeo*, *○ Áudio* and *⬇ Baixar*. Nothing is selected by
   default, and the selected option shows ●.
   - Tapping *Baixar* with no choice shows "Escolha Vídeo ou Áudio antes de
     baixar" and downloads nothing.
   - Text that isn't a link shows "Isto não é um link" and downloads
     nothing.
3. **Background download.** *Baixar* analyses the link in the background
   (the same anonymous extraction as the app). It then queues the download
   with the app's default quality: 1080p, else the best between 720p and
   1080p, else the best offered (inside the 720p floor / 2160p cap); or MP3
   at 192 kbps. The app is never opened. Its progress notification shows the
   app icon, the title (the file name if that is all that is known) and a
   progress bar, with a **video** animated icon (screen with a moving bar)
   or an **audio** one (equalizer).
4. **"Downloaded" notification.**
   - A video says "Vídeo baixado: <title> — na pasta YouTube", using
     `SourceFolders.folderNameFor(sourceUrl)`.
   - Audio says "Áudio baixado: <title> — em Áudios". Audio still never goes
     into platform folders, the same rule as the "Todos" view.
   - A failure gets a "Falha no download" notification with the reason.
   - These completion and failure notifications now appear for **every**
     download, including ones started in the app.
5. **Filing.** A quick download is stored exactly like an in-app one (same
   source link), so it appears in its platform folder automatically.

**Code layout**
- Pure, unit-tested logic: `core/quick/QuickDownload.kt`. It covers URL
  extraction, VIDEO/AUDIO parsing (no default), the state machine, the
  buttons per state (never more than Android's 3), the notification texts,
  the progress-title fallback, the completion folder, the default qualities
  and the state codec.
- Android glue: `quick/` (QuickDownloadNotifier, QuickActionReceiver,
  ClipboardPasteActivity, ClipboardWatchService, QuickStartWorker) and
  `core/download/DownloadNotifications.kt`. The quick notification's state
  is saved in SharedPreferences, so it survives the process being killed.

**Permissions and service behaviour**
- `POST_NOTIFICATIONS` (Android 13+) was already requested. Without it no
  notification appears, and quick download cannot be used. In-app downloads
  still work.
- New components, none exported: `QuickActionReceiver`,
  `ClipboardPasteActivity`, `ClipboardWatchService`
  (`foregroundServiceType="dataSync"`, started only on Android 8–9 while the
  app is in the background, stopped when it is opened).
- Notification channels: "Download rápido" (quiet), "Link copiado" (may pop
  up), "Downloads" (progress, unchanged) and "Downloads concluídos". Each
  can be turned off in the system settings.

**What Android allows, and the exact differences from the request**
- **Copying in another app cannot be detected automatically on Android 10+.**
  Since Android 10, only the app in front (or the keyboard) can read the
  clipboard; a background service gets nothing. So on 10+ there is no
  automatic pop-up after copying. The closest standard equivalent is the
  "Baixar um link" notification, posted when you leave the app.
  - *Colar link* briefly opens an invisible screen. It is the only way
    Android lets an app read the clipboard, and it closes immediately.
  - *Digitar link* uses the notification's text field.
  - The automatic "copied a link" pop-up works only on Android 8–9.
- **Android 12+ shows its own toast** ("… colou da área de transferência")
  when *Colar link* reads the clipboard. Apps cannot suppress it.
- **The notification is buttons, not a screen.** VIDEO/AUDIO are two
  buttons whose labels show ● for the selected one; a notification cannot
  show radio buttons. At most 3 buttons are allowed, so the link cannot be
  edited in the same step as choosing.
- **"Yellow" download button.** The notification's accent colour is set to
  yellow (#FFC107). Whether a button is drawn yellow depends on the Android
  version and the phone maker; many draw buttons in their own style.
- **Animations.** Android 12+ does not support custom animations inside
  notifications. The video/audio icons are animated status-bar icons
  (`animation-list`). Many phones animate them, but it is not guaranteed;
  the progress bar is the standard, reliable animation. No custom
  notification layout (RemoteViews) is used.
- **The quick notification hands over to the download notification.**
  Once *Baixar* has queued the download, the quick notification is replaced
  by the download's own progress notification (a separate notification),
  not changed in place.
- **Android 10+ posts the entry notification every time you leave the
  app.** Swipe it away, or turn off the "Download rápido" channel, if you
  don't want it.

### Verification (honest)
- Ran here (Kotlin 2.0.20 + stubs, no Android SDK): **121 tests, all
  pass**: QuickDownloadTest 15 (new), QuickDownloadWiringTest 4 (new,
  source checks of the glue), SourceFoldersTest 8 (new), UniversalLinkTest 9 (the CI-fixed
  Jackson version from commit 44549ae), YouTubeBotCheckTest 11,
  AnonymousRequestTest 5, NoAccountsPolicyTest 4, BrowserPipPolicyTest 8,
  YtDlpPrimaryTest 8, YtDlpDownloaderTest 15, YtDlpEngineTest 17,
  YtDlpDisabledFallbackTest 6, RepositoryStreamSelectionTest 11.
- The test stubs of `VideoInfo`/`VideoFormat` are now all-`val` Jackson
  models, like the real youtubedl-android 0.18.1 classes. The earlier stubs
  had setters, which hid the bug CI caught in v1.0.10.
- **Not compiled here:** `HomeScreen.kt` (Compose), the whole `quick/`
  package, `DownloadNotifications.kt`, the `DownloadWorker`/`MainActivity`
  changes, the manifest and the drawables (no Android SDK). None of the
  notification, service or UI code has been seen running. CI
  (`./gradlew assembleDebug testDebugUnitTest`) is the compile proof, and a
  real phone is the behaviour proof.
- **Still to test on a phone:**
  - copying a link in another app (Android 8–9 pop-up; Android 10+ entry
    notification);
  - *Colar link* / *Digitar link*;
  - choosing VIDEO/AUDIO and *Baixar* without a choice;
  - the background progress and its video/audio icon animation;
  - the "downloaded" notification naming the folder;
  - the folders screen.
- **Not run here:** DownloaderTest, DownloadReproductionTest,
  DirectSocialExtractorTest, LinkResolverTest and ExtractionRealTest. They
  need the real OkHttp library, sockets or network.
- CI's live extraction tests run from a datacenter IP, which YouTube
  bot-checks. The real phone test is still pending.

## v1.0.10 — universal links, anonymous only, Accounts removed, Shorts bot-check work (2026-12-06)

### 1. Accounts removed
- Deleted `browser/AccountsScreen.kt`, `browser/AccountsViewModel.kt`,
  `browser/ConnectedAccountsStore.kt` (the stored "connected" boolean).
- Navigation: new `ui/AppDestination.kt` (HOME, BROWSER); the pager uses
  `AppDestination.count` (2). The capsule (`ui/glass/LiquidGlass.kt`) lost
  only its "Contas" tab line; `ui/HomeScreen.kt` lost only the
  `onNavigateToAccounts` parameter and the "Conectar conta" button. No
  other visual/layout change in either file (they had to be touched: the
  tab and the button lived there).
- `MainActivity`: login overlay (`LoginBrowser`), `AccountsViewModel` and
  `onLoginCompleted` removed. `MainViewModel`: `onLoginCompleted` and the
  UI `needsLogin` flag removed.
- `BrowserScreen`: anonymous browser only — no platform/login parameters,
  no "Já fiz login" footer, no `CookieManager.flush()`. New
  `browser/AnonymousBrowserSession.kt` wipes WebView cookies + web storage
  when the browser opens and closes and refuses third-party cookies. It is
  the only file that touches `CookieManager`, and only to delete/refuse.
- Login-prompt texts ("conecte sua conta") replaced by "o app só baixa
  vídeos públicos, sem login". `needsLogin` remains only on the extractor
  result, to pick the private/age-restricted message.

### 2. YouTube Shorts bot-check (anonymous only)
- (a) yt-dlp: youtubedl-android 0.18.1 (latest on Maven Central, published
  2025-11-16) bundles an older yt-dlp; the exact bundled version could not be
  read here (Maven Central is blocked in this environment). Latest stable is
  **2026.12.06**. Now bundled as `app/src/main/res/raw/ytdlp` (overrides the
  library's `R.raw.ytdlp`; SHA-256
  `72dc239eb5d7706361f166198753981d5353ef2d44672d0a5034a57ce595b26d`,
  matches the release `SHA2-256SUMS`; zipapp with `yt-dlp-ejs` included;
  needs Python ≥ 3.11 — the library ships 3.11). Fresh installs start on
  2026.12.06; existing installs get it from the STABLE runtime updater.
- (b) Args: metadata = `<url verbatim> --no-playlist -R 1 --socket-timeout 5`
  (library adds `--dump-json`, `--no-cache-dir`, `--js-runtimes quickjs:…`,
  `--ffmpeg-location`). `--no-warnings` dropped (Seal does not pass it).
  No URL rewriting. Download keeps `-S res:<H>,proto,vcodec:h264,ext,acodec:aac`
  and aria2c. No cookies, user-agent, headers, `--no-check-certificate`,
  `player_skip`, PO token or visitor data anywhere.
- (c) PO-token provider: **not added**. bgutil-ytdlp-pot-provider needs a
  Node ≥ 22 / Deno ≥ 2 server or Docker; yt-dlp-getpot-wpc needs a desktop
  browser. Neither can run bundled inside the app, and the bgutil docs say
  a PO token does not bypass IP-based bot checks anyway.
- (d) Clients: v1.0.9 forced `android,web`. In 2026.12.06 both require a GVS
  PO token (`required=True`), so they are exactly the clients YouTube
  refuses. New order: yt-dlp default (`tv_samsung`, `visionos`, with no
  `--extractor-args`) → `tv` → `visionos` → `tv_downgraded`. A client
  that requires a PO token is never forced.
- (e) Retry: every new analysis of the same URL rotates the client order,
  so "Tentar novamente" never repeats the same first request. The recovery
  step also checks for a yt-dlp update. After 3 fully bot-checked analyses
  within 30 min, retry is no longer offered and the message says every
  anonymous client was blocked (an IP block: try later or on another network).

### 3. Universal link (amendment, same versionCode 11)
If a link has video or audio, the app tries to download it, whatever the
site. v1.0.9 refused every site outside a fixed list before even trying.
- **Gates removed.** `SocialExtractor.supports()` was a host allowlist
  (TikTok/Instagram/Facebook/X/YouTube/Pinterest/Vimeo), so any other site
  got the old "platform not supported" error without yt-dlp ever running.
  It now accepts any http(s) URL (`GenericExtractorFallback.isWebUrl`).
  The clipboard detector's host pattern is gone too: it now suggests any
  http(s) link. The only up-front refusal left is input that is not a web
  link ("Isto não parece um link").
- **yt-dlp first, verbatim, anonymous.** An unknown-site URL goes to yt-dlp
  exactly as pasted, with the same v1.0.10 args (`--no-playlist -R 1
  --socket-timeout 5`). yt-dlp uses its site extractor if it has one, else
  its **generic extractor** (HTML5 video, og:video, embeds, direct files,
  HLS/DASH manifests).
- **Forced generic retry.** If yt-dlp's *site* extractor fails on a site
  without dedicated app support (not "Unsupported URL", which means the
  generic extractor already ran, and not DRM/private/removed), the app
  makes **one** extra attempt with `--force-generic-extractor`. The URL is
  remembered in memory so the download uses the same extractor. Never for
  YouTube; bounded to one attempt.
- **Generic results are no longer dropped.** The generic extractor often
  returns formats with no height, codecs or bitrate; v1.0.9 discarded them
  and refused the link. They are now offered as **"Melhor"** (best
  available; no invented resolution). Known heights still follow the 720p
  floor / 2160p cap. An audio-only file with unknown bitrate is offered at
  128 kbps only.
- **Honest failure text.** A link is reported as failed only after yt-dlp
  (site + generic) and the existing fallbacks all failed. The message says
  extraction failed, not that the site is unsupported.
- **Fallback order unchanged:** yt-dlp → NewPipe (YouTube) → Vimeo →
  DirectSocialExtractor (X/Pinterest/Facebook) → DirectExtractor (direct
  files). Known platforms keep their own fallbacks and do not get the
  forced generic retry.
- **Reference used:** public GPL-3.0 apps Seal and YTDLnis, read as
  reference only, nothing copied. Seal matches any URL with a site-agnostic
  regex and passes it to yt-dlp; YTDLnis offers generic "best" choices when
  yt-dlp returns no usable per-format data. YTDLnis also mints YouTube PO
  tokens by running YouTube's BotGuard JavaScript in a WebView, with tokens
  bound to `visitor_data`. That is a browser-session mechanism, so it is
  **not** used here.
- **Known limit:** the forced-generic memory is per process. If Android
  kills the app between analysis and download, the yt-dlp download runs
  without it and may fail, and the worker then falls back to the direct
  streams saved by the analysis.
- There is no site-specific code for any particular site in this change.
  (The "pixete"/"pichete" name mentioned during this round was a mistake:
  no such site exists, and nothing was added for it.)

### 4. FFmpegKit dependency: decision recorded (no code change)
`com.arthenica:ffmpeg-kit-min:6.0-2` is **kept exactly as it is**.
- **Why it should still resolve:** the original FFmpegKit project was
  retired and its binaries were removed from Maven Central. But
  `settings.gradle.kts` lists Google's copy of Maven Central
  (`maven-central.storage-download.googleapis.com/maven2`) *before* Maven
  Central, and that copy was added in v1.0.1 precisely to resolve the
  vanished 6.0-2 (see the v1.0.1 notes below).
- **Why not switch:** 6.0-2 includes 32-bit libraries, so 32-bit phones
  keep merging, quality checks and MP3 conversion in the fallback route.
- **The test is CI:** the GitHub Actions run (`./gradlew assembleDebug
  testDebugUnitTest`) on a clean checkout is the proof that 6.0-2 still
  resolves. That could not be proven here (no Android SDK, and this
  environment cannot reach Maven Central or Google's mirror). If CI fails
  on this dependency, record the exact resolver error and make a new
  decision. Do not switch automatically.
- **Options already checked; do not retry them:**
  - `artenik/ffmpeg-kit` **does not exist**. No GitHub repo, Maven
    artifact or package by that name was found.
  - `dev.ffmpegkit-maintained:ffmpeg-kit-min:8.1.7` was checked and
    **rejected**. It is free (LGPL-3.0, Maven Central) and keeps the same
    `com.arthenica.ffmpegkit` API, but it ships only 64-bit libraries
    (`arm64-v8a`, `x86_64`). On 32-bit phones FFmpegKit would fail to load.
    Its publisher also sells a paid "Pro" tier (not needed by the app).
  - A self-hosted GitHub mirror of `com.arthenica` artifacts exists, but
    its license and hosting terms were not vetted.
  - Self-building 32-bit libraries for the 8.1 line: too big a change for
    this release.

### Verification (honest)
- Ran here (Kotlin 2.0.20 + stubs, no Android SDK): **94 tests, all
  pass**: UniversalLinkTest 9 (new), YouTubeBotCheckTest 11,
  AnonymousRequestTest 5, NoAccountsPolicyTest 4, BrowserPipPolicyTest 8,
  YtDlpPrimaryTest 8 (incl. QualityPolicy), YtDlpDownloaderTest 15,
  YtDlpEngineTest 17, YtDlpDisabledFallbackTest 6,
  RepositoryStreamSelectionTest 11.
- **No real unknown-site link was proven live here.** The unknown-site
  tests use a fixture URL (`https://example-video-site.example/watch/123`,
  a reserved test domain) and a fake yt-dlp. They prove the URL reaches the
  yt-dlp path verbatim, the forced-generic retry, and the failure text; not
  that any real site downloads. There is no "pixete" site or link to test.
- NOT run here (need real OkHttp / local sockets / network): DownloaderTest
  (6), DownloadReproductionTest (1), DirectSocialExtractorTest (27),
  LinkResolverTest (3), ExtractionRealTest (2, live). Their sources are
  unchanged except one fixture string. Compose/Activity code (MainActivity,
  BrowserScreen, HomeScreen, LiquidGlass) was not compiled here, and neither
  was the full `RepositoryImpl.kt` (Room/WorkManager); its clipboard change
  is small and only its pure companion was compiled and tested.
- **The Shorts fix is NOT proven on a device.** YouTube is unreachable from
  this environment (the proxy blocks it), and CI runs from a datacenter IP
  that YouTube bot-checks. Only the request shape and the retry logic are
  proven, with fixtures. If the phone's IP is flagged, no anonymous
  client fixes it — the app now says so instead of looping.

## v1.0.9 — bot-check, voltar e picture-in-picture (2026-12-06)

1. **"Exige login" em vídeo público.** O erro real era o bot-check do
   cliente web do YouTube (`Sign in to confirm you're not a bot`), que o
   app confundia com login (a mensagem tem "Sign in" e "cookies").
   - `core/extractors/YouTubeBotCheck.kt` (novo): detecção do bot-check
     (apóstrofo reto/curvo e `SignInConfirmNotBotException` da NewPipe),
     restrições reais de login (privado, idade, membros) e a ordem de
     clientes `android,web` → `android` → `web` → padrão do yt-dlp.
   - `SocialExtractor`: `--extractor-args "youtube:player_client=…"` na
     análise; bot-check é transitório e passa ao próximo cliente; mensagem
     "o YouTube pediu confirmação de robô… tente de novo" (`canRetry`, sem
     `needsLogin`). `needsLogin` só para privado/idade/membros.
   - `YtDlpDownloader`: mesma troca de clientes no download (começa pelo
     cliente que funcionou na análise); bot-check não repete com o
     downloader nativo.
   - `YouTubeExtractor` (NewPipe): a `SignInConfirmNotBotException` (que é
     subclasse de `ContentNotAvailableException` e aparecia como
     "removido") vira a mesma mensagem de bot-check e é repetida.
   - Sem cookies, sem tokens, sem JavaScript; `ConnectedAccountsStore`
     inalterado.
2. **Voltar no navegador.** `BackHandler` no overlay de login e na aba
   Navegador (`BrowserScreen`): histórico → PiP (página de vídeo) → fechar
   / ir para Início; nunca engole o voltar. `BrowserMediaController` (novo):
   pausa a mídia e os timers das WebViews no `onStop` (fora de PiP) e retoma
   a visível no `onStart`; navegador oculto (outra aba, overlay por cima)
   fica pausado. A aba e o overlay deixaram de compartilhar o mesmo
   `BrowserViewModel`; a URL acompanha a navegação SPA
   (`doUpdateVisitedHistory`).
3. **Picture-in-picture.** Manifesto: `supportsPictureInPicture`,
   `configChanges` com `screenLayout|smallestScreenSize`.
   `BrowserPipPolicy` (novo): host de plataforma de vídeo (YouTube,
   Instagram, TikTok, Facebook, X, Vimeo) e página de vídeo pela URL.
   Voltar numa página de vídeo → PiP; Home com o navegador visível numa
   plataforma de vídeo → PiP automático (`setAutoEnterEnabled` no Android
   12+, `onUserLeaveHint` no 8–11). Em PiP só a página aparece (sem barras
   nem cápsula). Tocar no pop-up volta ao navegador; fechar (X) para o
   vídeo e fecha o navegador. `HomeScreen.kt` e `LiquidGlass.kt` intactos.

**Verificação:** sem SDK Android aqui. Com Kotlin 2.0.20 + stubs passaram
62 testes: `YouTubeBotCheckTest` (novo, 8), `BrowserPipPolicyTest` (novo,
8) e os da v1.0.8 (`YtDlpPrimaryTest`, `YtDlpDownloaderTest`,
`YtDlpEngineTest`, `YtDlpDisabledFallbackTest`); o `BrowserMediaController`
foi exercitado com stub de WebView. Não verificados aqui: `BrowserScreen`
/`MainActivity` (Compose/PiP) e o comportamento real no aparelho.

## v1.0.8 — yt-dlp primário, como o Seal (2026-12-06)

Problemas no aparelho (v1.0.6): X baixava com "Falha ao baixar o stream
(HLS)"; `pin.it` falhava na análise; YouTube Shorts falhava
(`SignInConfirmNotBotException` da NewPipe). Todos estavam em código
próprio — o Seal não tem extrator próprio e entrega tudo ao yt-dlp.

1. **Extração:** `SocialExtractor` (yt-dlp) é o PRIMEIRO da cadeia para
   YouTube (incl. Shorts), X, Pinterest (incl. `pin.it`), Facebook,
   Instagram, TikTok e Vimeo (`RepositoryProvider`). A URL vai verbatim,
   com `--no-playlist -R 1 --socket-timeout 5`; o JSON é a fonte dos
   formatos (com `format_id`). Recuperação: atalho resolvido (fb.watch,
   facebook.com/share, pin.it → `pinterest.com/pin/<id>/`), reparo do motor
   ou atualização do yt-dlp, e uma última tentativa. Falha do yt-dlp (menos
   DRM) deixa NewPipe → Vimeo → `DirectSocialExtractor` → `DirectExtractor`
   tentarem. A mensagem final inclui a linha `ERROR:` real do yt-dlp.
2. **Qualidade:** `QualityPolicy` (novo) — piso 720p quando a fonte tem,
   teto 2160p. Download pelo sorter `-S res:<H>,proto,vcodec:h264,ext,acodec:aac`
   (`res` antes do codec para o 4K não cair no H.264 1080p; `proto` faz o
   MP4 progressivo do X ganhar do HLS na mesma altura). `-f` só com IDs
   explícitos (ex.: `137+140/bv*+ba/b`) quando o usuário toca numa
   qualidade; no caminho rápido, nenhum `-f`. Nova coluna Room `ytdlpFormat`
   (migração 1→2, histórico preservado). Conferência de resolução com o
   FFprobe agora aceita vídeo vertical rotulado pelo lado maior.
3. **Download:** `DownloadWorker` — 1) yt-dlp + aria2c (`--downloader
   libaria2c.so --concurrent-fragments 8`; se o aria2c falhar, o mesmo
   pedido com o downloader nativo); 2) OkHttp com os streams da análise
   (nunca `.m3u8`); 3) re-extração + OkHttp (nunca `.m3u8`); 4) só então
   HLS via FFmpeg. Áudio MP3 128/192/320 também pelo yt-dlp primeiro. O
   watchdog conta o crescimento dos arquivos como progresso (aria2c).
4. **Atualização/reparo:** o que a v1.0.3 fez sobreviveu (STABLE, 1x/24h,
   silenciosa; reparo apagando o diretório e tentando 1x no init). Novo:
   trava de uso — a atualização nunca troca o binário no meio de uma
   análise/download; gatilho também no `onResume`; reparo em tempo de
   execução quando o erro indica instalação quebrada.
5. **Regras mantidas:** só vídeo e áudio, sem DRM, sem cookies, sem login
   no app; layout Liquid Glass e tela inicial numa só vista intocados.

**Verificação:** sem SDK Android aqui (não compila o APK — rode
`./gradlew assembleDebug testDebugUnitTest`). Com Kotlin 2.0.20 + stubs
compilaram e passaram: `YtDlpPrimaryTest` (novo, 8), `YtDlpDownloaderTest`
(15), `YtDlpEngineTest` (+4), `YtDlpDisabledFallbackTest`,
`RepositoryStreamSelectionTest` (+2), e o ViewModel (rápido sem `-f`,
escolha com `-f`). Não verificados aqui: `DownloadWorker`,
`RepositoryImpl`/Room (migração), `MainActivity`, e o comportamento real no
aparelho com X/Pinterest/Shorts.

## v1.0.5 — correções do teste no aparelho (2026-12-06)

### 1. Crash ao tocar em "Baixar" (e download "sozinho" depois)
- **Causa:** o `DownloadWorker` usa foreground service do tipo `dataSync`;
  no Android 14+ (targetSdk 35) o `SystemForegroundService` do WorkManager
  precisa declarar `foregroundServiceType="dataSync"` no manifesto. Sem isso
  o `startForeground()` lança exceção **na thread principal, dentro do
  serviço** (fora do try/catch do worker) e o processo morre. O WorkManager
  reagendava o trabalho → ao reabrir, aparecia em 0% e depois baixava.
- **Correções:** `AndroidManifest.xml` (serviço com o tipo); trabalho
  *expedited* (começa na hora); `startDownload()`/`analyze()` do ViewModel
  protegidos (erro vira aviso, nunca fecha o app); pedido da permissão de
  notificação (Android 13+); progresso do yt-dlp chega à tela (sem aria2c) e
  barra mostra o % mesmo sem tamanho total; progresso zera ao trocar de rota;
  watchdog do yt-dlp não mata mais downloads saudáveis (carência inicial de
  120 s e limite próprio para o merge).
- `Downloader`: YouTube (googlevideo) baixado em **blocos de 10 MB** com
  `Range` fechado e **retomada automática** quando a conexão cai.

### 2. Qualidade (mínimo 720p, até 4K)
- **Causas:** (a) NewPipe Extractor 0.25.2 sofria o "SABR" do YouTube e só
  devolvia o progressivo 360p; (b) o filtro 720p+ era por grupo, então o 360p
  sempre entrava; (c) as libs nativas do yt-dlp não eram extraídas do APK
  (`extractNativeLibs=false` no AGP 8) → motor yt-dlp desabilitado; (d) o
  FFmpeg do yt-dlp nunca era inicializado → sem merge o yt-dlp caía no 360p;
  (e) o yt-dlp vinha primeiro e o resultado não era conferido.
- **Correções:** NewPipe **v0.27.1**; youtubedl-android **0.18.1**
  (Maven Central, Python novo + QuickJS) com `ffmpeg`/`aria2c` do mesmo
  release; `jniLibs.useLegacyPackaging = true`; `FFmpeg.getInstance().init()`;
  lista de qualidades = **todas as alturas ≥ 720p** que a fonte tem (720p,
  1080p, 1440p, 2160p…), só caindo para a maior existente se a fonte não tiver
  720p; padrão 1080p; nunca escolhe abaixo do pedido; áudio M4A preferido no
  merge; ordem das rotas: streams escolhidos → yt-dlp (com conferência de
  resolução via FFprobe) → re-extração.

### 3. Facebook
- **Causas:** pedido com User-Agent de celular e sem cabeçalhos de navegação
  (Facebook responde 400/página vazia ou manda para m.facebook.com); chaves
  antigas (`playable_url`); falha devolvia "precisa de login" **sem deixar o
  yt-dlp tentar**; links `/share/` caindo no login.
- **Correções:** Chrome desktop + cabeçalhos completos; parse de
  `browser_native_hd_url/sd_url`, `playable_url(_quality_hd)`,
  `progressive_urls` e do **manifesto DASH** (`manifest_xml`/`dash_manifest`,
  com 720p/1080p vídeo-only + áudio, mesclados pelo FFmpeg); busca perto do
  ID do vídeo; `?next=` do login e `og:url`/canonical recuperam o post real;
  falha sempre permite o fallback para o yt-dlp.

### 4. Tela inicial em uma só vista
- Topo **fixo e compacto**: título de 1 linha (estado do extrator vira um
  selo), campo de link com botão Colar, Vídeo/Áudio (46 dp), qualidades numa
  linha, **Baixar** e pasta de saída numa linha. Só a parte de baixo
  (análise, progresso, histórico) rola. Visual Liquid Glass mantido.
- O link é analisado sozinho ao colar; **um toque em Baixar** analisa (se
  preciso) e já baixa na qualidade escolhida (padrão 1080p).
- Extra: "Abrir" do download concluído funciona (URI `content://`).

### Verificação desta rodada
- **Não foi possível compilar o APK aqui** (o ambiente não alcança o Google
  Maven/Maven Central). Compile com `./gradlew assembleDebug` (o
  `gradle-wrapper.properties` voltou a apontar para services.gradle.org).
- Verificado com o compilador Kotlin 2.0.20 + stubs: `DirectSocialExtractor`,
  `ShareLinkResolver`, `Downloader`, `YtDlpDownloader`, `YtDlpEngine`,
  `MainViewModel` e a escolha de streams compilam; rodaram e passaram:
  `YtDlpDownloaderTest` + `YtDlpEngineTest` (23), `RepositoryStreamSelectionTest`
  (9), parser do Facebook (fixtures novas e antigas), download em blocos e
  retomada após queda, e o fluxo "um toque baixa 1080p" do ViewModel.
- APIs da NewPipe v0.27.1 e do youtubedl-android 0.18 conferidas no código-fonte
  oficial. Não verificados aqui: Compose (HomeScreen/LiquidGlass), WorkManager
  (DownloadWorker) e o comportamento real no aparelho/YouTube/Facebook ao vivo.
- Pendência conhecida (fora dos 4 itens): o `ffmpeg-kit-min` não tem encoder
  MP3; a conversão para MP3 depende do yt-dlp (agora funcional com o 0.18.1).

## Estrutura

```
app/src/main/java/com/universaldownloader/
  core/            # contratos: modelos, extratores, repositório
  core/extractors/ # adaptadores por plataforma (YouTube/NewPipe, direto, Vimeo, yt-dlp)
  core/download/   # DownloadManager (OkHttp + WorkManager), FFmpeg, Room
  ui/              # MainViewModel + telas Compose (Início, Navegador, Contas)
  browser/         # WebView integrada + contas conectadas
```

## Compilar

Pré-requisitos: JDK 17, Android SDK com `platforms;android-35` e `build-tools;35.0.0`.

```bash
export JAVA_HOME=~/workspace/tools/jdk-17.x.x
./gradlew assembleDebug
# APK em: app/build/outputs/apk/debug/app-debug.apk
```

## Verificação

Verificado em 2026-12-06 (agente de build, neste sandbox).

### Compilação — OK (v1.0.1)
- `./gradlew assembleDebug` → **BUILD SUCCESSFUL** (4m02s).
- APK: `app/build/outputs/apk/debug/app-debug.apk` — **202.968.025 bytes (~194 MB)**,
  MD5 `b188e91b9410e8cbca31f9d87832c783`, versionCode 2 / versionName "1.0.1".
- Ambiente: JDK 17 (Temurin 17.0.21.1+2), Gradle 8.7, AGP 8.5.2, Kotlin 2.0.20,
  SDK `platforms;android-35` + `build-tools;35.0.0`.

### Testes de unidade — OK (34 testes, 0 falhas, 1 pulado)
`./gradlew testDebugUnitTest` → **BUILD SUCCESSFUL** (32 s): **34 testes,
0 falhas, 1 pulado**. O pulado é o teste ao vivo do X (rate limit 429 no IP
compartilhado do sandbox — ver "Limitações").
- **Pinterest ao vivo, de ponta a ponta** (`live_pinterestVideoPin_extractsAndDownloadsMp4`):
  pin "Vegan Chocolate Chickpeas Frosting Recipe [Video]" → título e duração
  25 s corretos, formato `900p (video/mp4)`, download de **884.335 bytes** com
  assinatura `ftyp` (MP4 válido).
- **YouTube ao vivo** (`ExtractionRealTest`): "Big Buck Bunny" 635 s, `[360p]`.
- **Download** (`DownloaderTest`, servidor HTTP local): completa com e sem
  `Content-Length` (chunked), com progresso em bytes e User-Agent de navegador.
- **yt-dlp** (`YtDlpEngineTest`): init concorrente compartilhada, erro real +
  retry, timeout com conclusão em segundo plano, start idempotente.
- **Links** (`LinkResolverTest`): classificação de `facebook.com/share/...` e
  `fb.watch`, resolução de redirecionamento.

### Correções v1.0.1 — o que causava os bugs reportados
Bugs do usuário (2026-12-06): (1) Facebook/X/Pinterest não analisavam nada
("extrator não terminou de se preparar"); (2) download do YouTube travava em
0% e o app fechava; (3) nenhum link além do YouTube funcionava.
- **yt-dlp nunca ficava pronto (causa raiz 1):** `YoutubeDL.init()` era
  chamado ao mesmo tempo pela `Application` e pelo `SocialExtractor`, e o
  `init()` não é sincronizado — a corrida corrompia a inicialização e o
  `getInfo()` lançava "instance not initialized". Corrigido com
  `core/extractors/YtDlpEngine.kt` (init ansiosa em `Application.onCreate`,
  voo único, análise aguarda até 60 s, erro real + `retry()`); o caminho do
  YouTube via NewPipe não depende do yt-dlp. Estado visível na tela
  ("Preparando extrator…", erro real + "Tentar de novo").
- **Download travado em 0% + crash (causa raiz 2):** `DownloadWorker.doWork()`
  não tinha `try/catch` (qualquer exceção derrubava o worker/app) e, sem
  `Content-Length`, o progresso ficava parado em 0%. Corrigido em
  `core/download/Downloader.kt` e `DownloadWorker.kt`: User-Agent de navegador
  em todos os downloads, progresso em bytes com barra indeterminada sem
  `Content-Length`, `doWork()` inteiro em `catch (Throwable)` (falha vira
  FAILED com a mensagem real, nunca crash), e fallback DASH (vídeo+áudio
  separados com merge via FFmpeg) quando o progressivo falha.
- **Nenhuma plataforma além do YouTube funcionava (causa raiz 3):** o
  `SocialExtractor` (yt-dlp) estava inoperante no aparelho, e não havia outro
  caminho. Criado `core/extractors/DirectSocialExtractor.kt` (extração direta
  por HTTP + parsers, sem yt-dlp): X via `cdn.syndication.twimg.com`,
  Pinterest via JSON embutido na página do pin, Facebook via `playable_url`.
  O `ExtractorRegistryImpl` virou cadeia de fallback (YouTube → Vimeo →
  DirectSocial → yt-dlp → Direto); `canFallback=true` tenta o próximo
  adaptador, `needsLogin` é preferido. Links `facebook.com/share/...` e
  `fb.watch` são resolvidos antes (`ShareLinkResolver.kt`); conteúdo com
  login mostra mensagem honesta + botão do navegador integrado com
  re-tentativa automática.
- **Bug real encontrado nos testes desta rodada:** `DirectSocialExtractor.fetchPage`
  usava `readByteArray(maxBytes)` do Okio, que exige EXATAMENTE `maxBytes` e
  lança `EOFException` quando a página é menor que o teto (quase sempre) —
  TODA extração direta falhava com "Não foi possível acessar". Corrigido com
  leitura em blocos até `maxBytes` (sem lançar no fim do stream).
- **Pinterest mudou o formato da página:** o `videoList` antigo (com
  `__typename: VideoDetail`) sumiu; o vídeo agora vem em `"video_list":
  {"V_720P": {"url": "...mp4", "width", "height", "duration",
  "thumbnail": ...}}`. Adicionado `parsePinterestVideoListSnake` + fixture
  offline (`pinterest_parsesVideoListSnakeJson_currentFormat`).
- `MainViewModel` expõe `extractorState`, `retryAnalysis()`,
  `retryExtractorInit()` e `onLoginCompleted(platform)` (re-analisa sozinho
  quando o erro era login naquela plataforma); `HomeScreen` ganhou
  `ExtractorStatusRow` e botão "Tentar novamente" no `ErrorCard`.

### Ambiente do sandbox (não afeta o app, só o build aqui)
- O cache do Gradle sumiu no restart do serviço em 2026-12-06: dependências
  baixadas de novo (online). O `GRADLE_USER_HOME` usado é
  `~/workspace/.gradle-home` (gradle.properties só com proxy host/porta, sem
  credencial); o cache antigo (`/root/.gradle`, `/home/hatch/.gradle`) estava
  vazio.
- A CA do MITM do proxy de egresso RODOU (mesmo CN, outra chave): o cacerts
  do JDK tinha a CA velha e todo TLS da JVM falhava. Corrigido reimportando a
  CA atual de `/usr/local/share/ca-certificates/hatch-egress-ca.crt` no
  cacerts do JDK (`~/workspace/tools/jdk-17.0.21.1+2`). Se rodar de novo, é
  só reimportar.
- O daemon do Gradle NÃO recebia `-Djava.net.preferIPv4Stack=true` (o
  `org.gradle.jvmargs` da linha de comando perdia o flag) e abria sockets
  IPv6, que o sandbox reseta — era o "Connection reset" em todo download de
  dependência. Corrigido com `JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true"`.
- O token do proxy de egresso roda entre sessões e o daemon guarda o token
  velho: mandar `Proxy-Authorization` com ele dá 407 em loop ("Too many
  tunnel connections attempted: 21"). Os testes ao vivo usam o proxy SEM
  autenticação (CONNECT sem credencial responde 200 nesta VM). No aparelho
  do usuário não há proxy — nada disso afeta o app.

### Teste de extração REAL — OK (com ressalvas)
Teste JVM em `app/src/test/java/com/universaldownloader/core/extractors/ExtractionRealTest.kt`
(`./gradlew testDebugUnitTest --tests "...ExtractionRealTest"`):
- **YouTube** (`https://www.youtube.com/watch?v=aqz-KE-bpKQ`, "Big Buck Bunny"
  oficial do Blender): **PASSOU em 3 execuções novas seguidas** (3,5–4,6 s).
  Retornou título "Big Buck Bunny 60fps 4K - Official Blender Foundation Short
  Film", autor "Blender", duração 635 s, formatos `[360p]` (alturas ≤ 2160 ✓).
- **Link direto** (`https://media.w3.org/2010/05/sintel/trailer.mp4`, trailer do
  Sintel, CC-BY): **PASSOU em todas as execuções (6/6)**. Retornou título
  "trailer", 1 formato "Original" (video/mp4, 4.372.373 bytes).
- **Antes da correção, o teste do YouTube era intermitente (1/3)**: o YouTube
  devolve por vezes a página "Sign in to confirm you're not a bot" para o IP
  deste sandbox (datacenter, sem login) — cada requisição pode cair na página
  normal ou na de bot-check. O `YouTubeExtractor` ganhou retentativa (até 3×,
  1 s entre elas, só para erros genéricos; erros definitivos como vídeo privado
  ou removido não são repetidos) e passou a acertar 3/3. O mapeamento em si
  foi provado correto por replicação passo a passo: quando o `getInfo` do
  NewPipe retorna, todo o resto funciona.
- Ressalva: desta rede o YouTube só expõe o stream progressivo 360p (itag 18);
  os formatos adaptativos (DASH 720p/1080p/4K) não aparecem sem login — num
  aparelho comum, com IP residencial, mais formatos podem aparecer. O teste
  só afirma o que viu aqui.

### Correções feitas para compilar (resumo)
- Plugin Compose do Kotlin 2.0 (`org.jetbrains.kotlin.plugin.compose`) no lugar
  do `composeOptions` legado; `buildToolsVersion = "35.0.0"`; ícone adaptativo
  criado (`ic_launcher` não existia); `AndroidManifest`: `.MainActivity` →
  `.ui.MainActivity`.
- NewPipeExtractor: coordenada corrigida para `v0.25.2` (a tag no JitPack tem
  "v"); `Request` acessado por métodos (`url()`, `headers()`, `httpMethod()`,
  `dataToSend()` — `httpMethod()` é String); `VideoStream` não tem
  `averageBitrate` — usa `bitrate`.
- `Downloader.download` e `FfmpegProcessor` (merge/HLS/MP3): `onProgress` virou
  `suspend` (quem reporta é um `ProgressReporter` suspenso); o progresso do
  FFmpegKit é despachado com `launch` a partir do contexto da continuação.
- `Job` não tem `invokeOnCancellation` (só `CancellableContinuation` tem) e
  `invokeOnCompletion(onCancelling = true)` é API interna: cancelamento do
  OkHttp agora usa `invokeOnCompletion { cause -> if (cause is
  CancellationException) call.cancel() }`.
- ffmpeg-kit-min 6.0-2 sumiu do Maven Central: resolvido pelo espelho do
  Google (`maven-central.storage-download.googleapis.com/maven2`) em
  `settings.gradle.kts`.
- Teste: repasse do proxy para a JVM de testes + `Authenticator` de proxy em
  `app/build.gradle.kts`; `fail()` do JUnit retorna `Unit` — o teste usa
  `throw AssertionError` para o `when` inferir o tipo certo.

### Integração verificada (sem correção necessária)
- `MainViewModel.startDownload()` passa `outputDirUri = null` e o
  `RepositoryImpl` já usa a pasta salva via `setOutputDir` (DataStore
  `output_dir_uri`) nesse caso.

### Limitações / pendências
- APK de 194 MB (debug, sem splits de ABI): o ffmpeg-kit empacota libs nativas
  para todas as ABIs + o youtubedl-android traz Python/aria2c. Um release com
  splits por ABI ficaria bem menor.
- Download/merge/MP3 e a UI **não foram testados num aparelho ou emulador**
  aqui (só compilação + testes JVM); o download do YouTube no aparelho e o
  fallback DASH só serão provados no aparelho do usuário. A causa exata do
  crash ("o aplicativo fecha") nunca foi confirmada por um log do aparelho —
  o `try/catch` total no worker cobre o sintoma, mas sem logcat não dá para
  afirmar qual exceção derrubava o app.
- **X ao vivo não verificado de ponta a ponta:** o endpoint de syndication
  responde HTTP 429 (rate limit) no IP de saída compartilhado deste sandbox
  (5 tentativas, e 404 para outro tweet existente). O parse do X está coberto
  por fixtures offline; no aparelho (IP residencial) o endpoint pode
  responder normalmente — ou também limitar. O teste ao vivo pula (skip) com
  429 em vez de falhar o build.
- **Facebook ao vivo não verificado a partir do sandbox:** pedidos anônimos
  recebem HTTP 400 ou página vazia; o parse de `playable_url` está coberto
  por fixtures offline, e conteúdo com login devolve `needsLogin` com o
  fluxo do navegador integrado. Vídeo público do Facebook sem login só será
  provado no aparelho.
- **yt-dlp no aparelho continua não provado:** a inicialização foi corrigida
  contra a corrida que a quebrava, mas a extração real via yt-dlp (Python)
  num aparelho nunca foi exercitada aqui — o caminho direto (sem yt-dlp)
  existe justamente para não depender dele. Se o yt-dlp falhar no aparelho,
  a cadeia de fallback tenta o extrator direto e mostra o erro real.
- O sandbox exigiu gambiarras de ambiente (não afetam o app): forçar IPv4
  (`-Djava.net.preferIPv4Stack=true`, o sandbox bloqueia TCP IPv6), proxy com
  autenticação, CA do MITM importada no cacerts do JDK, `gradlew` gerado
  localmente apontando para o zip do Gradle 8.7 (`distributionUrl=file:...` —
  em outra máquina, voltar para `https://services.gradle.org/...`). Ver
  "Ambiente do sandbox" acima para os detalhes desta rodada (CA rodada,
  token do proxy, `JAVA_TOOL_OPTIONS`).
- O bucket de amostras do Google (`gtv-videos-bucket`) responde 403 para
  chamadas anônimas desde 2026-12-06; o teste direto usa o espelho do W3C.

## Verificação — v1.0.2 (2026-12-06, rodada 2, diagnóstico no aparelho)

Diagnóstico real do vídeo do usuário (v1.0.1 no aparelho): (1) banner "Falha ao preparar o extrator (yt-dlp): failed to initialize" persistente; (2) YouTube via NewPipe analisa OK mas o download fica em "0 B" para sempre; (3) Facebook `share/v/...` falha com o erro do yt-dlp.

- **yt-dlp não-bloqueante:** `YtDlpEngine` ganhou o estado `Disabled` — falha de init desabilita o motor permanentemente no processo; `SocialExtractor` retorna na hora com `canFallback=true` + `engineUnavailable=true`; o registro nunca deixa o erro do yt-dlp sobrescrever o erro honesto do extrator direto; banner vermelho removido (só uma linha discreta "Modo direto ativo"). Causa provável do init falhar no aparelho: a extração do runtime Python (~10 MB) + binário yt-dlp (~3 MB) falha (mais provável: falta de espaço interno); a mensagem agora inclui a cadeia de causas, visível no logcat (tag `YtDlpEngine`). Assets confirmados presentes no APK.
- **Download do YouTube:** reprodução JVM com Big Buck Bunny (itag 18 progressivo): 11 tentativas, 3 sucessos e 8 falhas com `ProtocolException: unexpected end of stream` (em 7 delas, exatamente 6.913 bytes e depois silêncio) — o stream progressivo é instável para clientes que não são o player. `Downloader` ganhou watchdog de stall (30s sem byte → erro claro em PT-BR, ex.: "o servidor não respondeu em 30s"); `Range: bytes=<já-baixado>-` sempre enviado; YouTube VÍDEO agora prefere DASH (vídeo-only na altura pedida + melhor áudio + merge FFmpeg), progressivo só como fallback. Erros de rede/HTTP chegam à UI como FAILED com o motivo real.
- **Testes:** `./gradlew testDebugUnitTest` — **53 testes, 0 falhas, 1 pulado** (X ao vivo pula com 429 no IP do sandbox). Novos: `YtDlpDisabledFallbackTest` (6), `DownloadReproductionTest` (1), `RepositoryStreamSelectionTest` (6), +4 em `DownloaderTest` (stall).
- **Build:** `./gradlew assembleDebug` — BUILD SUCCESSFUL; APK v1.0.2 (versionCode 3), 202.968.025 bytes, MD5 `990ff14dd85baae844f41d6c88602af6`.
- **Limitações:** não testado em aparelho — o download no aparelho do usuário e o fallback DASH só serão provados lá (neste sandbox a extração do BBB só devolveu o progressivo 360p, sem DASH/áudio); X e Facebook ao vivo seguem não verificados a partir do sandbox (429/404/400 no IP compartilhado).

## Verificação — v1.0.3 (2026-12-06, rodada 3, estudo do Seal 1.13.1 com REA)

O usuário mandou o APK do Seal 1.13.1 e pediu para estudar e aplicar no nosso app. Análise por inspeção direta do APK (aapt2, `strings`, dexdump + extração de métodos): o CLI do REA não executou aqui (runtime compilado barrado pela checagem de risco de execução do sandbox), então a análise foi feita à mão sobre o DEX — nenhuma linha de código do Seal foi copiada; só a mecânica observada foi reimplementada. Relatório completo em `~/workspace/game-dev/rea-analysis/seal/relatorio-seal-universal-downloader.md`.

O que o Seal faz de diferente (com evidência no DEX):
- É um front-end fino sobre o yt-dlp: TODA extração e TODO download passam pelo yt-dlp (youtubedl-android), que usa o **aria2c como downloader externo** e o FFmpeg embutido para mesclar. Nada de download OkHttp próprio.
- **yt-dlp atualizado em runtime:** `UpdateUtil` lê a pref `yt-dlp_update_channel` e chama `YoutubeDL.updateYoutubeDL(STABLE)`: GET `api.github.com/repos/yt-dlp/yt-dlp/releases/latest`, compara o `tag_name` com a pref `dlpVersion`; se mudou, baixa o asset chamado exatamente `yt-dlp`, apaga `noBackupFilesDir/youtubedl-android/yt-dlp/` e instala o novo. Disparado da Home com intervalo configurável (24h). Versões empacotadas dele: yt-dlp 2024.09.27, Python 3.11, aria2c 1.37.0.
- **Receita de download:** `--downloader libaria2c.so` em toda execução; a biblioteca injeta `--external-downloader-args "aria2c:--summary-interval=1"`, `aria2c:--ca-certificate=<python>/usr/etc/tls/cert.pem`, `--ffmpeg-location <ffmpegPath>`; o app soma `--concurrent-fragments N`, `--newline`, `--no-mtime`, `--restrict-filenames`, `-4`, `--socket-timeout 30` (download) / `5` (metadados, com `-R 1`), `--no-playlist`, `--no-cache-dir`; progresso pelo callback `(progress 0..100, eta, status)`; cancelamento via `destroyProcessById`. `Aria2c.init(context)` é chamado à parte no `App.onCreate`.
- **Init:** `init()` descompacta `libpython.zip.so` SÓ se o diretório não existir OU a versão (tamanho do .so) mudou; `init_ytdlp` copia `res/raw/ytdlp` SÓ se o arquivo não existir — uma cópia parcial morta no meio nunca é refeita.

O que foi aplicado (código próprio, nada copiado):
- **Upgrade do youtubedl-android 0.15.0 → 0.18.1 TENTADO E ABANDONADO:** o artefato existe no Maven Central e no espelho Google (POM/AAR/.module retornam HTTP 200 via curl), mas o Gradle aqui não resolve o módulo (FAILED persistente, sem erro de transferência capturado; o proxy de saída reseta conexões de forma intermitente — ver log do `:app:dependencies`; o JitPack também sofre resets). O 0.15.0 continua — e o binário 2023.03.04 é substituído em runtime pela atualização pró-ativa abaixo. Reavaliar o 0.18.1 quando a rede do sandbox estabilizar.
- **Novo `YtDlpDownloader` (`core/download/YtDlpDownloader.kt`):** download via yt-dlp + aria2c, com a receita do Seal adaptada (`-f "bv[height<=H]+ba/b[height<=H]"`, `--merge-output-format mp4`, `--remux-video mp4`, `-x --audio-format mp3 --audio-quality <bitrate>K`, `--downloader libaria2c.so`, `--external-downloader-args "aria2c:--summary-interval=1"`, `--concurrent-fragments 8`, `-4`, `--newline`, `--no-mtime`, `--restrict-filenames`, `--socket-timeout 30`, `--no-playlist`). Watchdog de stall de 30s (sem progresso → destrói o processo e erro claro em PT-BR); pausa destrói o processo via `destroyProcessById` e vira `CancellationException` (PAUSED, não FAILED). O `DownloadWorker` tenta esta rota PRIMEIRO quando o motor está Ready (vídeo e áudio); qualquer falha cai para o caminho OkHttp existente (progressivo → DASH). HLS continua no FFmpegKit.
- **`YtDlpEngine`:** (a) **atualização pró-ativa do yt-dlp** após o init: `updateYoutubeDL(STABLE)` no máximo 1x/24h, em segundo plano, silenciosa (falha de rede não afeta nada; instante registrado ANTES de tentar); (b) **reparo de init:** pré-checagem de espaço livre (< 60 MB → erro claro "espaço insuficiente", sem tentar); se o init falhar, apaga `noBackupFilesDir/youtubedl-android` e tenta UMA vez de novo (resolve binário corrompido por cópia parcial); (c) `Aria2c.init()` chamado após o `YoutubeDL.init()` (melhor esforço — a falha dele não derruba o motor).
- **`SocialExtractor`:** metadados com `-R 2`, `-4`, `--socket-timeout 15` (era 30) — mesma receita do Seal.
- **NÃO aplicado (com motivo):** cookies de login (`--cookies` + perfis no banco) — proibido pela spec do app (nunca copiar cookies/tokens; login só na página oficial); download archive (o Room já rastreia concluídos); legendas/thumbnail/metadados/SponsorBlock/mkv (fora do escopo: só vídeo/áudio, MP3 128/192/320); UI de escolha de canal/intervalo de update (fixo STABLE, 24h, silencioso); troca do FFmpegKit (mantido para o fallback OkHttp e HLS).

- **Testes:** `./gradlew testDebugUnitTest` — **70 testes, 5 falhas ao vivo por rede do sandbox, 1 pulado** (YouTube BBB, Pinterest ao vivo, MP4 direto, httpbin e reprodução de download falham com "verifique a sua conexão" — o proxy de saída está resetando conexões externas nesta rodada; em v1.0.2 esses mesmos testes passaram; nada no código deles mudou). **Todos os testes offline e os 15 novos passam** (rodada direcionada: `YtDlpEngineTest`, `YtDlpDownloaderTest`, `YtDlpDisabledFallbackTest`, `DownloaderTest`, `RepositoryStreamSelectionTest` — BUILD SUCCESSFUL). Novos: `YtDlpDownloaderTest` (8: receita de requisição vídeo/áudio, watchdog de stall, cancelamento, arquivo produzido, motor não pronto) e +7 em `YtDlpEngineTest` (reparo, espaço livre, atualização pró-ativa 24h). Dois testes antigos foram atualizados para a nova semântica (cada tentativa de init roda 2 vezes: original + reparo).
- **Build:** `./gradlew assembleDebug` — BUILD SUCCESSFUL (5m18s); APK v1.0.3 (versionCode 4, versionName "1.0.3"), 202.984.409 bytes, MD5 `28b01e3d1654004d9bb32e80280e845b`. `aapt2 dump badging` confirma `versionCode='4' versionName='1.0.3'`; libs nativas presentes (`libaria2c.so`, `libaria2c.zip.so`, `libffmpeg.so`, `libpython.so`).
- **Limitações:** nada testado em aparelho — o download via yt-dlp+aria2c, a atualização pró-ativa do yt-dlp e o reparo de init só serão provados no aparelho do usuário. Se o init continuar falhando lá, o app segue em "modo direto" (o motor desabilita e os extratores diretos + NewPipe assumem). O upgrade para o youtubedl-android 0.18.1 (Python 3.11 + yt-dlp atual empacotado) ficou pendente por causa da rede do sandbox — a atualização em runtime cobre o mesmo efeito quando há internet.

## Verificação — v1.0.4 (2026-12-06, merge motor Seal + visual Liquid Glass)

Junção das duas frentes v1.0.3 (motor e vidro) num único projeto, com base no projeto do MOTOR (`~/workspace/apps/universal-downloader/`, versionCode 5 / "1.0.4").

O que veio de cada frente:
- **Motor (mantido integralmente):** `YtDlpDownloader.kt`, `YtDlpEngine.kt` (reparo de init + update pró-ativo 24h), `SocialExtractor.kt` endurecido, `DownloadWorker.kt`/`RepositoryProvider.kt` (rota yt-dlp preferencial + fallback OkHttp), `YtDlpDownloaderTest.kt`, `YtDlpEngineTest.kt` da v1.0.3. Nenhum arquivo de engine foi tocado no merge.
- **Visual (portado da cópia glass, byte-idêntico):** `ui/glass/LiquidGlass.kt` (novo — AmbientBackground, GlassSurface, LiquidGlassNavBar com bolha única, GlassSegmentedControl, PillButton etc.), `ui/theme/Theme.kt` (reescrito, sem neon), `ui/MainActivity.kt` (HorizontalPager + cápsula flutuante, sem Navigation Component), `ui/HomeScreen.kt`, `browser/BrowserScreen.kt`, `browser/AccountsScreen.kt`, `res/values/colors.xml`. `app/build.gradle.kts`: +`androidx.compose.foundation:foundation` (HorizontalPager); versionCode 4→5, versionName "1.0.3"→"1.0.4".
- **Conflitos:** nenhum de lógica. O diff entre as frentes mostrou que a HomeScreen glass já inclui o `ExtractorStatusRow` da v1.0.2 ("Modo direto ativo…") e o `MainViewModel` é idêntico nas duas frentes; `BrowserScreen`/`AccountsScreen` glass são só restyle visual dos mesmos composables (mesmas assinaturas e ViewModels). Verificação estática feita: todos os imports internos dos arquivos portados resolvem no motor (modelos em `Models.kt`, composables em `LiquidGlass.kt`, tema em `Theme.kt`); nenhum símbolo do tema neon antigo (`NeonCyan`, `AppGradients` etc.) é usado fora dos arquivos substituídos; nenhuma referência a `NavHost`/`navController` restou na UI (só o modificador `navigationBarsPadding` e comentários). A dependência `navigation-compose` continua declarada, sem uso.

- **Build — BLOQUEADO PELO AMBIENTE (sem APK):** `./gradlew assembleDebug` NÃO completou — em todas as tentativas (GRADLE_USER_HOME próprio `~/.gradle-home-merge` e o original `~/.gradle-home`, com e sem `--no-daemon`) o cliente Gradle falha com `DaemonConnectionException: Could not receive a message from the daemon` / `IllegalArgumentException: Unexpected type tag 109 found`. Diagnóstico provado: o daemon Gradle 8.7 sobe e escuta em `127.0.0.1:<porta>` (log confirma "Daemon server started"), mas NUNCA aceita a conexão do cliente; o cliente lê o byte 109 ('m') como primeira resposta. Reprodução mínima: um cliente Java puro conectando a um servidor Java puro em `127.0.0.1` recebe `muse: Other TCP connections is turned off for this assistant. To allow it, ask the user to open Muse settings -> Permissions -> Direct network protocols and switch other_tcp from Deny to Ask.` — enquanto o mesmo teste em Python (cliente→servidor) funciona e Python→Java também funciona. Ou seja: **o runtime está bloqueando conexões TCP brutas originadas de processos Java** (o protocolo cliente↔daemon do Gradle é TCP em loopback), e o Gradle não tem modo sem daemon. A v1.0.3 foi compilada com sucesso às 21:20 UTC do mesmo dia; o bloqueio apareceu nas tentativas a partir de 21:22 UTC. **Desbloqueio:** o usuário precisa ativar a permissão em Muse settings → Permissions → Direct network protocols → `other_tcp` de Deny para Ask; depois disso, basta rodar `./gradlew assembleDebug` (e `testDebugUnitTest`) neste projeto — o merge já está completo no código. Não há APK v1.0.4 até o build rodar.
- **Limitações:** nada testado em aparelho; testes unitários não rodaram nesta sessão (mesmo bloqueio do Gradle); a compilação em si não foi validada — a verificação estática acima é o máximo possível sem o daemon.
