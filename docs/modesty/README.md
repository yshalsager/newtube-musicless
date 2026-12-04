# Cover people

Pixelates people in videos and pictures, chosen on the phone: everyone, only women or only men,
as a face, a body box, a body outline or the whole frame, plus "Cover indecent scenes". Off by
default. The idea and the model choices follow
[Naqi](https://github.com/haithamassoli/NaqiHalalVideoFilter). Code: `smarttubetv/src/stmobile/java/com/newtube/mobile/modesty/`.

**The rule everything follows: when unsure, cover.** A frame whose time isn't analyzed yet is
covered whole; a face is uncovered only after its gender readings settle on the other gender; a
crash or an unreadable frame leaves things covered.

## How a video is covered

```
player ──renders into──> CensorRenderer (own EGL thread) ──draws with mosaics──> session surface
                               │ asks: what to cover at media time t?
                               v
FaceAnalyzer (second decoder, ahead of playback) ──samples──> FaceTimeline
   Source: DashSource (YouTube: indexed H.264 copy near 360p, one chunk at a time)
   models per sample: YuNet faces · GenderVoter · PersonDetector · NsfwDetector
```

- **Why its own renderer:** Media3 `setVideoEffects` starves the soft decoder after a pause of
  more than 8 s or a seek out of ENDED (`CodecException 0x80000000`; Media3 issue #2703, closed
  stale). The player renders into the renderer's `SurfaceTexture`; a frame's media time comes from
  `VideoFrameMetadataListener` (release time matched to the texture timestamp).
- **`FaceAnalyzer`:** decodes from the drawn time, samples every 100 to 500 ms (twice the detection
  time), stays at most 60 s ahead, jumps ahead when playback overtakes it by 1 s, restarts at a seek
  or at a still frame it hasn't analyzed (paused), and retries 3 times if the decoder fails. A
  brightness jump on a 16x16 grid counts as a shot cut and ends face tracks.
- **`FaceTimeline`:** faces become tracks by overlap (IoU ≥ 0.3, ended after 2 s unseen or a cut).
  With Women/Men each track takes up to 5 gender votes (unreadable ones don't count); it's spared
  when the other gender strictly wins, and a spared track is still read on every sample: one
  disagreeing reading covers it for good. A body follows the single face in its head area (top 45%,
  middle 60%), else it's covered. A flagged scene covers 0.5 s before to 1.5 s after.
- **YouTube:** `Media3SourceFactory` binds the indexed AVC copy nearest 360p to eligible video
  tracks in the generated VOD manifest. `DashSource` joins one chunk to the header in memory for
  `MediaExtractor` and checks its timestamps before adding back the chunk's start time.
- Phone videos get per-person Cover once the player and analyzer have verified the same file
  version and the analyzer reaches the displayed time. The check uses the opened descriptors,
  their file metadata and byte ranges, and any available provider metadata. An unreadable identity,
  mismatch, or detected change (including a different file on reopen) keeps the whole frame covered
  for the rest of that playback. Local videos on Android 7 through 8.0 stay fully covered because
  those versions do not expose sub-second file timestamps.
- On open and after a seek (including a keyframe adjustment), verified local video and eligible
  YouTube DASH can briefly hold playback while analysis catches up. The hold shares the Musicless
  playback gate and lasts at most 3 seconds. Audio-only playback never holds. On timeout, any
  still-unknown frames remain covered whole.
- Live video, SABR, and other unverified sources stay fully covered without a hold.

## Pictures

`Thumbnails` is a Glide decoder (registered in `NewTubeGlideModule`, ahead of the WebP library's)
that runs the same models on each decoded picture and pixelates on the CPU (hardware bitmaps off).
One picture is one sample: a face's gender comes from one reading at a stricter floor (0.9).

**Every Glide load must set `.signature(Thumbnails.signature(context))`.** That key carries the
current settings, so the memory, active and disk caches never hand back a picture decoded under
other settings. After a change, `MobileActivity.onResume` recreates screens drawn under the old
key; the player rebinds its own pictures instead (`onCoverChanged`).

## Models (downloaded)

Not in the APK. The first time Cover is turned on (or a video or picture needs them),
`ModestyFilter.models` downloads all four as `<name>.gz` from the models release
(`-PmusiclessModelBaseUrl`, the same release as the voice model), with the voice model's
downloader (`MusiclessModels`: resumable, SHA-256 checked against `ModestyFilter.HASHES`), into
`no_backup/modesty/`. Until they're in, the analyzer waits (frames covered whole) and pictures are
pixelated whole; the picture cache key includes readiness, so they're redrawn once it's done.
Settings shows the progress, and a failure with a retry row. Their LICENSE files stay in
`assets/modesty/`. A new model version: upload `<name>.gz`, add its line to `SHA256SUMS`, and
change its hash in `ModestyFilter.HASHES` (the file name carries the hash, so old ones are ignored).


| File | Size | Input | Source, license |
|:--|--:|:--|:--|
| `yunet.onnx` | 228 KB | 640x640 BGR 0..255 | OpenCV Zoo YuNet, MIT |
| `genderage.onnx` | 1.3 MB | 96x96 RGB 0..255, 1.5x the face's long side | InsightFace buffalo_s, non-commercial research use |
| `yolo11n-seg.onnx` | 11.4 MB | 320x320 RGB 0..1 | Ultralytics YOLO11n-seg exported by us at 320 (Naqi exports 640; same weights), AGPL-3.0 |
| `nsfw_mnv2_140_int8.onnx` | 5.0 MB | 224x224 RGB 0..1, stretched | GantMan nsfw_model, MIT (Naqi's int8 build) |

Thresholds: faces < 80 px aren't read; gender floor 0.75 (video) / 0.9 (picture), Naqi uses 0.6
(a short-haired woman read 0.68 male); person score 0.25, NMS 0.7; the NSFW firing rule and
thresholds are Naqi's at strictness 50.

## Settings

Prefs file `newtube_modesty`: `cover_who` (0 off, 1 everyone, 2 women, 3 men), `cover_style`
(0 face, 1 body, 2 outline, 3 frame), `cover_nsfw`. Rows in Settings > Playback and in the
player's gear menu; a change in the player restarts the engine.

## Testing

- Unit tests: `ModestyLogicTest` (timeline, votes, owners, styles, NSFW windows, decoders,
  `pixelate`, letterbox) and `DashIndexTest`.
- Emulator: Tears of Steel 222–254 s mixes men and women. Pause on a frame (tap the center at 9 s
  and again at 12 s), wait, then screenshot. Logcat tag `Modesty` prints per-model timings every 5 s.
- The YouTube path needs a real phone or a network the emulator can reach YouTube from.

## Known limits

- Speed on phones isn't measured. On a slow emulator all four models took 400–600 ms a sample,
  so sampling falls to every 500 ms. A face that shows up for under half a second can slip through.
- Gender is a guess from the face and can be wrong either way.
- The first use downloads about 16 MB.
