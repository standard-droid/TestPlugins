# Anizm on the Android box: live test plan (v58)

A checklist for a Claude session with Remote Control to the tester's computer, `adb` to their Android TV
box, and a Chrome that has passed anizm.net's Cloudflare check. Work through it in order, record each
result in the table at the end, fix what fails, and ship the fix as the next "Anizm NN" PR (squash-merged,
title and body "Anizm NN", like the earlier ones).

What is being tested:

- **v57/v58, Aincrad:** the video and audio playlists are served from the plugin's local server
  (`LocalHlsServer.Renewal`). Each segment request is redirected to the host, so the video goes straight
  to the player. A repeat request for the same segment within 8 s counts as the player's retry after a
  failed download. A repeat within 1.5 s waits up to 3 s for a fresh `getVideo` link; a later one is
  answered at once and renewed in the background. If a renewal brings a new session cookie, segments
  pass through the local server with it. This fixes "endless loading partway through an episode until I
  refresh links" (Fool Night E2, Aincrad, 2026-11-28; the box's auto frame rate kept switching).
- **v58, test switch:** "Test: simulate an expired Aincrad link" breaks the next Aincrad link 90 s into
  playback, until the first renewal. It turns itself off when the renewal runs.
- **v57, Drive "Original":** played through the local server (`LocalHlsServer.serveFile`). Each player
  request is checked to be real video. Google's HTML pages are logged and the link is resolved once more.
  Uploads in a container the player can't open are no longer listed. This fixes a 3003 "container
  unsupported" error.

The tester only needs to watch the screen and say what they see. Everything else (input, timing,
screenshots, logs) can be done over adb.

## 0. Setup

Run these on the tester's computer through Remote Control.

```bash
adb devices                                   # the box must be listed as "device"
adb shell getprop ro.product.model            # note the model
adb shell getprop ro.build.version.release    # and the Android version
adb shell pm list packages | grep -i cloudstream   # which CloudStream build: stable / prerelease / debug
```

Set `PKG` to the package that is listed (`com.lagradost.cloudstream3`, `….prerelease` or `….prerelease.debug`).

Start the log capture first, in the background, and keep it running for the whole session. All plugin
lines use the tag `Anizm`. ExoPlayer errors and display-mode switches come from other tags, so capture
everything to a file and filter it afterwards.

```bash
mkdir -p anizm-test && cd anizm-test
adb logcat -c
adb logcat -v time > logcat-full.txt &        # whole log, for ExoPlayer and display-mode lines
adb logcat -v time -s Anizm > anizm.txt &     # the plugin's own lines
```

Useful during the tests:

```bash
adb exec-out screencap -p > shot-$(date +%H%M%S).png    # what's on screen (a buffering spinner, an error)
adb shell input keyevent KEYCODE_DPAD_LEFT              # rewind in CloudStream's TV player (one step, usually 10 s)
adb shell input keyevent KEYCODE_DPAD_RIGHT             # forward
adb shell input keyevent KEYCODE_MEDIA_PLAY_PAUSE
adb shell input keyevent KEYCODE_BACK
adb shell dumpsys media_session | grep -iE "state=|position" # playback state and position, if CloudStream publishes a media session
adb shell top -b -n 1 | grep -i cloudstream             # CPU and memory of the app
grep -iE "ExoPlayerImplInternal|Playback error|HttpDataSource|InvalidResponseCode|UnrecognizedInputFormat" logcat-full.txt | tail
grep -iE "display ?mode|setFrameRate|preferredDisplayMode|refresh ?rate|AFR" logcat-full.txt | tail   # frame-rate switches (wording is device-specific)
```

Before the first test, look at a few lines of `logcat-full.txt` captured while playing anything. Note
which tag and wording this box uses for display-mode (frame-rate) switches, so later switches can be
counted from the log rather than only by eye.

Plugin log lines are redacted (tokens shortened, cookies by name only). That's enough to follow what
happens. For real addresses, use Chrome (section 6).

### 0.1 Version check

- In CloudStream, Settings → Extensions: Anizm must show version 58. Take a screenshot.
- In Anizm's settings, the "Test: simulate an expired Aincrad link" switch must exist. Only v58 has it.
- If it's older, update the repository in CloudStream and restart the app (force-stop:
  `adb shell am force-stop $PKG`) before going on.
- Note the current Anizm settings (screenshot). The plan expects the defaults: "always play the best
  quality" on, "also list the original uploaded file" on, sizes on.

## 1. Aincrad baseline (no test switch)

1. Open Fool Night, episode 2, and load the links.
2. Expected in `anizm.txt`, in this order:
   - `aincrad: hls=… source=true …`
   - `aincrad: probe … http 200 … starts '#EXTM3U'`
   - `aincrad: 2 playlist(s) on the local server (v1080, audio); a failed segment gets a fresh link`
   - `aincrad: locked to 1080p (…)`
3. Note how the Aincrad link is named in the link list (quality and size). Compare with v56 if known.
4. Play it for 3 minutes.
   - Pass: it starts as fast as before, plays with no buffering, and no `hls-proxy:` lines about renewals
     or segments appear.
   - Record the time from pressing play to the first picture, and the CPU use of CloudStream (two `top`
     readings, 30 s apart).
5. Back out and open the same episode again. The Aincrad link must be listed once, not twice, and play.

## 2. Simulated expiry, best quality locked (default)

1. Turn on "Test: simulate an expired Aincrad link" and save.
2. Load Fool Night E2 and play from the start. Expected at load time:
   `aincrad: test: this link will be broken on purpose 90 s into playback, to try the renewal`.
3. At about 90 s, expected in order:
   - `hls-proxy: test: simulating an expired link from now on (until the next renewal)`
   - `hls-proxy: segment N of v1080 asked for again after 0.x s (the player's retry …), … — fetching a fresh link`
     (or `… of audio …`)
   - `aincrad: hls=…` (the fresh getVideo)
   - `hls-proxy: renewal #1: … — the link is the same, so the failure is on the host's side`. The
     simulation only changes addresses inside the plugin, so the fresh link is the same one. That's
     expected here.
4. Watch the player (tester and screenshots every few seconds around 1:30 to 2:00):
   - **Pass:** at most a short buffer (a few seconds), then it carries on by itself. No error message, no
     frame-rate switching (none counted in the log either).
   - **Fail:** an endless spinner, an error dialog, or repeated frame-rate switches. Collect the
     ExoPlayer lines from `logcat-full.txt` for the minute around it.
5. Check that the switch has turned itself off in Anizm's settings.
6. Measure: the time from the first `asked for again` line to the next segment request that succeeded.
   ExoPlayer lines or a playback position that moves again both show it. Also record how long the
   renewal took (the time between `fetching a fresh link` and `renewal #1`).
7. If it failed because the player gave up before the renewal finished (its retries ran out within ~3 s),
   the waiting time or the window needs changing. See section 9.

## 3. Simulated expiry, automatic quality (more than one variant)

1. Turn "Aincrad: always play the best quality" **off**, turn the test switch on, and save.
2. Play Fool Night E2 again. With several qualities, the player may switch to another quality when a
   segment fails instead of retrying the same one. The renewal treats every video quality's segment N
   as the same position, so this should still be caught.
3. Same expectations and checks as in section 2. Note which renditions appear in the `asked for again`
   lines.
4. Turn "always play the best quality" back **on** afterwards.

## 4. Rewinding and seeking (no false renewals, no pauses)

Play Fool Night E2 (test switch off) for at least 3 minutes first, so that segments have been fetched
well before. Then, with screenshots or position readings after each step, and with
`grep -n "asked for again\|renewal" anizm.txt` after each step:

| Step | Action | Expected |
|---|---|---|
| 4.1 | rewind once (10 s) | resumes like any seek; no `asked for again` line |
| 4.2 | rewind 3 times quickly | resumes; at most an `asked for again after ≥1.5 s` line, with playback not held up |
| 4.3 | rewind 30 s (3 steps, 2 s apart) | as 4.2 |
| 4.4 | forward 2 min, then straight back 2 min | resumes on both; any renewal is in the background |
| 4.5 | scrub back and forth for 20 s, then let it play | settles and plays; at most one renewal (once a minute) |
| 4.6 | pause 2 min, resume | resumes at once; no renewal |

For each step, record the time from the key press to the picture moving again. Compare with the same
steps on another source (Beta Player or a Drive stream), which has no renewal. Pass: no step on Aincrad
is noticeably slower than on the other source, and no step ends in a stuck spinner.

## 5. The real failure

This is the case the fix is for. It is not guaranteed to happen, so give it time and run it in the
background of the other tests where possible.

1. **Full episode:** play Fool Night E2 (test switch off) from start to finish without touching it. Pass:
   it reaches the end. Look for any `asked for again` / `renewal` / `segment … ->` lines and note when
   they came (minutes into playback, minutes after the links were loaded).
2. **Old links:** load the episode's links, leave the link list open (or the player paused at 0:00) for
   35 minutes, then play. This is past the plugin's 30-minute getVideo cache and past whatever lifetime
   the links have. Pass: it plays, either directly or after one renewal.
3. **Long pause mid-episode:** play 5 minutes, pause for 40 minutes, resume. Same pass criterion.
4. If a real failure shows up, the `renewal #` line tells which case it was:
   - `N playlist(s) with new segment addresses`: the segment addresses expire. The redirect is enough.
   - `new session cookie, so segments now pass through here with it`: the session cookie expires.
     Segments are now relayed. Check that playback stays smooth and that CloudStream's CPU stays
     reasonable (`top`).
   - `the link is the same, so the failure is on the host's side`: neither changed. Look at the
     ExoPlayer lines for the HTTP status, and look in Chrome (section 6).

## 6. What actually expires (Chrome)

Use the Chrome on the tester's computer, which has passed Cloudflare.

1. Open Fool Night E2 on anizm.net and choose the Aincrad source. Find the player frame's address
   (`anizmplayer.com/video/<hash>`, or another FirePlayer domain).
2. In the network panel (or by reading the requests the page makes), record:
   - the `getVideo` answer: the fields, and any `expires=`, `md5=` or token;
   - `master.txt` and the `/m3/v1.<token>` playlists: whether their addresses carry signatures or
     expiries;
   - a segment address: host (`anz-gth…`), path, query (signature? expiry timestamp?), and the response
     headers (`Cache-Control`, `Expires`, `Set-Cookie`);
   - the cookies the player page and getVideo set, and their lifetimes.
3. Measure lifetimes: note when the page was loaded, then re-open the same segment address in a new tab
   20, 40 and 60 minutes later (or re-request it the way the page does). Record when it stops working
   and what it answers then (403? 410? 200 "security error"?).
4. Decision:
   - If links expire at a fixed, readable time (an `expires=` timestamp or a known lifetime), add a
     *proactive* renewal a few minutes before that time, in the background, so the player never sees a
     failure. Keep the retry-based renewal as a fallback.
   - If they don't expire but hosts go bad, the retry-based renewal is the right design. Consider
     renewing straight away when a segment fails in relay mode (it already does) and logging the host.
5. Don't paste full signed addresses or cookie values into PR text or commit messages.

## 7. Drive "Original"

1. Find the Drive source that gave 3003 before (ask the tester which anime, episode and fansub), and load
   its links.
2. Expected in `anizm.txt`:
   - `gdrive: streaming 1080p …, 720p … for <id>` (Google's own streams)
   - then either `gdrive: second request ok (http 206, …, mkv|mp4|…, magic …)`, with an "… Original …"
     link listed;
   - or `gdrive: original file of <id> is not a video container the player can open (… magic …) — not
     listed`. Record the magic bytes: they say what the upload really is;
   - or `… no original-file link …` / quota lines.
3. If listed, play the Original:
   - Expected: `drive-proxy: original file streaming (http 206, …, bytes 0-…/<size>)`. Pass: it plays, with
     no 3003.
   - Seek to 50 % and to 90 %, then rewind 10 s. Each seek is a new ranged request through the local
     server. Pass: each resumes within a few seconds.
   - Play 5 minutes. Pause 10 minutes, resume.
   - Any `drive-proxy: the player's request (…) got http …` line shows what Google sent instead of the
     video. Record it in full (it's redacted). If it's followed by `retrying with a freshly resolved
     link`, check whether playback recovered.
4. Play one of Google's own Drive streams (1080p) for a minute. It must play as before (direct, no
   `drive-proxy` lines).
5. Turn off "Google Drive: also list the original uploaded file", reload, and check that the Original is
   gone and the streams remain. Turn it back on.

## 8. Other checks

1. **Other sources still play (regression):** Beta Player, a Sistenn-type source and one sniffed source,
   2 minutes each, with one seek each.
2. **App in the background:** while an Aincrad episode plays, press Home, wait 5 minutes, and return to
   CloudStream.
   - Pass: it resumes, or the episode reopens and plays.
   - Look for `hls-proxy: listening on …` appearing again. That means the process was restarted; in that
     case, check the link still plays after reopening.
3. **Many episodes:** open the links of 10 to 15 different Aincrad episodes in a row (no need to play
   them), then go back to the first and play it. Pass: it plays. The local server keeps up to 96
   playlists and checks that a reused address is still served.
4. **Downloads (known limit):** an Aincrad download is not expected to work (CloudStream can't mux split
   audio). Just note what happens; don't spend time on it.
5. **Casting:** only if the tester has a cast device. Aincrad and the Drive Original then use direct links,
   with no local server and no renewal. Check that they're listed and start.
6. **Performance summary:** CloudStream's CPU and memory (`top`) during Aincrad playback, the Drive
   Original and a Beta stream. Note anything clearly higher for the local-server paths.

## 9. If something fails

- **The player gives up before the renewal is done** (section 2 or 3 ends in an error after ~3 s):
  - Check how long the renewal took (log timestamps).
  - Options: wait longer for a repeat within 1.5 s (`LocalHlsServer.Renewal.onRequest`, now 3 s); skip
    the player-page warm-up in `aincradGetVideo` during a renewal; or renew proactively (section 6).
  - Also check whether CloudStream reopens the stream after a player error. If it does, the next attempt
    picks up the fresh link anyway.
- **False renewals while rewinding** (section 4): see whether the repeat came within 1.5 s (then it waited)
  or later (background). Narrow the window (`retryWindowMs`, now 8 s) or the 1.5 s threshold, using the
  gaps measured in section 4.
- **Endless spinner with frame-rate switching again:** collect the ExoPlayer lines.
  - If segments are answered 200 with a text body ("security error"), a redirect can't help. Use relay
    mode, which reads the body.
  - If it's 403 with the same address after renewal, it's the cookie or headers. Compare them with
    Chrome (section 6).
- **Drive Original still 3003:** read the `drive-proxy:` line for that request. A Google page title tells
  the reason (quota, virus-scan warning, sign-in). A container not in `Hls.containerOf` that ExoPlayer
  can play (seen from the magic bytes) means adding it there.
- After a fix:
  - run `AnizmProvider/tools/check-units.sh`;
  - build with `./gradlew AnizmProvider:make`;
  - check `AnizmProvider/tools/method-sizes.sh AnizmProvider/build/AnizmProvider.cs3`;
  - bump `version` in `AnizmProvider/build.gradle.kts`;
  - ship it, then repeat the failed section on the box once CloudStream has the new version.

## Results

| # | Test | Result | Notes (times, log lines, screenshots) |
|---|---|---|---|
| 0.1 | Version 58 on the box | | |
| 1 | Aincrad baseline | | start time, CPU |
| 2 | Simulated expiry, locked | | stall length, renewal time, frame-rate switches |
| 3 | Simulated expiry, automatic quality | | |
| 4.1–4.6 | Rewind and seek | | per-step resume times vs other source |
| 5.1 | Full episode | | |
| 5.2 | Links 35 min old | | |
| 5.3 | 40 min pause | | |
| 6 | What expires (Chrome) | | lifetimes, decision |
| 7 | Drive Original | | magic, seeks, any Google page |
| 8.1–8.6 | Other checks | | |
