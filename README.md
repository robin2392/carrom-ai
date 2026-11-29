# CarromAI

Android assistant for the carrom game, built in milestones:

| Milestone | Content |
|---|---|
| M1 | Floating bubble overlay (`SYSTEM_ALERT_WINDOW` foreground service) |
| M2.1 | MediaProjection consent, capture foreground service, capture state |
| M2.2 | `ImageReader` frame pipeline, throttled preview, diagnostic preview UI |
| **M2.3.2** | **Native image-analysis foundation: grayscale, pooled buffers, crop/resize, analysis thread, metrics** |

Everything runs on the phone. There is no network code, no server, no Python runtime and no native
library (no OpenCV) in this project.

## Requirements

- Windows 10/11 (verified here) or any OS Gradle supports
- **Android Studio** current release (project uses AGP 9.5.3, Kotlin 2.2.10, Gradle 9.6)
- **JDK 25** — `gradle/gradle-daemon-jvm.properties` pins the daemon toolchain to 25, which is the
  JDK bundled with current Android Studio (`Android Studio/jbr`). Point `JAVA_HOME` at it, or let
  Android Studio's embedded JDK be used.
- **Android SDK** with **API 37** platform (compileSdk/targetSdk 37), minSdk 26
- A device or emulator on API 26+; tested on a Motorola edge 70 fusion (API 37, arm64-v8a)

## Open in Android Studio

1. `File > Open…` and select this folder (the one containing `settings.gradle.kts`).
2. Let Gradle sync. Android Studio writes `local.properties` with your own SDK path — that file is
   intentionally **not** shipped, because it contains a machine-specific absolute path.
3. If sync complains about the SDK, install **Android 17 (API 37)** in `SDK Manager`, then sync again.

## Build from the command line

Windows (Git Bash / PowerShell), with your SDK path exported so no `local.properties` is needed:

```bash
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
export ANDROID_HOME="$LOCALAPPDATA/Android/Sdk"

./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

`gradlew.bat :app:assembleDebug` works from `cmd.exe` too.

## Unit tests

124 JVM unit tests (capture pipeline, teardown ordering, preview gating, vision models, grayscale
conversion, crop/resize, buffer pool, frame queue):

```bash
./gradlew :app:testDebugUnitTest
```

HTML report: `app/build/reports/tests/testDebugUnitTest/index.html`
XML results: `app/build/test-results/testDebugUnitTest/TEST-*.xml`

There are no instrumented tests beyond the template `ExampleInstrumentedTest`; device behaviour is
verified manually (see below).

## Install and run

```bash
adb devices -l
adb -s <SERIAL> install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.robin.carromai/.MainActivity
```

First run:

1. **Display over other apps** — tap *Grant*, enable it in Settings, come back (the app re-reads the
   permission on resume).
2. **Notifications** — allow, so the bubble and capture foreground notifications are visible.
3. **Start screen capture** — approve Android's *Share your screen with CarromAI?* dialog. Consent is
   requested every time capture starts; that is an Android requirement, not an app choice.

## Observing the M2.3.2 analysis runtime

```bash
adb -s <SERIAL> logcat -s VisionEngine
```

Expected while the main screen is visible and capture is running:

```
I/VisionEngine: Analysis thread started (session 1, max edge 720px, crop full frame)
I/VisionEngine: frame 30: offered=… analysed=… dropped[replaced=… stale=… noBuffer=… inactive=… failures=0] convert avg=…us last=…us resample avg=…us last=…us max=…us
```

Thread check (the analysis thread must exist only while the app screen is visible):

```bash
adb shell ps -T -p $(pidof com.robin.carromai) | grep -E "carrom-capture|carrom-vision"
```

Analysis starts in `MainActivity.onStart` and stops in `onStop`, so backgrounding the app ends the
`carrom-vision` thread; capture (`carrom-capture`) keeps running if screen capture is on.

## M2.3.2 implementation summary

New package `com.robin.carromai.vision`, wired to the existing preview:

```
vision/
├── model/       GrayImage, IntSize, Roi, VisionConfig, AnalysisMetrics   (pure Kotlin)
├── preprocess/  ArgbGrayConverter (BT.601 luma), GrayResampler (crop + bilinear shrink)
├── buffer/      GrayBufferPool (2 reusable direct buffers, lease-based ownership)
├── source/      PreviewBitmapSource (reads CapturePreview.frame)
├── pipeline/    FrameQueue (depth 1, drop-oldest, stale-session rejection),
│                AnalysisFrame/AnalysisOutcome, VisionEngine (HandlerThread "carrom-vision")
└── AnalysisRuntime  (process-wide; driven by ScreenCaptureService, never by the Activity:
│                    AnalysisLifecycle keeps one engine + one frame tap per capture session)
```

Design points:

- **Grayscale is derived, colour is kept.** The original preview `Bitmap` travels with every frame as
  `AnalysisFrame.colour`, borrowed under `CapturePreview`'s contract (immutable, never recycled, never
  mutated). Future black/white/queen classification reads it directly.
- **No per-frame allocation.** Small pool of 8-bit buffers, one reused ARGB scratch array, one reused
  destination; reallocation only when the frame size changes.
- **Bounded work, never back-pressure.** One queued frame (newest wins), drop when the pool is empty,
  dedicated thread; capture and preview are untouched.
- **Session safety.** Each start opens a token; frames from a closed or superseded session are
  discarded, so two capture sessions can never mix.
- **740 mm is a configurable reference, not an assumption.** `VisionConfig.boardReferenceMm` feeds
  expected-pixel-size diagnostics only; the real playable area must be measured from detected board
  geometry before rectification (M2.4).
- `VisionConfig.analysisMaxEdgePx` defaults to 720 but is not a claim of detection sufficiency: coin
  size depends on how much of the captured screen the board occupies.

## Project layout

```
app/src/main/java/com/robin/carromai/
├── MainActivity.kt            app screen, permission + capture buttons, preview UI
├── capture/                   M2.1/M2.2 MediaProjection, ImageReader, preview store
├── overlay/  service/         M1 floating bubble
├── permission/                overlay + notification permission helpers
├── ui/theme/                  Compose theme
└── vision/                    M2.3.2 image-analysis foundation
app/src/test/java/…            JVM unit tests (124)
app/src/androidTest/java/…     template instrumented test
```

## Known limitations

- Analysis currently follows **UI visibility**, because the only frame source is the UI-gated preview
  flow. Continuous background analysis needs the full-resolution source (M2.3.3+).
- The preview source is a ≤480 px bitmap, so analysis proves the pipeline, not detection accuracy.
- The M1 bubble is drawn inside captured frames, so it will appear in analysis input until a UI
  exclusion mask is added.
- Display rotation is not handled yet: the `ImageReader` keeps its original size after a resize.
