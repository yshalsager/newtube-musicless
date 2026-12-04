<div align="center">

<img src=".github/assets/icon-musicless.png" width="112" height="112" alt="NewTube Musicless icon">

# NewTube Musicless

### YouTube on your phone, without the music.

A fork of [NewTube](https://github.com/aleixrodriala/newtube) (itself built on
[SmartTube](https://github.com/yuliskov/SmartTube)) that removes music from videos on the phone
and keeps the voices. Made for Muslims who avoid music, with an Arabic interface by default.

[![Latest release](https://img.shields.io/github/v/release/yshalsager/newtube-musicless?style=flat-square&label=release&color=0E6B52)](https://github.com/yshalsager/newtube-musicless/releases/latest)
[![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-0E6B52?style=flat-square)](#download)
[![License: MIT](https://img.shields.io/badge/license-MIT-0E6B52?style=flat-square)](LICENSE)

**[Download](#download) · [How it works](#how-it-works) · [العربية](#بالعربية) · [Credits](#credits)**

</div>

> [!NOTE]
> This is an independent fork. It is not made or endorsed by NewTube's or SmartTube's developers,
> and their apps are not responsible for it. Everything except music removal and the defaults below
> is NewTube's and SmartTube's work: see [NewTube's README](docs/UPSTREAM_README_NewTube.md).

## What it adds to NewTube

- **Remove music, on by default.** The phone separates each video's sound into voices and music
  with a small AI model and plays only the voices. Turn it on or off in Settings or in the
  player's menu (the gear icon), for videos and audio-only playback.
- **Downloads without music too.** With music removal on, a downloaded video or audio file is saved
  with only the voices, so it plays without music in the gallery and any other app. Audio only
  comes in every quality YouTube offers (48 kbps, 128 kbps ...).
- **Download part of a video.** "Part of the video" in the download sheet saves only the minutes
  you pick (from the current position when opened from the player), and fetches only that part.
- **Download a whole playlist.** "Download playlist" in any playlist's menu (search results and
  your Playlists tab included) saves every video, up to the quality you pick or audio only, into a
  folder named after the playlist. "Calculate size" shows the total first.
- **Your phone's files too.** Open a video or audio file from the app or with "Open with": the
  music is removed while it plays, and each file resumes where you left it. "Save without music"
  makes a copy with only the voices (in Movies/NewTube, or Music/NewTube for audio) that plays in
  any app; the original stays as it is.
- **Skip silence.** A player menu option that fast-forwards through silent parts. With music
  removal on, music-only parts (an intro, a jingle) are silent too, so they're skipped. Audio
  downloads can skip it too: a "Skip silence" switch in the download sheet, or "Save without music
  and silence" for an audio file from your phone, saves a shorter file without the silent parts.
- **Cover people (experimental, off by default).** Pixelates people in videos, thumbnails and
  avatars: everyone, only women or only men, as a face, a body box, a body outline or the whole
  frame. "Cover indecent scenes" covers the whole picture around scenes a detector flags. In
  Settings and the player's menu. See [Cover people](#cover-people) for how and its limits.
- **Subtitle files** (SRT, VTT, ASS, TTML) for downloads and phone files; old Arabic subtitles are
  read with the right encoding.
- **Defaults for a Muslim audience** on a fresh install: Arabic interface, no Home feed (YouTube's
  signed-out Home can't be filtered), no Up next suggestions, videos pause when they end, and
  thumbnails taken from the video itself instead of the uploader's (DeArrow). Shorts are always
  hidden, as in NewTube. Everything can be changed in Settings.
- **Full Arabic translation** of the phone screens.
- **Its own app**, with its own icon and updates from this repo. It installs next to official
  NewTube and doesn't replace it.

## Download

Get `NewTube_<version>_arm64-v8a.apk` from the
**[latest release](https://github.com/yshalsager/newtube-musicless/releases/latest)**. That fits
almost every phone from the last few years; take the `universal` APK if you're not sure. The app
checks this repo for updates by itself.

On first launch it downloads the voice model (about 35 MB) once. Every release is built and
signed by GitHub Actions from its tag, with a [build attestation](https://docs.github.com/en/actions/security-for-github-actions/using-artifact-attestations)
for each APK:

```
gh attestation verify NewTube_<version>_arm64-v8a.apk -R yshalsager/newtube-musicless
```

Signing certificate SHA-256: `1490631944f31de3697ef4df013971d729adfa3c888c4a5360d57e4c5b29f741`

## How it works

The separation runs **on the phone**: no audio leaves it. NewTube decodes the video's sound as
usual; Musicless feeds it, in windows of up to 12 seconds, through the two halves of
[Spleeter](https://github.com/deezer/spleeter)'s 2-stem model (voices and accompaniment) with
[ONNX Runtime](https://onnxruntime.ai), keeps the voice part and plays that in sync with the
picture. The first window is short, so playback starts within a second or two; while the voices
aren't ready, the player waits and shows "Preparing voices…".

Limits worth knowing:

- It keeps **all** voices, singing included, so a song still has its singer.
- Percussion such as the daff is mostly removed with the rest of the music.
- It uses more battery and memory than plain playback, and the APK is about 35 MB larger than
  NewTube because of ONNX Runtime.
- It's tested on regular videos and phone files; live streams haven't been checked.

The developer-side details (code map, fork build, release process, keeping up with NewTube) are
in **[docs/musicless/HANDOFF.md](docs/musicless/HANDOFF.md)**.

### Cover people

Also **on the phone**: no picture leaves it. A second decoder reads each video ahead of
playback (a 360p copy for YouTube) and small models find faces
([YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)), tell women
from men ([InsightFace](https://github.com/deepinsight/insightface) genderage), find bodies and
their outlines ([YOLO11n-seg](https://github.com/ultralytics/ultralytics)) and flag indecent scenes
([nsfw_model](https://github.com/GantMan/nsfw_model)). The player draws the video with those
parts pixelated. Thumbnails and avatars go through the same checks when they're loaded. The idea
and the model choices follow [Naqi](https://github.com/haithamassoli/NaqiHalalVideoFilter).

It takes the cautious side:

- A part of a video that isn't checked yet is covered whole: briefly after opening or seeking
  (playback pauses up to about 3 seconds so it resumes already checked), and for the rest of a
  video when no 360p H.264 copy exists (live streams, some new uploads).
- A phone video is covered per person only while it's confirmed to be the same file the player is
  reading; if it changes, or on Android 7 to 8.0, the whole frame is covered.
- With "Women" or "Men", a face stays covered until a few readings agree on it, and anyone it
  isn't sure about (small, turned away, unclear) stays covered.
- Telling women from men is a guess from the face; it can be wrong either way.
- It uses more battery and processing. The first time it's turned on it downloads its four models
  (about 16 MB) from this repo's models release; until they're in, everything stays covered.

Details: **[docs/modesty/README.md](docs/modesty/README.md)**.

## NewTube Musicless or Sawn?

[Sawn](https://github.com/yshalsager/sawn) is the same developer's WizeStream fork. | | NewTube Musicless | Sawn |
|:--|:--|:--|
| Built on | NewTube / SmartTube | WizeStream / NewPipe |
| Sources | YouTube | YouTube, SoundCloud, podcasts, live radio and TV, plugins (incl. Quran recitations and lessons), your files |
| Account | Sign in to your YouTube account: its subscriptions, history and recommendations | No account: subscriptions and history stay on the phone; subscriptions can be imported |
| Devices | Phones | Phones and Android TV |
| Remove music, Cover people | Same engine and models | Same engine and models |

Want your YouTube account and its recommendations? NewTube Musicless. No Google account, more than
YouTube, or a TV? Sawn. They install side by side.

## بالعربية

**NewTube Musicless** نسخة من تطبيق NewTube (المبني على SmartTube) تُزيل الموسيقى من فيديوهات
يوتيوب على هاتفك وتُبقي الأصوات، وموجّهة للمسلمين الذين يتجنبون الموسيقى.

- **إزالة الموسيقى مفعّلة افتراضيًا**: يفصل الهاتف صوت الفيديو إلى أصوات وموسيقى بنموذج ذكاء
  اصطناعي صغير، ويشغّل الأصوات فقط. التشغيل والإيقاف من الإعدادات أو من قائمة المشغّل.
- **المعالجة على هاتفك**: لا يُرسَل أي صوت إلى أي خادم.
- **التنزيلات بدون موسيقى أيضًا**: يُحفَظ الفيديو المحمَّل بالأصوات فقط، فيعمل بدون موسيقى في أي تطبيق.
  و«الصوت فقط» متاح بكل الجودات التي يتيحها يوتيوب (48 و128 كيلوبت/ث ...).
- **تنزيل جزء من الفيديو**: «جزء من الفيديو» في نافذة التنزيل يحفظ الدقائق التي تختارها فقط (من موضعك
  الحالي إن فتحتها من المشغّل)، ويُنزّل هذا الجزء وحده.
- **تنزيل قائمة تشغيل كاملة**: «تنزيل القائمة» في قائمة خيارات أي قائمة تشغيل (ومنها نتائج البحث وقوائمك)
  يحفظ كل فيديوهاتها بالجودة التي تختارها أو صوتًا فقط، في مجلد باسم القائمة. و«احسب الحجم» يعرض الحجم الكلي قبل البدء.
- **ملفات هاتفك أيضًا**: افتح أي فيديو أو ملف صوتي من التطبيق أو من «فتح باستخدام» فتُزال موسيقاه
  أثناء التشغيل، وزر «حفظ بدون موسيقى» يصنع منه نسخة بلا موسيقى ويبقى الأصل كما هو.
- **تخطّي الصمت**: خيار في قائمة المشغّل يتجاوز الأجزاء الصامتة بسرعة، ومع إزالة الموسيقى يتجاوز
  أيضًا الأجزاء التي فيها موسيقى فقط. ويمكن حفظ الصوت بلا صمت أيضًا: مفتاح «تخطّي الصمت» في نافذة
  التنزيل، أو «حفظ بدون موسيقى وصمت» لملف صوتي من هاتفك، فيُحفَظ ملف أقصر بلا الأجزاء الصامتة.
- **تغطية الأشخاص (تجريبية، معطّلة افتراضيًا)**: تُموّه الأشخاص في الفيديوهات والصور المصغّرة:
  الجميع، أو النساء فقط، أو الرجال فقط، بتغطية الوجه أو الجسم أو حدوده أو الصورة كاملة. و«تغطية المشاهد
  غير اللائقة» تُغطّي الصورة كاملة حول المشاهد التي يرصدها الكاشف. الفحص كله على هاتفك، وما لم يُفحَص
  بعد يبقى مغطّى، ومن لا يتأكد منه التطبيق يُغطّى. من الإعدادات أو قائمة المشغّل.
- **ملفات الترجمة**: أضف ترجمة من ملف (SRT وVTT وASS وTTML) للفيديوهات المنزّلة وملفات الهاتف.
- **إعدادات مناسبة**: واجهة عربية، بدون الصفحة الرئيسية ولا المقاطع القصيرة (Shorts)، بدون
  اقتراحات «التالي»، وصور مصغّرة من لقطات الفيديو نفسه.
- **تطبيق مستقل** بأيقونة خضراء، يُثبَّت بجانب NewTube الرسمي ويتحدّث تلقائيًا من هذا المستودع.

تنبيه: يُبقي التطبيق كل الأصوات البشرية بما فيها الغناء، ويُزيل معظم الإيقاع كالدف. عند أول
تشغيل يُنزَّل نموذج الأصوات (نحو 35 ميغابايت) مرة واحدة.

**الفرق عن [صَوْن](https://github.com/yshalsager/sawn)**: كلاهما من المطوّر نفسه وبالمحرّك نفسه لإزالة الموسيقى وتغطية
الأشخاص. NewTube Musicless ليوتيوب فقط وعلى الهاتف فقط، مع تسجيل الدخول بحسابك. أما صَوْن فبلا حساب
(مع استيراد الاشتراكات)، ويضمّ خدمات أكثر ودليلًا لتلاوات القرآن والدروس، ويعمل على الهاتف والتلفاز.

**التنزيل**: ملف `arm64-v8a` من [آخر إصدار](https://github.com/yshalsager/newtube-musicless/releases/latest).

## Credits

| Project | By | Used for |
|:--|:--|:--|
| [NewTube](https://github.com/aleixrodriala/newtube) | [@aleixrodriala](https://github.com/aleixrodriala) and contributors | The phone app this fork is built on |
| [SmartTube](https://github.com/yuliskov/SmartTube) | [@yuliskov](https://github.com/yuliskov) and contributors | The engine, accounts and integrations under NewTube |
| [Musicless](https://github.com/ieasybooks/musicless) | [الكتب المُيسّرة (ieasybooks)](https://github.com/ieasybooks) (MIT) | The idea and the separation method: the voice mask and DSP are ported from it |
| [Spleeter](https://github.com/deezer/spleeter) | Deezer (MIT) | The 2-stem separation model |
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | k2-fsa | The ONNX export of the Spleeter model |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | Microsoft (MIT) | Running the models on the phone |
| [Naqi](https://github.com/haithamassoli/NaqiHalalVideoFilter) | [@haithamassoli](https://github.com/haithamassoli) | The idea for Cover people, its model choices and the indecent-scene rule |
| [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) | OpenCV Zoo (MIT) | Finding faces |
| [InsightFace](https://github.com/deepinsight/insightface) genderage | InsightFace (non-commercial research use) | Telling women from men |
| [YOLO11n-seg](https://github.com/ultralytics/ultralytics) | Ultralytics (AGPL-3.0) | Finding bodies and their outlines |
| [nsfw_model](https://github.com/GantMan/nsfw_model) | Gant Laborde (MIT) | Flagging indecent scenes |
| [SponsorBlock](https://sponsor.ajay.app) · [DeArrow](https://dearrow.ajay.app) | Ajay Ramachandran and contributors | Segment and thumbnail data (CC BY-NC-SA 4.0) |
| [Return YouTube Dislike](https://returnyoutubedislike.com) | RYD contributors | Dislike counts |
| [androidx Media3](https://developer.android.com/media/media3) | Google (Apache-2.0) | Playback |

Licenses for the Musicless and Cover people parts ship inside the app (`assets/musicless/`,
`assets/modesty/`); the rest are in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). If you find this useful, consider
[supporting SmartTube](https://github.com/yuliskov/SmartTube#donation), whose work is underneath.

## License

[MIT](LICENSE), the same as NewTube and SmartTube. © yuliskov (SmartTube), NewTube contributors and
NewTube Musicless contributors. The Cover people models, downloaded when it's turned on, keep their own licenses (see
Credits): YOLO11n-seg is AGPL-3.0, and InsightFace's genderage model is for non-commercial use.

---

*NewTube Musicless is an independent, unofficial project. It is not affiliated with, funded,
authorized or endorsed by Google LLC, YouTube, NewTube's or SmartTube's developers, Deezer,
Microsoft or ieasybooks, and it hosts no content. YouTube, Android and Google are trademarks of
Google LLC.*
