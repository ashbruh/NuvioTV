# Nuvio TV + Yamtrack

This fork adds a [Yamtrack](https://github.com/FuzzyGrim/Yamtrack) tracker to Nuvio TV. It
talks to Yamtrack's own API, so it works with the official Yamtrack image (0.27 or newer) with
`API_ENABLED=True`.

- **Connect:** Settings → Tracking → Yamtrack. Sign in with your Yamtrack API token (Settings →
  Integrations in Yamtrack) or your password. Behind an auth proxy such as Pangolin, let `/api/*`
  through, and for password sign-in also `/accounts/login/` and `/settings/integrations`.
- **What syncs:** episodes and movies you finish, marked watched in Nuvio, and unwatched again.
  Anime from Kitsu, AniDB, MAL or AniList is matched to the anime entry Yamtrack tracks.
- **Install:** in Downloader on your Android TV, open
  `https://github.com/ashbruh/NuvioTV/releases/latest/download/NuvioTV-Yamtrack.apk`. These builds
  are signed with this fork's own key, so uninstall the official Nuvio TV first.
- **Updates:** `yamtrack-follow.yml` checks Nuvio TV's releases every 3 hours, merges each new one
  into the `yamtrack` branch, builds signed APKs and publishes them here as the latest release
  (`<tag>.yamtrack.<n>`). The app's updater follows these releases.

The code lives in `app/src/main/java/com/nuvio/tv/data/yamtrack/`, `YamtrackSettings.kt` and
`core/di/YamtrackModule.kt`, plus small hooks in the tracking provider ids, the tracking settings
screen and the updater's repository owner in `app/build.gradle.kts`.
