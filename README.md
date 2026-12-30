# IPTV Player

Android app (Kotlin, Compose, Media3, Google Cast) for watching Xtream IPTV and casting it.
Home, live TV with a guide grid, movies, series and search over everything, with favourites, starred groups, resume and a TV remote. Design: see `../design/`. Amber (`Ink.amber`) only means "on the TV".

- Build: set `ANDROID_HOME`, then `./gradlew assembleRelease` (needs `platforms;android-37.2`; Gradle downloads the rest). Always give phones the release build: up to 0.22 they got the debug build, which Android runs many times slower.
- Check: `./gradlew detekt lintDebug testDebugUnitTest`; `./gradlew detekt --auto-correct` repairs the formatting. Surround sound needs a device or emulator: `./gradlew connectedDebugAndroidTest`
- Chromecasts refuse mkv files. `convert/` lets the phone repackage them as HLS (picture unchanged: H.264 in TS, HEVC in MP4 parts, because a Chromecast takes no HEVC in TS, tried as DASH, then as DASH and HLS described as HD (some TVs refuse 4K by its description alone), then as one seekable file made on the fly, without subtitles; sound to stereo AAC) and serve them to the TV over Wi-Fi.
- The converter also offers the text subtitles of a file as WebVTT, next to the picture in one HLS stream, and sends one spoken language. Subtitles that are pictures (PGS, VobSub) cannot go to the TV.
- `Downloads.kt` keeps movies and episodes on the phone as the provider sends them. Android runs the queue as a user-initiated job (`DownloadService`). It lets go of the provider's single stream while something else plays.
- `AppModel.keepFresh` fetches the channel, movie and series lists again while the app is open and the lists are over 30 minutes old (6 hours on mobile data), but not while this phone plays, converts or downloads. Xtream has no way to ask for only what is new.
- `SmallWindow.kt`: a video that plays on the phone goes on in Android's floating window (picture-in-picture) when someone leaves the app. Closing that window stops it. A paused video stops at once, and so does everything on a phone without such windows.
- `ListStore.kt` keeps the lists on the phone, so that the app opens with them at once and checks the login afterwards. Raise `FORMAT` there when `Traits` or the entries change. `Names` in `Xtream.kt` is what search looks through. The Playback report has a "Speed" line.
- `Recommender.kt` suggests titles on the phone itself, from the genre, cast, director, rating and groups in the provider's lists. It must keep working when a provider leaves any of those out.
- `LanguageMarks.kt` reads the language of a group or title from its name ("FR | Action"), because Xtream has no field for it. The mark of a title wins over that of its group. `AppModel.lists` has everything of the provider, and `AppModel.catalogs` only what is in the chosen languages or has no mark. Favourites and what someone is watching always stay.
- `Feedback.kt`: "Report a problem or idea" shares a text to Discord through Android. `reports.py` (outside this repository) reads the channel and looks for `Feedback.MARK`. The details leave out video names and the login.
- `Updater.kt` reads `latest.json` on the public download page (`updateSource` in `app/build.gradle.kts`) and installs a newer version over this one. Example: `{"code": 22, "name": "0.22", "apk": "iptv-player-0.22.apk", "sha256": "...", "commit": "...", "source": "..."}`. The app ignores the last two: `ci/release.py` uses them to know up to where main was released and what the version was built from. The page holds only that file and APKs, never the source or the key.
- Up to 0.20 the app was called IPTV Cast (`app.iptvcast`). `Handover.kt` moves the login, favourites and history. `./gradlew assembleRelease -PappId=app.iptvcast` builds the old app that can hand them over (from 0.21).
- The key that signs the published app is only in the secret `SIGNING_KEY` and in the project files. Without that key no phone accepts an update. Never put it in the repository.
- Playback report > "Check what this TV can play" (`AppModel.checkTv`) casts short clips from `assets/check-*.mkv` in different ways and puts the results in the report. The report also lists what the TV asked for while an HEVC film was tried.

## From a change to the phones

1. A pull request starts three checks. **Code**: keys left in the code, style, Android lint, unit tests. **Phone**: the app starts on an emulator and updates itself to a newer build. **Review**: Claude looks for what code cannot check (`REVIEW.md`, always the version on main), and a second Claude tries to disprove what would block (`ci/review.py`).
2. After the merge, **Release** repeats Code and Phone on main. If something changed that reaches the phones and all of it passed the review, it signs a version with the next number, installs it over the published one on an emulator, and publishes it (`ci/release.py`).
3. Phones install it by themselves within about a day.

- Stop releases: [Release](../../actions/workflows/release.yml) > "..." > Disable workflow. The other checks go on.
- If the checks themselves changed (`.github/`, `ci/`, `config/`, `REVIEW.md`), the next release waits until the owner agrees: the same page > Run workflow > tick "approved".
- Bring back an earlier version: the same page > Run workflow, with its name (such as `v0.24`, the first that can come back). Take the bad change out of main as well, or the next release brings it back.
- A commit on main without a passed review stops every later release. That takes switching off the rule that protects main. To recover, read those commits, and then set `commit` in `latest.json` on the download page to the last of them.
- Keys: the environment `release` holds `SIGNING_KEY` (the keystore in base64) and `PUBLISH_TOKEN` (may write to the repository iptv-player), and only opens for main. `CLAUDE_CODE_OAUTH_TOKEN` (the review) is an ordinary secret. The last two expire after a year (December 2027).
- This repository is public. Never put a key, a login, or the name of a provider or tester in code, tests, commits or pull requests.
