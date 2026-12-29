# Saikou Neo source: KickAssAnime

KickAssAnime (kaa.al) source for Saikou Neo: JSON API search, per-language episodes (Japanese with subtitles preferred, English audio as dub), cat-player servers with HLS or DASH manifests and subtitle tracks.

## Add it to Saikou Neo

1. Open **Settings › Sources › Add a source**.
2. Paste the link to this repository's `source.json` from the latest release:

   ```
   <the list link you were given>
   ```

   or the short code from the release notes.
3. Tick **KickAssAnime**, choose **Add**, then **Check**.

Built from the Saikou Neo extension template (API version 5). Run **Actions › Release** to publish a new version after raising `source.version` in `gradle.properties` and adding a section to `CHANGELOG.md`.
