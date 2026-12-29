# IPTV Player

Android app (Kotlin, Compose, Media3, Google Cast) for watching Xtream IPTV and casting it.
Home, live TV with a guide grid, movies, series and search over everything, with favourites, starred groups, resume and a TV remote. Design: see `../design/`. Amber (`Ink.amber`) only means "on the TV".

- Build: set `ANDROID_HOME`, then `./gradlew assembleRelease` (needs `platforms;android-37.2`; Gradle downloads the rest). Always give phones the release build: up to 0.22 they got the debug build, which Android runs many times slower. It has the same key, so it installs over the old one.
- Test: `./gradlew testDebugUnitTest`. Surround sound needs a device or emulator: `./gradlew connectedDebugAndroidTest`
- Chromecasts refuse mkv files. `convert/` lets the phone repackage them as HLS (picture unchanged: H.264 in TS, HEVC in MP4 parts, because a Chromecast takes no HEVC in TS, tried as DASH, then as DASH and HLS described as HD (some TVs refuse 4K by its description alone), then as one seekable file made on the fly, without subtitles; sound to stereo AAC) and serve them to the TV over Wi-Fi.
- The converter also offers the text subtitles of a file as WebVTT, next to the picture in one HLS stream, and sends one spoken language. Subtitles that are pictures (PGS, VobSub) cannot go to the TV.
- `Downloads.kt` keeps movies and episodes on the phone as the provider sends them. Android runs the queue as a user-initiated job (`DownloadService`). It lets go of the provider's single stream while something else plays.
- `AppModel.keepFresh` fetches the channel, movie and series lists again while the app is open and the lists are over 30 minutes old (6 hours on mobile data), but not while this phone plays, converts or downloads. Xtream has no way to ask for only what is new.
- `ListStore.kt` keeps the lists on the phone, so that the app opens with them at once and checks the login afterwards. Raise `FORMAT` there when `Traits` or the entries change. `Names` in `Xtream.kt` is what search looks through. The Playback report has a "Speed" line.
- `Recommender.kt` suggests titles on the phone itself, from the genre, cast, director, rating and groups in the provider's lists. It must keep working when a provider leaves any of those out.
- `Feedback.kt`: "Report a problem or idea" shares a text to Discord through Android. `/mnt/project-files/iptv-reports/reports.py` reads the channel and looks for `Feedback.MARK`. The details leave out video names and the login.
- `Updater.kt` reads `latest.json` on the public download page (`updateSource` in `app/build.gradle.kts`) and installs a newer version over this one. Example: `{"code": 22, "name": "0.22", "apk": "iptv-player-0.22.apk", "sha256": "..."}`. The page holds only that file and APKs, never the source or the key.
- Up to 0.20 the app was called IPTV Cast (`app.iptvcast`). `Handover.kt` moves the login, favourites and history. `./gradlew assembleRelease -PappId=app.iptvcast` builds the old app that can hand them over (from 0.21).
- `debug.keystore` signs every test build, so that a new version installs over the old one. Keep it.
- Playback report > "Check what this TV can play" (`AppModel.checkTv`) casts short clips from `assets/check-*.mkv` in different ways and puts the results in the report. The report also lists what the TV asked for while an HEVC film was tried.
