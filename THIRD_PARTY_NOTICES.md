# Third-party notices

Yanky for Android: Copyright (C) 2026 harrison-Fx.

Yanky for Android is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version (SPDX: GPL-3.0-or-later). It comes with NO WARRANTY. The full text is in the file LICENSE and inside the app (Settings > Open-source licences).

Yanky bundles or runs the software below. Each part keeps its own licence, and its own copyright holders. Items marked (check) are components whose exact version or notice text was not verified when this list was made. The complete corresponding source of each release is described under "Source code".

## Source code
- Yanky: https://github.com/harrison-Fx/Yanky-Kotlin (tag of this release)
- youtubedl-android-next 1.5.0 and its native build scripts: https://github.com/hussain-najeb/youtubedl-android-next
- ffmpeg 9.0.2: https://ffmpeg.org/releases/ (source tarball) and the build recipe above
- Aria2-Next 3.0.10: https://github.com/AnInsomniacy/aria2-next
- mutagen 1.48.1: https://github.com/quodlibet/mutagen
- Copies of these source archives are attached to the release page of this project, so the source stays available even if an upstream address changes.

## Download engine
| Component | Version | Licence | Home |
|---|---|---|---|
| youtubedl-android-next | 1.5.0 | GPL-3.0 | https://github.com/hussain-najeb/youtubedl-android-next |
| (forked from) youtubedl-android by yausername | | GPL-3.0 | https://github.com/yausername/youtubedl-android |
| yt-dlp | 2026.11.04.232659 (updated by the app at run time) | Unlicense | https://github.com/yt-dlp/yt-dlp |
| yt-dlp-ejs (with meriyah and astring) | 0.8.0 | Unlicense (meriyah: ISC (check), astring: MIT (check)) | https://github.com/yt-dlp/ejs |
| QuickJS-ng | 0.18.0 | MIT | https://github.com/quickjs-ng/quickjs |
| Python | 3.14.10 | PSF-2.0 | https://www.python.org |
| Aria2-Next | 3.0.10 | GPL-2.0 (with OpenSSL linking exception) | https://github.com/AnInsomniacy/aria2-next |

## Media
| Component | Version | Licence | Home |
|---|---|---|---|
| FFmpeg (ffmpeg, ffprobe and libav* libraries; built with --enable-gpl and version 3) | 9.0.2 | GPL-3.0-or-later as built | https://ffmpeg.org |
| x264 | (check) | GPL-2.0-or-later | https://www.videolan.org/developers/x264.html |
| x265 | (check) | GPL-2.0-or-later | https://www.videolan.org/developers/x265.html |
| LAME (libmp3lame) | (check) | LGPL-2.0-or-later | https://lame.sourceforge.io |
| Opus | (check) | BSD-3-Clause (check) | https://opus-codec.org |
| libvpx | (check) | BSD-3-Clause | https://www.webmproject.org |
| libwebp | (check) | BSD-3-Clause | https://www.webmproject.org |
| dav1d | (check) | BSD-2-Clause | https://code.videolan.org/videolan/dav1d |
| libxml2 | (check) | MIT | https://gitlab.gnome.org/GNOME/libxml2 |
| Mbed TLS | (check) | Apache-2.0 OR GPL-2.0-or-later | https://github.com/Mbed-TLS/mbedtls |

## Python packages and C libraries inside the bundled Python
| Component | Version | Licence |
|---|---|---|
| curl_cffi | 0.17.0 | MIT |
| curl-impersonate (fork by hussain-najeb) | (check) | MIT (its bundled libraries: check) |
| cffi | 2.1.1 | MIT-0 |
| certifi | 2026.10.23 | MPL-2.0 |
| mutagen | 1.48.1 | GPL-2.0-or-later |
| OpenSSL | 3.x | Apache-2.0 |
| SQLite | 3.54.1 | Public domain |
| expat | 2.x | MIT |
| XZ Utils (liblzma) | 5.8.4 | 0BSD / public domain |
| bzip2 | 1.0.8 | bzip2 licence |
| zlib | 1.x | zlib licence |
| libffi | 3.x | MIT |
| Termux support libraries (libandroid-support, posix-semaphore) | (check) | (check) |

## Android and Kotlin libraries
Apache License 2.0: Kotlin standard library and kotlinx-coroutines (JetBrains), AndroidX (core, core-ktx, annotation, collection, concurrent-futures, interpolator, lifecycle, profileinstaller, startup, tracing, versionedparcelable, arch.core), Jackson (databind, core, annotations) 2.23, Apache Commons (io, codec, compress, lang3), Guava listenablefuture, jspecify. XZ for Java 1.10 (0BSD / public domain). (check each POM's licence field before release.)

## Full licence texts
GPL-3.0, GPL-2.0, LGPL-2.1, Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, MPL-2.0, PSF-2.0, Unlicense: to be shipped as text files in the app assets and in the release (to be added when the notice list is final).
