# Yanky for Android

Yanky is a simple, no-account video and audio downloader for Android. It is a friendly front end for
[yt-dlp](https://github.com/yt-dlp/yt-dlp): paste a link, pick what you want, and Yanky downloads it in the
background and puts the file in your Downloads folder.

**Status: beta.** It works, but it is young. Expect rough edges, and please report what you find (see below).

## What it does

- Paste a link (or let Yanky pick one up from the clipboard) and add it to the queue.
- Video or audio only, with a choice of quality and audio format.
- Playlists: pick the videos you want from a list before adding them.
- A Queue with progress, pause, retry and details; a Library of finished downloads with favourites and search;
  a History of everything that finished or failed.
- Keeps working while you use other apps, and tells you when a download finishes or fails.
- Sign in to a site inside the app to download things that need a login. Yanky keeps only the sign-in cookies,
  on your phone, in the app's private storage. You type your own details; Yanky never asks for them anywhere else.
- Light and dark themes, and a two-column layout on tablets and wide screens.
- Updates yt-dlp from inside the app when a site stops working, and can look for new Yanky versions (see Updates).

Yanky has no built-in media player. Tapping a finished download opens it in the player app you choose.

## Install (beta testers)

1. Open the latest release on the Releases page of this repository and download the right file:
   - `Yanky-<version>-64-bit-most-phones.apk` for almost every phone and tablet made in the last several years.
   - `Yanky-<version>-32-bit-older-phones.apk` for older 32-bit devices.
   Most phones need the 64-bit file. A 32-bit-only phone refuses it (nothing is changed), and then you use the 32-bit file.
2. Open the file. Android will ask to allow installs from your browser or file manager for this one time.
3. You need Android 10 or newer.
4. The first start takes about half a minute (Yanky unpacks its download tools). After that it opens quickly.

All releases are signed with the same key, so a newer version installs over the old one and keeps your data.
You can check a file against the `SHA256SUMS.txt` attached to each release.

## Updates

In Settings, under About, Yanky can check this repository for a newer release. It looks about 20 seconds after the app opens, at most
once an hour, on an unmetered connection (usually Wi-Fi), and you can turn that off (Settings, About, "Check when Yanky starts"). A check only asks GitHub for a small file; it sends no account or
device information. Nothing is downloaded or installed until you tap, and Android asks you to confirm the install.

## Privacy

- No account, no ads, no analytics.
- Yanky talks to the sites you download from (through yt-dlp), and to GitHub for update checks and yt-dlp updates.
- Only when you tap **Find archived copies** on a failed download of a private or deleted YouTube video, Yanky asks the free service [Find YouTube Video](https://findyoutubevideo.thetechrobo.ca/) by TheTechRobo whether archive sites hold a copy. It is sent the 11-character video ID and nothing else (no downloads, folder names, cookies or account), and the service sees your IP address like any website. Yanky never does this on its own, and you can turn it off in Settings. Answers may be kept on the phone for a while ("Remember results"; clear them with "Clear saved lookups"), and result links open in your browser.
- Sign-in cookies stay in the app's private storage on your phone and can be removed by signing out.
- The Log screen is kept on the phone. Sharing a log is always your choice, and it is worth reading before you post it. A shared log trims links (other links lose their query; the link you added keeps its own query minus tracking bits) and also carries the Yanky and yt-dlp versions, the phone make and model, and the Android version.
- Cookies live in the app's private storage, which is not backed up.

## Known limits (beta)

- Some sites change often, so a site that works today may need a yt-dlp update tomorrow (Settings, then Update).
- Sign-in for some sites has not been tested on many real accounts yet.
- Very old or very low-memory phones can be slow on the first start.
- Please use Yanky only for content you have the right to download, and follow each site's terms.

## Reporting a problem

Open an issue on this repository. Please include your Android version, the phone model, the Yanky version
(Settings, About), what you did and what happened. If you attach a log, read it first and remove anything personal.

## Licence

Yanky for Android is free software under the GNU General Public License, version 3 or (at your option) any later
version. Copyright (C) 2026 harrison-Fx. See `LICENSE`.

Yanky is built on other free software, including yt-dlp (Unlicense), FFmpeg and others. Their licences are listed in
the app (Settings, About, Open-source licences) and in `THIRD_PARTY_NOTICES.md`.

## Building from source

You need Android Studio (or a JDK 17+) and the Android SDK. The Gradle wrapper is included.

```
./gradlew :app:assembleDebug
```

The download library (youtubedl-android-next) comes from JitPack, and `gradle/verification-metadata.xml` makes
Gradle check every download against a checksum. The engine has its own test suite (no phone needed):

```
./gradlew :testkit:run --args="all"
```

How a release is put together is described in `RELEASING.md`.
