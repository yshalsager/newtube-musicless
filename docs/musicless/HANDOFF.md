# NewTube Musicless: handoff

Everything someone taking over this fork needs: what it is, how music removal works, how the fork
build differs from NewTube, how releases are made, and how to keep up with NewTube.
For the prototype's history (rounds 1–5, measurements, dead ends) see [FEASIBILITY.md](FEASIBILITY.md).

## What the fork is

- **Repo:** [yshalsager/newtube-musicless](https://github.com/yshalsager/newtube-musicless), a GitHub
  fork of [aleixrodriala/newtube](https://github.com/aleixrodriala/newtube). The work lives on the
  branch `musicless` (the default); `main` is NewTube's.
- **What it adds:** on-device music removal ("Musicless"), for YouTube, downloads and the phone's
  own files ("Save without music" copies), skip silence, subtitle files, "Cover people" (pixelating
  people and indecent scenes in videos and pictures; see [docs/modesty/README.md](../modesty/README.md)),
  a separate app identity,
  defaults for a Muslim audience, a full Arabic translation, an Arabic landing page, and its own
  release/update/announce pipeline.
- **What it doesn't change:** everything else is NewTube (phone UI, player, downloads) on top of
  SmartTube (YouTube engine, sign-in, SponsorBlock/DeArrow/RYD). Bugs there belong upstream.

## How music removal works

Code: `smarttubetv/src/stmobile/java/com/newtube/mobile/player/Musicless*.java`;
tests: `smarttubetv/src/test/java/com/newtube/mobile/player/Musicless*Test.java`.

```
ExoPlayer audio decoder
  -> MusiclessAudioSink  (wraps Media3's DefaultAudioSink)
       -> MusiclessAudioProcessor  (buffers PCM into windows, runs one worker)
            -> MusiclessDsp  (STFT -> spectrogram, mask, inverse STFT)
            -> MusiclessModelHolder  (ONNX Runtime sessions: vocals + accompaniment)
       <- separated voices, timestamped
  -> AudioTrack
```

| Class | Job |
|:--|:--|
| `MusiclessPrefs` | SharedPreferences `newtube_musicless`: `remove_music` (off in NewTube, on by default in the fork build) and `skip_silence` (off by default). |
| `MusiclessModels` | Downloads `vocals.onnx.gz` and `accompaniment.onnx.gz` from the `musicless-models-v1` release, checks SHA-256, keeps them in `noBackupFilesDir/musicless/`. Started at app launch when the switch is on. A second instance (`ModestyFilter.models`, label "Cover models") downloads Cover people's four models from the same release into `noBackupFilesDir/modesty/`. |
| `MusiclessModelHolder` | Loads both ONNX sessions on one process-wide thread; all inference and disposal run there. |
| `MusiclessAudioProcessor` | Collects 44.1 kHz stereo PCM into windows and hands them to the worker. Windows ramp 64 → 128 → 256 → 512 frames (1.5 s → 12 s, 1024-sample hop, 2048-sample overlap), so the first audio is ready quickly; it resets on seek. At most two windows are queued ahead. |
| `MusiclessDsp` | Spleeter's STFT/ISTFT and the voice mask `v / (v + 2a)`, ported from ieasybooks/musicless. The processor's worker keeps only the full-size (512-frame) one between windows; the small ramp sizes are built per use (~22 MB saved). |
| `MusiclessAudioSink` | Feeds the processor outside Media3's synchronous loop, writes finished voices to the AudioTrack (also from `hasPendingData()`, so they play even when no new input arrives), and reports a **hold** while voices aren't ready. Voices go to `DefaultAudioSink` in 20 ms slices (`SLICE_BYTES`): its `SilenceSkippingAudioProcessor` rescans all remaining input per ~10 ms step, so a whole 12 s window froze playback for seconds with skip silence on. |
| `MusiclessHold` | Tells the player screen about holds; it shows "Preparing voices…" and keeps the clock from running ahead. A 100 ms debounce ignores short AudioTrack gaps. |
| `MusiclessFile` | Re-encodes a download's audio (or a phone file's "Save without music" copy) before it is saved (`DownloadJob.processAudio`): decode → an `AudioProcessingPipeline` of `MusiclessAudioProcessor` (music removal) and/or Media3's `SilenceSkippingAudioProcessor` (skip silence, the player's defaults) → AAC, then NewTube's muxer joins it with the video. Fails the download ("Couldn't remove the music", or "Couldn't process the audio" when only skipping silence) rather than save a silent file or one with music. While a video is open it only feeds the model when the model thread is idle. |
| `MusiclessDownloadGate` | Pauses playback while the model downloads, without losing the user's play/pause choice. |

Where it plugs into the app:

- `Media3PlayerInitializer.buildAudioSink` builds `MusiclessAudioSink` when the switch is on. The
  sink is part of the player, so changing the switch **restarts the engine**
  (`MobilePlaybackActivity.restartEngine`): from Settings on resume, or from the player's gear menu
  row "Remove music" (`openPlayerMenu`).
- `MobileMainApplication.onCreate` starts the model download at launch when the switch is on.
- Skip silence: `Media3PlayerController.setPlayer` applies `ExoPlayer.setSkipSilenceEnabled` from
  `MusiclessPrefs`; the gear menu row "Skip silence" calls `setSkipSilence` (no engine restart). Media3
  skips silence inside `DefaultAudioSink`, i.e. after music removal, so music-only parts are skipped
  too. It only works for PCM16 output without tunnelling, which the Musicless sink always uses.
  It stays off on live streams (`Media3PlayerController.applySkipSilence`, re-checked on every
  timeline change): skipping runs into the live edge, and with music removal each music-only
  stretch is silence, so every window then waits for audio not yet broadcast.
- Downloads: `DownloadJob` runs `MusiclessFile` when the switch is on and marks the item
  `voicesOnly`. Playing such a file, `Media3PlayerController.openUrlList` sets
  `MusiclessAudioSink.voicesOnlySource`, and the processor passes the audio through without the model;
  every other source resets it, so it is separated as usual. Downloads made with the switch off (or
  before this) keep their music.
- Audio without silence: the download sheet (`DownloadPicker`) has a "Skip silence" switch under the
  rungs, starting from the player's setting; it applies to "Audio only" and sets
  `DownloadItem.skipSilence` (persisted). The file is named "… (no silence)", and it is a separate
  copy: `findDone`/`retirePreviousCopies` match on `skipSilence`, so it doesn't replace (or count as)
  the normal audio download. Progress reads "Skipping silence" when no music is removed.
- Part of a video: the sheet's "Part of the video" row asks From/To (`ClipTime`; From starts at the
  player's position) and sets `DownloadItem.clipStartMs/clipEndMs` (persisted). YouTube's DASH
  parts are ftyp, moov, one `sidx`, then chunks that each start on a keyframe, so `DownloadJob`
  fetches the index (`MediaFormat.getIndex()`), and `DashIndex.run` picks the chunks from the one
  holding From to the one holding To; the part file is the header plus those chunks, fetched with
  a byte offset. The sheet shows that real size (`DownloadPicker.measureClip`). Without a usable
  index (itag 18, OTF, no `sidx`) it fetches the whole parts. Either way `DownloadJob.cut` trims
  with `MusiclessFile.Source.window`: Android's extractor ignores `tfdt`, so each part restarts at
  0 and the run's start time (its origin) maps it back. The clip starts on the keyframe at or
  before From (`MediaMuxHelper.keyframeAtOrBefore`), the audio from the same moment, and music
  removal and skip silence then process only the clip. Files are named "… (12.30–18.00)" and are
  separate copies (`findDone` skips clips).
- Audio only: one row per AAC itag (`DownloadOptions.pickAudioRungs`: 48 kbps, ~128 kbps ...) in
  the language `pickAudio` takes, with its bitrate; "already downloaded" matches the itag, and a
  finished copy replaces the other bitrate's, as a video quality does. Videos mux the best track.
  Opus (webm) isn't offered: the muxer writes MP4.
- Playlists: any playlist card with a playlist id (`VideoDownloads.playlistIdOf`: its playlistId,
  or a search lockup's "VL" browse id) has "Download playlist" instead of "Download", handled by
  `PlaylistDownloadPicker`; a Mix ("RD…") has no playlist page and keeps the video's Download. It
  loads the playlist's browse page (`getChannelObserve("VL" + id)`, the page a playlist opens)
  and its next pages (`continueGroupObserve`; at most 500); use `firstElement().blockingGet()`,
  since RxJava 3's `blockingFirst(null)` throws. It offers
  "Up to 1080p/720p/480p/360p", "Audio only", the skip silence switch and "Calculate size" (one
  format lookup per video). Each video not already downloaded becomes a `DownloadItem.forPlaylist`
  with no itags: its job picks the rung when it starts (`DownloadOptions.pick`, the tallest at or
  below the height, from fresh formats, since queued links expire), before it decides which parts
  to fetch. Files go in `Movies|Music/NewTube/<playlist>` (`DownloadItem.folder`); the service
  runs one job at a time, and the notification shows "<playlist> · 3 of 25" (`batch`).

### Phone files

Code: `smarttubetv/src/stmobile/java/com/newtube/mobile/localmedia/`.

- `OpenMediaActivity` receives "Open with" (VIEW) intents; the in-app picker uses
  `ACTION_OPEN_DOCUMENT`. `LocalMedia.play` turns the screen-bound read grant into an app-wide one
  (`grantUriPermission` to the own package, lasts until reboot) because the player screen opens and
  seeks the file later.
- Each file resumes from its own position (`common/.../misc/LocalPositions`, prefs `local_positions`).
- "Save without music" (`MobilePlaybackActivity.saveWithoutMusic`) enqueues
  `DownloadItem.fromPhone`; for an audio file it first offers "Save without music" or "Save without
  music and silence" (`skipSilence`); `DownloadJob.savePhoneFile` separates it even with the playback switch
  off and writes the copy to Movies/NewTube (Music/NewTube for audio). The copy is marked voices-only,
  so it isn't offered "Save without music" again.
- `SubtitleFile` adds an SRT/VTT/ASS/TTML file to a download or phone file and detects old Arabic
  encodings.

### Android 7.0

- Its CA store lacks ISRG Root X1, which signs GitHub's download hosts: `res/xml/network_security_config.xml`
  trusts the bundled `res/raw/isrg_root_x1.pem` for `githubusercontent.com` (the model and update
  downloads).
- Its `MediaMuxer.release()` re-throws a failed `stop()`; `MusiclessFile` keeps the original error.
- It can't seek in a fragmented part (it lands on the first sample), so clip code walks forward to
  the keyframe. Its `MediaMuxer` refuses video with B-frames ("do not support out of order
  frames"), so video downloads of such streams fail there; `ClipCutTest` uses a video without them.
- Test it on the `x86` APK: the emulator's Android 7 image installs the universal one slowly.

Known behaviour and limits:

- All voices are kept, singing included. Percussion (daff) is mostly removed.
- On the x86_64 emulator, timing is too noisy for A/B tests; measure on a real phone. When testing
  "Open with" through `adb shell am start --grant-read-uri-permission`, don't run `adb root`: a
  grant from a root shell doesn't stick and playback fails with "has no access". The logcat
  tag `Musicless` prints `Window pipeline ms=… frames=…` per window.
- One short stall (≈0.5 s on the emulator) can happen right after start if input arrives slower
  than ~4× real time; marked with a `shortcut:` comment in `MusiclessAudioProcessor`.
- Live streams: tested on a public live HLS/DASH stream (one instrumented run, no errors). Expect
  one "Preparing voices…" in the first ~20 s when the player starts close to the live edge (it
  needs up to 12 s of audio ahead for a full window); after that it plays steadily, a few seconds
  further behind live. Skip silence is off for live (above).

### The models

- Source: Deezer Spleeter 2-stem, as exported to ONNX by k2-fsa/sherpa-onnx
  (`sherpa-onnx-spleeter-2stems.tar.bz2`).
- `tools/musicless/prepare_models.py ORIGINAL_DIR` makes the frame dimension symbolic and stores
  weights as fp16 (arithmetic stays fp32), writing gzip files + `SHA256SUMS` to
  `tools/musicless/dist`. Output hashes (decompressed) are pinned in `MusiclessModels.HASHES` and in
  `smarttubetv/src/stmobile/assets/musicless/NOTICE.txt`.
- They're hosted as assets of the **pre-release** `musicless-models-v1` (pre-release so it never
  becomes "latest" and hides the app releases). A new model needs a new tag (e.g.
  `musicless-models-v2`), new hashes in `MusiclessModels`, and the new URL in `MODELS_URL` of the
  release workflow. A new tag must also carry Cover people's four `.onnx.gz` files, which live
  there too (hashes in `ModestyFilter.HASHES`; `SHA256SUMS` lists all six).
- Runtime: ONNX Runtime (`onnxruntime-android:1.32.0`, ~36 MB arm64 native library). LiteRT
  (TensorFlow Lite) was tried as a smaller one (4.3 MB) and rejected: on a Galaxy A52s it took
  ~1910 ms per 512-frame window against ~710 ms, with twice the memory (see
  [FEASIBILITY.md](FEASIBILITY.md#round-6-runtime-size-litert-rejected)).

## The fork build

All fork differences are switched on by Gradle properties, so a plain build is still exactly
NewTube (and its F-Droid twin stays byte-identical):

| Property | Effect |
|:--|:--|
| `-PforkAppId=io.github.yshalsager.newtube.musicless` | App id, name "NewTube Musicless", emerald icon (`smarttubetv/src/musicless/res`, release only), `BuildConfig.MUSICLESS_FORK` in the app and `common` |
| `-PforkBuild=N` | `versionCode = upstream code × 100 + N`, `versionName = <upstream>-musicless.N` |
| `-PforkUpdateUrl=…/releases/latest/download/musicless.json` | The in-app updater's feed; without it the fork build has no updater |
| `-PmusiclessModelBaseUrl=…/releases/download/musicless-models-v1` | Where the voice and Cover people models are downloaded from; without it a release build can't download them (music removal fails, Cover keeps everything covered) |

Debug builds (`assembleStmobileDebug`) always have `MUSICLESS_FORK` on and the fork's model URL, so
they start like a release; they keep NewTube's app id and updater.

What `MUSICLESS_FORK` changes (new installs only; anything the user picks wins):

| Where | Default |
|:--|:--|
| `MusiclessPrefs.isOn` | Remove music on |
| `DeArrowData` | Thumbnails from the video, not the uploader's |
| `PlayerTweaksData` | Up next suggestions hidden |
| `PlayerData` | Pause when a video ends |
| `MobileMainApplication.onCreate` | First run (no language ever chosen): Arabic UI, Home tab off, start on Subscriptions |
| `AppUpdates.manifestUrls` | Read `forkUpdateUrl` instead of NewTube's feed |

## Releasing

Releases are built by **`.github/workflows/musicless-release.yml`** when a tag
`v<upstream version>-musicless.<N>` is pushed:

```
git tag -a v1.17.1-musicless.2 \
  -m "Fixes the start stall" \
  -m "ar: يصلح التوقف عند بدء التشغيل"
git push <fork remote> v1.17.1-musicless.2
```

1. It checks that the tag's base version matches `versionName` in `smarttubetv/build.gradle`.
2. Builds all APKs with the fork properties, signed from the `musicless-release` environment
   secrets (`MUSICLESS_KEYSTORE_BASE64`, `MUSICLESS_KEYSTORE_PASSWORD`, `MUSICLESS_KEY_ALIAS`; the
   environment only accepts `v*-musicless.*` tags).
3. Checks each APK's name, app id, versionCode and that it's signed with certificate
   `1490631944f31de3697ef4df013971d729adfa3c888c4a5360d57e4c5b29f741`.
4. Writes `SHA256SUMS` and `musicless.json` (`tools/musicless_manifest.py`), attests every file,
   and attaches them to a **draft** release. Tag-message lines become the notes: `ar: ` lines are
   Arabic (release notes and the app's `changelog_ar`), the rest English.
5. You check the draft APK on a phone, then **publish it as a normal release** (the updater reads
   `releases/latest`). Or publish it as a **pre-release** first for testers (the updater ignores
   it), then switch it to a normal "latest" release:
   `gh release edit <tag> --draft=false --prerelease`, later `gh release edit <tag> --prerelease=false --latest`.
   A tag can point at a feature branch's commit (the environment checks the tag name, not the
   branch), so a pre-release can be tested before the branch is merged into `musicless`
   (`v1.17.1-musicless.11` was Cover people from `modesty-filter-proto`).
6. The release becoming a normal release (`release: released`, a direct publish or a promoted
   pre-release) runs the `announce` job: `tools/musicless_telegram.py` posts the Arabic notes and
   download links to the Telegram channel. It uses the `telegram` environment: secret
   `TELEGRAM_BOT_TOKEN` (the bot must be a channel admin) and `TELEGRAM_CHAT_ID` (variable or
   secret). To post again, run the workflow by hand with `release_tag`:
   `gh workflow run musicless-release.yml --ref musicless -f release_tag=v1.17.1-musicless.6`.

The keystore is the only thing that can't be recreated: back it up. Losing it means users must
uninstall to move to a new key. Upstream NewTube's `release.yml` ignores `*-musicless.*` tags.

The landing page `site/index.html` (Arabic) is published to
<https://yshalsager.github.io/newtube-musicless/> by `musicless-pages.yml` on every push to
`musicless` that touches `site/`. Its download buttons and counter read the releases at load
time, so a release needs no site change; new features do.

In the fork's Actions settings, NewTube's `discord`, `virustotal_scan`, `update-feed`, `stale`,
`pages` and `cleanup` workflows are disabled: release events run workflow files from `main`
(NewTube's), and those would post to NewTube's channels or fail.

## Keeping up with NewTube

1. Fetch NewTube's new release tag and merge (or rebase) it into `musicless`.
   Conflicts are most likely in `MobilePlaybackActivity`, `Media3PlayerInitializer`,
   `Media3PlayerController`, `MobileActivity`, `MobileMainApplication`, `smarttubetv/build.gradle`
   and the `values-ar` files. Any new Glide image load NewTube adds needs
   `.signature(Thumbnails.signature(context))`, or Cover people can show a cached uncovered picture
   (`git grep -n "Glide.with" smarttubetv/src/stmobile` and check each).
2. Restart the fork build number at 1: `v1.17.2-musicless.1` → versionCode `1170201`, which is
   above every `1.17.1-musicless.N`, so updates keep working.
3. New phone strings arrive in English only: translate the missing Arabic ones (compare
   `values/` with `values-ar/` in `smarttubetv/src/stmobile/res` and `common/src/main/res`).
4. Run the unit tests (all of them: some player tests use strict fake players that fail on any new
   player call) and a device check before tagging:
   `./gradlew :smarttubetv:testStmobileDebugUnitTest`,
   and on an x86_64 emulator the download tests:
   `./gradlew -PemulatorAbi :smarttubetv:connectedStmobileDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.newtube.mobile.player.MusiclessFileTest,com.newtube.mobile.downloads.MediaMuxHelperTest` (or drop the `-P...class=` filter to run them all).

## Building locally

See [docs/BUILDING.md](../BUILDING.md); JDK 21, Android SDK, NDK `21.0.6113669` (needed to strip
native libraries; without it the APK is ~10 MB larger). A local fork release:

```
./gradlew :smarttubetv:assembleStmobileRelease \
  -PforkAppId=io.github.yshalsager.newtube.musicless -PforkBuild=1 \
  -PforkUpdateUrl=https://github.com/yshalsager/newtube-musicless/releases/latest/download/musicless.json \
  -PmusiclessModelBaseUrl=https://github.com/yshalsager/newtube-musicless/releases/download/musicless-models-v1
```

Without a `keystore.properties` the release APKs come out unsigned.

## Porting Musicless to another app

Music removal is an audio sink and an audio processor, so it moves to any player built on
**Media3** (this fork uses 1.10.x). What each class needs:

| Class | Depends on | In another app |
|:--|:--|:--|
| `MusiclessDsp`, `MusiclessModelHolder`, `MusiclessHold`, `MusiclessDownloadGate`, `MusiclessPrefs` | plain Java, ONNX Runtime | copy unchanged |
| `MusiclessModels` | the app's `BuildConfig` (model URL) | replace the `BuildConfig` field with the app's own; the 4-argument constructor keeps the voice model's messages |
| `MusiclessAudioProcessor` | Media3 `BaseAudioProcessor` | copy |
| `MusiclessAudioSink` | Media3 `ForwardingAudioSink`, `DefaultAudioSink` | copy; wrap a `DefaultAudioSink` built with `setEnableFloatOutput(false)` (PCM16) |
| `MusiclessFile` | Media3 `AudioProcessingPipeline`, `SilenceSkippingAudioProcessor`, Android `MediaCodec`/`MediaMuxer` | only when the app's downloader can re-encode audio before saving |

Steps for a Media3 app:

1. Add `com.microsoft.onnxruntime:onnxruntime-android` (~35 MB of native libraries), the classes
   above, and the license files from `assets/musicless/`.
2. Override its `DefaultRenderersFactory.buildAudioSink` as `Media3PlayerInitializer` does: return
   `new MusiclessAudioSink(new DefaultAudioSink.Builder(context).setEnableFloatOutput(false).build(),
   new MusiclessAudioProcessor(context))` when the switch is on. The sink is part of the player, so
   turning the switch on or off must rebuild the player.
   On Media3 1.11 and newer, `ForwardingAudioSink.configure(Format, int, int[])` is `final`: move
   `MusiclessAudioSink.configure` to `configure(AudioSinkConfig)` (format in `config.format`), and
   in `applyFormat` pass the resampled format on as a new `AudioSinkConfig` that keeps `timeline`
   and `mediaPeriodId`. The other Media3 classes it uses are the same in 1.10.1 and 1.11.1
   (compared from the sources jars, not compiled); `StreamMetadata(long)` is only deprecated.
3. Show a "Preparing voices…" state from `MusiclessHold`, start the model download at launch, and
   pause while it downloads (`MusiclessDownloadGate`).
4. Copy the `Musicless*Test` unit tests (processor, DSP, model holder, hold, gate) and run them there.

Apps looked at (November 2026):

- **[WizeStream](https://github.com/wizdom13/WizeStream)** (NewPipe fork, GPL-3.0, Media3 1.11.1,
  minSdk 23): the best fit. Its `CustomRenderersFactory.buildAudioSink` already builds a
  `DefaultAudioSink` with its own processors (`AudioDynamicsProcessor`,
  `VisualizerAudioProcessor`); wrap that sink in `MusiclessAudioSink`, with the 1.11 `configure`
  change above. Downloads use NewPipe's
  own downloader (`Mp4FromDashMuxer`, and `Mp3FromAudio`, which decodes with MediaCodec): music
  removal in downloads would need a new step there, not `DownloadJob`. Its plugins
  (Settings → Plugins) only add sites, so music removal can't ship as a plugin.
- **[Grayjay](https://gitlab.futo.org/videostreaming/grayjay)** (Media3 1.9.0, minSdk 28):
  `StatePlayer.createExoPlayer` builds an anonymous `DefaultRenderersFactory`, so the hook is the
  same. Its license (FUTO Source First 1.1) forbids commercial use and requires keeping its
  payment prompt, so a fork must stay non-commercial.
- **[PipePipe](https://github.com/InfinityLoop1308/PipePipe)** (ExoPlayer 2.18.7, minSdk 24, code
  in the PipePipeClient submodule): ExoPlayer 2 has the same sink/processor design under
  `com.google.android.exoplayer2`, but older method names, so the sink and processor have to be
  adapted, not just copied.
- **SmartTube's TV app** (ExoPlayer 2.12): only the plain-Java classes carry over unchanged, and
  TV boxes may be too slow for the model.

Android TV: WizeStream, Grayjay and PipePipe all have TV launcher entries. This fork's phone app
needs a touchscreen, so it doesn't show on TVs.

## Ideas not done yet

- A smaller ONNX Runtime (a custom build with only this model's operators) to cut the ~35 MB.
  Blocked for now: github.com/microsoft/onnxruntime has returned 404 since about 2026-11-17 (the
  Maven package still downloads), and the reduced build's `.ort` format stores the fp16 weights as
  fp32, doubling each model (19.7 → 39.4 MB). LiteRT is not the way: see "The models".
- A gentler start ramp (64, 64, 128, …) if the start stall shows on phones.
- Measuring battery and per-window time on a range of real phones.
- Android TV remote buttons (D-pad navigation in the phone UI), or a port to a TV-ready app
  (see [Porting Musicless to another app](#porting-musicless-to-another-app)).

## Credits

- **[NewTube](https://github.com/aleixrodriala/newtube)** by @aleixrodriala and contributors: the
  phone app this fork is.
- **[SmartTube](https://github.com/yuliskov/SmartTube)** by @yuliskov and contributors: the YouTube
  engine under NewTube.
- **[Musicless](https://github.com/ieasybooks/musicless)** by الكتب المُيسّرة (ieasybooks), MIT: the
  idea and the method; the voice mask and DSP were ported from commit `957acc1b`.
- **[Spleeter](https://github.com/deezer/spleeter)** by Deezer, MIT: the separation model.
- **[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)** by k2-fsa: the ONNX export of Spleeter.
- **[ONNX Runtime](https://github.com/microsoft/onnxruntime)** by Microsoft, MIT: inference on the
  phone.
- Cover people: **[Naqi](https://github.com/haithamassoli/NaqiHalalVideoFilter)** (the idea and model
  choices), YuNet (MIT), InsightFace genderage (non-commercial research use), YOLO11n-seg
  (Ultralytics, AGPL-3.0) and GantMan's nsfw_model (MIT).

License texts shipped in the app: `smarttubetv/src/stmobile/assets/musicless/`
(`LICENSE-Musicless`, `LICENSE-Spleeter`, `LICENSE-ONNXRuntime`, `ThirdPartyNotices-ONNXRuntime.txt`,
`NOTICE.txt`) and `smarttubetv/src/stmobile/assets/modesty/` (one `LICENSE-*` per Cover people model).
