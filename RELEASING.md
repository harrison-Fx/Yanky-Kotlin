# Releasing Yanky

Yanky checks for new versions by reading one file from the newest GitHub release:
`https://github.com/harrison-Fx/Yanky-Kotlin/releases/latest/download/update.json`

Betas are published as ordinary releases (not marked "pre-release"), because GitHub's `latest` skips pre-releases.

## Making a release
1. Raise `versionName` and the versionCode base in `app/build.gradle.kts`. The base is major*10000 + minor*100 + patch (0.0.1 = 1, 0.1.0 = 100, 1.0.0 = 10000); the shipped versionCode is base x 10 + an ABI offset (armeabi-v7a 1, arm64-v8a 2), so a higher version always wins and 32-bit and 64-bit builds of one release can replace each other. Version numbers: X.0.0 major, X.Y.0 new features, X.Y.Z fixes.
2. Build with the release key (always the same key, so installs can update in place) and write the release files: the two APKs, `update.json` and `SHA256SUMS.txt`.
3. Create a GitHub release tagged `v<version>` and upload only those files.

## update.json (format 1)
```json
{
  "format": 1,
  "version": "1.0.1",
  "notes": "What changed, in plain words (max 2000 characters).",
  "apks": {
    "arm64-v8a":   { "url": "https://github.com/harrison-Fx/Yanky-Kotlin/releases/download/v1.0.1/Yanky-1.0.1-64-bit-most-phones.apk",   "sha256": "<64 lowercase hex>", "size": 35568019, "version_code": 100012 },
    "armeabi-v7a": { "url": "https://github.com/harrison-Fx/Yanky-Kotlin/releases/download/v1.0.1/Yanky-1.0.1-32-bit-older-phones.apk", "sha256": "<64 lowercase hex>", "size": 34154053, "version_code": 100011 }
  }
}
```
- At most 64 KB. `version` may contain letters, digits, `.`, `+`, `-` (for example `0.0.1`). `size` at most 300 MB.
- Every URL must be https on github.com (under this repository's `releases/` path), `objects.githubusercontent.com` or `release-assets.githubusercontent.com`.

## What the app does with it
- One check per app start, on an unmetered network, at most once an hour, only if "Check when Yanky starts" is on. It only reads `update.json`.
- Download and Install are separate taps. The file must match `size` and `sha256`, be package `com.yanky.android`, have a higher versionCode, and carry the same signing certificate as the installed app. Android then shows its own install screen.
- The app sends no cookies, account or device id.
