# Anizm: poster and TV artwork work (v59–v62, 2026-11-29/30)

Notes from the session that added TV artwork, so the next session (any account) can continue.

## The problem

On the Android box, CloudStream's **TV home header** (top banner) was very pixelated.

- The TV header is a full-width strip, about 1920×800 on a 1080p box, cropped near the top
  (`home_scroll_view_tv.xml`: `PercentageCropImageView`, `cropYCenterOffsetPct 0.20`).
- CloudStream fills it with `backgroundPosterUrl ?: posterUrl` from our `load()`
  (`HomeScrollAdapter.kt`). It picks 3 random home-page items, plus one more per swipe
  (`HomeViewModel.updatePreviewResponses`).
- Anizm has no wide images (only the "Öne Çıkanlar" slider), so the header stretched the
  portrait cover about 8×.
- The phone header is different: tall, 500dp, center-cropped. That's why v42 removed v41's wide
  backgrounds. Phones stay as they are.

## What was measured

**Site covers**
- `/storage/pcovers/<id>.webp` and `<id>l.webp` are both about **230×325 and usually identical**
  (25 of 25 sampled; Frieren too). The "425×600" in `AnizmParser.kt`'s comment is out of date.
- No bigger variants exist (`xl`, `o`, `orig`, `jpg`/`png`/`avif`: all 404).
- The CDN sends `cache-control: max-age=31536000, immutable`, and CloudStream caches images, so
  posters aren't downloaded again.

**Portrait poster sources** (only relevant for the phone layout; not built)
- AniList `extraLarge` is 460×650.
- Kitsu `original` is usually the same image as AniList. It's huge for a few titles (up to 4K,
  5 MB) and smaller for some. Its search picked the wrong show for 3 of 30 titles.
- AniList's rate limit was **30 requests a minute** (degraded), counted **per title even in a
  batched GraphQL query**, and shared with CloudStream's own AniList sync. One title that isn't
  found makes a batched query return 404, though the other results are still in the answer.

**Wide backdrops** (what the TV header needs), 30 home-page titles:

| Source | Backdrops | Notes |
|---|---|---|
| TMDB (free key) | **26–27/30**, most 3840×2160, all textless | logos 24/30. `/search/multi` matches romaji titles. |
| ani.zip (`/mappings?anilist_id=`) | 15/30, 1920×1080 (TVDB fanart) | no key; also gives TMDB/TVDB/IMDb ids |
| AniList `bannerImage` | 17/30, but 1900×400 | too thin for the TV strip |
| Kitsu `coverImage` | about 20% (v41's survey) | 1920×640 |
| TVDB episode screenshots | via ani.zip | only 640×360 |
| fanart.tv | not measured | needs its own key, needs TVDB ids; the site blocks scripts |

## What was built

- **v59 (#47)**: `AnizmArt.kt` (pure matching and choosing, unit-tested in `UnitCheck.kt`) and
  `AnizmArtwork.kt` (requests, saving, TV detection).
  - In `load()`, on TV only, when the anime has no slider banner, it sets `backgroundPosterUrl`
    and `logoUrl`:
    1. TMDB search (title → title without season markers → English name), Animation genre only.
       A name match wins, otherwise TMDB's top result. Year rule: a series may have started
       earlier, a movie must be within ±1.
    2. TMDB images: textless backdrop first; `original` if the screen is wider than 1400px,
       otherwise `w1280`.
    3. Fallback: AniList (exact name match, as in v41) → ani.zip → TVDB fanart, or ani.zip's
       TMDB id → TMDB images.
  - Saved per anime slug: found art 30 days, "nothing found" 3 days. Lookups that failed aren't
    saved. 7s cap; one lookup serves loads of the same anime that run at the same time.
  - Settings → "Artwork (TV)": an on/off switch and a TMDB key (v3 key or v4 token). "Defaults"
    keeps the key; "Clear saved data" clears the art.
  - The site check has a "TV artwork" step.
- **v60 (#48)**: no Japanese (kana) title logos; ani.zip logos dropped (their language is
  unknown). Saved art moved to a new name.
- **v61 (#49)**: logos are English first (TMDB files romaji under English), then Turkish, never
  Japanese. Saved art store is now `art3`.
- **v62 (#50)**: emulator layout behaves like TV. CloudStream's
  `Globals.isLayout(TV or EMULATOR)` is used first. The fallback reads CloudStream's
  `app_layout_key` setting (1 TV, 2 emulator, 0 phone), then Android's TV mode.

The user confirmed on the box that v59 works (sharp backdrops) and asked for the logo and
emulator changes.

## How this repo is worked on (the owner's preferences)

- Squash-merge straight away as "Anizm NN (#PR)", let `build.yml` on master build and publish,
  and the owner tests on the box. No separate PR-check workflow.
- Unit checks: `AnizmProvider/tools/check-units.sh` (they also run in CI before the build).
  The and-code dev environment **can't run a JVM** (W^X: "Failed to mark memory page as
  executable"), so Kotlin is only compiled in CI.

## Possible next steps (not done)

- Phone layout: sharper portrait posters (AniList 460px / Kitsu) in `load()` only, if wanted.
- Update the out-of-date "425x600" comment in `AnizmParser.kt` (`largeCover` rarely changes
  anything now).
- fanart.tv as an optional second key, if TMDB lacks something.
