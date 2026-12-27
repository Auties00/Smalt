window.BENCHMARK_DATA = {
  "lastUpdate": 1798374148364,
  "repoUrl": "https://github.com/Auties00/Smalt",
  "entries": {
    "Smalt A/B head (hosted runner, ns per operation)": [
      {
        "commit": {
          "author": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "committer": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "id": "a34c32f26e290fbf7ec6d9177d74477edb3cac11",
          "message": "README: what Smalt handles and how to use it",
          "timestamp": "2026-12-10T09:00:00Z",
          "url": "https://github.com/Auties00/Smalt/commit/a34c32f26e290fbf7ec6d9177d74477edb3cac11"
        },
        "date": 1797190489841,
        "tool": "customSmallerIsBetter",
        "benches": [
          {
            "name": "com.github.auties00.smalt.audio.opus.internal.silk.SilkEncoderBenchmark.encode60s config=voiceNote",
            "value": 533203787.938,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.6%\n95% interval: -0.5% to +1.4%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk",
            "value": 77464.095,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.2%\n95% interval: -1.4% to +1.7%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.bgrx1080p kernel=vector",
            "value": 1176747.771,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.0%\n95% interval: -0.3% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.nv12Chroma720p kernel=vector",
            "value": 17327.16,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +1.7%\n95% interval: -4.3% to +4.6%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.yuy2720p kernel=vector",
            "value": 112178.093,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +1.2%\n95% interval: -1.3% to +2.7%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=p3",
            "value": 68051062.108,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.0%\n95% interval: -0.9% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=pq-16",
            "value": 586140388.125,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.4%\n95% interval: -0.9% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=aacenc",
            "value": 52778106.599,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.7%\n95% interval: -0.3% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=ac3",
            "value": 37494489.389,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.2%\n95% interval: -1.7% to +0.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=alacenc",
            "value": 35135392.224,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.0%\n95% interval: -0.2% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrnb",
            "value": 28596186.98,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.4%\n95% interval: -0.3% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrwb",
            "value": 65554101.577,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -1.1%\n95% interval: -2.8% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=av1enc:speed=FASTER:threads=1",
            "value": 351341315.458,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -2.0%\n95% interval: -3.7% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=capture",
            "value": 3695448.149,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.1%\n95% interval: -2.7% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=convert",
            "value": 3424284.755,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.1%\n95% interval: -0.8% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=dvrec:threads=1",
            "value": 71558237.523,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.6%\n95% interval: -1.6% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=effects",
            "value": 15772344.01,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.7%\n95% interval: -3.6% to +3.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=flacenc",
            "value": 9503790.306,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.1%\n95% interval: -0.8% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=gifdec",
            "value": 5321342.153,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.5%\n95% interval: -3.1% to +3.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=1",
            "value": 44688734.63,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.2%\n95% interval: -0.9% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=2",
            "value": 28263852.175,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.3%\n95% interval: -2.8% to +1.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:rt=true:threads=2",
            "value": 88180128.719,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.7%\n95% interval: -0.3% to +1.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=BALANCED:profile=main:threads=1",
            "value": 219180153,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.9%\n95% interval: -0.2% to +2.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=FASTEST:profile=baseline:threads=1",
            "value": 124142140.583,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.1%\n95% interval: -1.2% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaac",
            "value": 6962720.348,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.7%\n95% interval: -1.1% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaacenc",
            "value": 79389621.596,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.2%\n95% interval: -0.2% to +0.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=jpegsend",
            "value": 20552704.906,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.9%\n95% interval: -1.1% to +2.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=mp3enc",
            "value": 65996407.711,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.4%\n95% interval: -0.2% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opuscall",
            "value": 93041052.059,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -3.5%\n95% interval: -11.2% to +8.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opusvoice",
            "value": 80862846.269,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.7%\n95% interval: -1.6% to +2.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=pngdec",
            "value": 40775821.255,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.4%\n95% interval: -9.0% to +1.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=resample",
            "value": 6683929.896,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.0%\n95% interval: -2.3% to +1.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=voice",
            "value": 46169947.011,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.5%\n95% interval: -1.5% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=6:threads=1",
            "value": 109402672.662,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.3%\n95% interval: -1.1% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=8:threads=2:resilient=false",
            "value": 78256356.702,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.2%\n95% interval: -4.3% to +3.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp9enc:speed=6:threads=1",
            "value": 329943001.198,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.2%\n95% interval: -2.3% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpanim",
            "value": 617003980.75,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.5%\n95% interval: -1.8% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpdec",
            "value": 5926305.669,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.3%\n95% interval: -1.9% to +2.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpenc",
            "value": 225419715.35,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): +0.6%\n95% interval: -1.0% to +2.5%"
          },
          {
            "name": "com.github.auties00.smalt.video.h264.H264DecoderBenchmark.decode stream=720p-baseline-cavlc threads=1",
            "value": 1127407513.5,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against ee88177fb562 (last commit at least a week old): -0.4%\n95% interval: -1.2% to +0.9%"
          }
        ]
      },
      {
        "commit": {
          "author": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "committer": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "id": "3852bb729288634ea73564d21d92e21522c4acf7",
          "message": "CI: complete Maven cache, sturdier downloads, capture skips (run 49719998464)\n\n- Maven: one job per runner (oracle-tools.yml) fills the local repository with a test through the whole reactor, and\n  every other job only restores it (.github/actions/maven-cache). The entry the jobs shared had been saved without\n  surefire's JUnit provider, so every job downloaded it until Maven Central answered 429. The javadoc job keeps an\n  entry of its own. A 429 is retried seven times instead of three.\n  The fuzzing runner names the dependency plugin in full, which needs no lookup of its prefix.\n- apt: the jobs leave out the runner image's other repositories (packages.microsoft.com answered 403, which failed the\n  oracle tools) and retry failed downloads.\n- Windows cameras: where camera access is denied, Media Foundation answers E_ACCESSDENIED even for a camera that does\n  not exist. The configuration manager now tells the two apart: a missing camera is DeviceUnavailable, a present one\n  stays AccessDenied.\n- PipeWireCameraLiveTest skips without libpipewire, and JavaSoundCaptureTest where ALSA's default input has no device\n  behind it, through Skip.unlessDevice.\n- Capture job: an unfed v4l2loopback camera and PipeWire camera nodes, JavaSoundCaptureTest on the loopback pairs, the\n  pinned ffmpeg on Linux too, and the streams of CompressedFramesTest. The nightly's JIT job builds all that it needs.\n- \"skips run elsewhere\" also reads the nightly and capture runs of the same commit, and a partial nightly no longer\n  stands in for a full one.\n\nSkip baseline, from the reports of CI run 49719998464 and nightly run 49809553829; each test needs what the runner lacks:\n- WasapiAudioTest 6 -> 10 device:audio-loopback (no VB-Audio Virtual Cable), WindowsCaptureTest 5 -> 8 device:camera (no\n  camera), WindowsScreenOptionsLiveTest 0 -> 2 device:audio-output (no audio endpoint) on Windows.\n- PulseLiveTest 3 -> 7 (no sound server), WaylandLiveTest 3 -> 4 (no compositor), V4l2VirtualCameraLiveTest 0 -> 3 (no\n  v4l2loopback node) and PipeWireCameraLiveTest 0 -> 1 (no libpipewire, where the test failed before) on Linux.\n- JavaSoundCaptureTest 0 -> 2 device:audio-loopback (no loopback pair) and MacVirtualCameraLiveTest 0 -> 1\n  device:virtual-camera on macOS; the latter needs a camera extension only a user can approve, so it joins the\n  impossible skips.\n- The tests of one system skip on the others: VideoDevicesTest, ComFailureTest, DeviceLocationTest, WasapiAudioTest and\n  WindowsScreenOptionsLiveTest off Windows, MacVirtualCameraLiveTest off macOS, the Linux ones above off Linux.",
          "timestamp": "2026-12-16T22:51:52Z",
          "url": "https://github.com/Auties00/Smalt/commit/3852bb729288634ea73564d21d92e21522c4acf7"
        },
        "date": 1797462961898,
        "tool": "customSmallerIsBetter",
        "benches": [
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk",
            "value": 76478.96,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 765da35fe245 (765da35fe): -0.4%\n95% interval: -1.3% to +1.5%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk [-Dsmalt.simd=false]",
            "value": 152156.107,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 765da35fe245 (765da35fe): -6.3%\n95% interval: -7.0% to -4.4%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=far-end 250 ms [-Dsmalt.simd=false]",
            "value": 153390.725,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 765da35fe245 (765da35fe): -6.1%\n95% interval: -6.6% to -3.8%"
          }
        ]
      },
      {
        "commit": {
          "author": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "committer": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "id": "b1f63d89cd20558a7d59015d8c7c1b97a8aad3c6",
          "message": "Merge commit '546c94384' into interrupts",
          "timestamp": "2026-12-17T10:19:12Z",
          "url": "https://github.com/Auties00/Smalt/commit/b1f63d89cd20558a7d59015d8c7c1b97a8aad3c6"
        },
        "date": 1797510105409,
        "tool": "customSmallerIsBetter",
        "benches": [
          {
            "name": "com.github.auties00.smalt.audio.opus.internal.silk.SilkEncoderBenchmark.encode60s config=voiceNote",
            "value": 579779719.875,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.3%\n95% interval: -1.1% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk",
            "value": 77681.879,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.5%\n95% interval: -1.6% to +0.9%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk [-Dsmalt.simd=false]",
            "value": 161636.631,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.5% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=far-end 250 ms [-Dsmalt.simd=false]",
            "value": 165840.215,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +1.5%\n95% interval: -0.7% to +5.5%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.bgrx1080p kernel=vector",
            "value": 1185202.584,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.3%\n95% interval: -1.7% to +1.4%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.nv12Chroma720p kernel=vector",
            "value": 17205.045,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.9%\n95% interval: -3.2% to +7.5%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.yuy2720p kernel=vector",
            "value": 114408.402,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.7%\n95% interval: -1.3% to +0.7%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=p3",
            "value": 76288433.584,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.6% to +0.2%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=pq-16",
            "value": 613914951.438,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.6%\n95% interval: -2.8% to +1.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=aacenc",
            "value": 56839334.021,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.1%\n95% interval: -0.6% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=ac3",
            "value": 40383874.97,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.2%\n95% interval: -1.2% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=alacenc",
            "value": 39797311.048,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.3%\n95% interval: -1.0% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrnb",
            "value": 32413178.165,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +1.2%\n95% interval: -0.3% to +3.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrwb",
            "value": 71836527.777,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -1.0%\n95% interval: -3.8% to +0.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=av1enc:speed=FASTER:threads=1",
            "value": 371797122.833,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +2.2%\n95% interval: -2.4% to +4.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=capture",
            "value": 3708431.156,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -1.1%\n95% interval: -1.8% to +2.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=convert",
            "value": 2777101.764,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.7%\n95% interval: -0.3% to +3.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=dvrec:threads=1",
            "value": 71830174.52,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.5%\n95% interval: -0.0% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=effects",
            "value": 16623720.347,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.7%\n95% interval: -2.6% to +4.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=flacenc",
            "value": 10320127.964,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +1.0%\n95% interval: +0.6% to +2.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=gifdec",
            "value": 5705985.912,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.6%\n95% interval: -4.2% to +3.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=1",
            "value": 46825451.574,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.2%\n95% interval: -1.0% to +0.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=2",
            "value": 30821471.431,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +6.1%\n95% interval: +4.6% to +7.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:rt=true:threads=2",
            "value": 84732775.135,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.8%\n95% interval: -0.3% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=BALANCED:profile=main:threads=1",
            "value": 231486745.15,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.7%\n95% interval: -0.4% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=FASTEST:profile=baseline:threads=1",
            "value": 132427338.063,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.1%\n95% interval: -1.0% to +1.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaac",
            "value": 7759997.834,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.3%\n95% interval: -2.9% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaacenc",
            "value": 86135705.354,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.0%\n95% interval: -0.4% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=jpegsend",
            "value": 21038711.986,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -2.5% to +1.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=mp3enc",
            "value": 69202064.95,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.2%\n95% interval: -1.1% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opuscall",
            "value": 102479364.325,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -3.8%\n95% interval: -11.6% to +2.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opusvoice",
            "value": 87264428.917,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.7%\n95% interval: +0.1% to +3.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=pngdec",
            "value": 45272746.483,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -1.5% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=resample",
            "value": 6065121.541,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.2%\n95% interval: -3.9% to +3.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=voice",
            "value": 46600662.358,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.8%\n95% interval: -0.4% to +2.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=6:threads=1",
            "value": 114127519.056,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.2%\n95% interval: -0.5% to +1.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=8:threads=2:resilient=false",
            "value": 82308858.693,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +3.1%\n95% interval: +1.1% to +5.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp9enc:speed=6:threads=1",
            "value": 347216111.708,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.8%\n95% interval: -2.2% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpanim",
            "value": 632803442.75,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +1.0%\n95% interval: -0.4% to +2.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpdec",
            "value": 6338755.136,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.0%\n95% interval: -3.1% to +2.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpenc",
            "value": 235354483.2,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.2%\n95% interval: -0.8% to +2.3%"
          },
          {
            "name": "com.github.auties00.smalt.video.h264.H264DecoderBenchmark.decode stream=720p-baseline-cavlc threads=1",
            "value": 1295973897.5,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -1.5%\n95% interval: -2.1% to -0.2%"
          }
        ]
      },
      {
        "commit": {
          "author": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "committer": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "id": "f92425ebc74214b8cebc27a6e2403b88d571f4b4",
          "message": "Coverage (container/wav): the calling contract of the WAV muxer\n\nA track WAV cannot carry, a track without a sample rate or a layout, an unknown codec whose WAVEFORMATEX is\nshorter than 16 bytes and a second track are refused; a packet or a finish before the track, a packet of\nanother track, a track or tags after a packet and a packet after the finish are refused too, and a refused\npacket writes nothing. The options compare by their RF64 policy and encapsulation.\n\nCo-Authored-By: Claude <noreply@anthropic.com>",
          "timestamp": "2026-12-20T07:52:17Z",
          "url": "https://github.com/Auties00/Smalt/commit/f92425ebc74214b8cebc27a6e2403b88d571f4b4"
        },
        "date": 1797765900877,
        "tool": "customSmallerIsBetter",
        "benches": [
          {
            "name": "com.github.auties00.smalt.audio.opus.internal.silk.SilkEncoderBenchmark.encode60s config=voiceNote",
            "value": 531069019.312,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.7%\n95% interval: -2.1% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk",
            "value": 76842.885,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.0%\n95% interval: -0.3% to +1.6%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk [-Dsmalt.simd=false]",
            "value": 152801.538,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -6.4%\n95% interval: -6.5% to -5.3%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=far-end 250 ms [-Dsmalt.simd=false]",
            "value": 153093.572,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -6.5%\n95% interval: -7.9% to -5.2%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.bgrx1080p kernel=vector",
            "value": 1178153.346,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.2%\n95% interval: -0.8% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.nv12Chroma720p kernel=vector",
            "value": 17228.847,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +4.6%\n95% interval: -2.2% to +6.7%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.yuy2720p kernel=vector",
            "value": 111547.357,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.9%\n95% interval: -0.3% to +1.7%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=p3",
            "value": 68420790.417,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.5%\n95% interval: -0.4% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=pq-16",
            "value": 585973078.125,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.5%\n95% interval: -1.5% to +0.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=aacenc",
            "value": 52412524.256,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.8%\n95% interval: -1.4% to +0.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=ac3",
            "value": 37519882.764,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.1%\n95% interval: -0.5% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=alacenc",
            "value": 35228794.845,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.1%\n95% interval: -0.2% to +0.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrnb",
            "value": 28820338.505,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.4%\n95% interval: -0.8% to +1.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrwb",
            "value": 67151087.721,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.7%\n95% interval: -2.0% to +3.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=av1enc:speed=FASTER:threads=1",
            "value": 350741700.208,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -1.1%\n95% interval: -3.3% to +4.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=capture",
            "value": 3714382.99,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.0%\n95% interval: -1.2% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=convert",
            "value": 3498037.484,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.7%\n95% interval: -2.9% to +1.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=dvrec:threads=1",
            "value": 71190460.042,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.3%\n95% interval: -0.7% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=effects",
            "value": 16277414.882,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.3%\n95% interval: -3.6% to +2.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=flacenc",
            "value": 9469343.346,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +1.5%\n95% interval: +0.8% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=gifdec",
            "value": 6922742.706,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +28.1%\n95% interval: -2.2% to +34.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=1",
            "value": 45064015.466,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.3%\n95% interval: -0.7% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=2",
            "value": 28581947.339,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.3%\n95% interval: -1.1% to +1.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:rt=true:threads=2",
            "value": 87431196.375,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.0%\n95% interval: -0.9% to +1.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=BALANCED:profile=main:threads=1",
            "value": 220834380.725,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.6%\n95% interval: -0.5% to +1.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=FASTEST:profile=baseline:threads=1",
            "value": 124381310.896,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.6%\n95% interval: -1.0% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaac",
            "value": 7417533.192,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +7.6%\n95% interval: -0.0% to +8.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaacenc",
            "value": 79387257.327,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.1%\n95% interval: -0.6% to +0.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=jpegsend",
            "value": 20593975.08,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.8%\n95% interval: -0.4% to +2.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=mp3enc",
            "value": 65844320.438,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.2%\n95% interval: -1.0% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opuscall",
            "value": 93006036.273,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -1.0%\n95% interval: -2.7% to +4.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opusvoice",
            "value": 81197186.956,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.4%\n95% interval: -5.0% to +7.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=pngdec",
            "value": 40873421.805,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.4%\n95% interval: -1.1% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=resample",
            "value": 6690494.784,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.4%\n95% interval: -2.2% to +2.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=voice",
            "value": 46256880.693,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.1%\n95% interval: -1.6% to +0.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=6:threads=1",
            "value": 112968140.028,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +4.0%\n95% interval: +2.6% to +5.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=8:threads=2:resilient=false",
            "value": 79955429.894,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +3.5%\n95% interval: -0.1% to +6.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp9enc:speed=6:threads=1",
            "value": 331905287.073,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.3%\n95% interval: -1.8% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpanim",
            "value": 635344170.375,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +0.9%\n95% interval: -0.8% to +3.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpdec",
            "value": 5962652.675,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): +1.9%\n95% interval: +0.9% to +2.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpenc",
            "value": 225194916.675,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -0.1%\n95% interval: -1.5% to +2.0%"
          },
          {
            "name": "com.github.auties00.smalt.video.h264.H264DecoderBenchmark.decode stream=720p-baseline-cavlc threads=1",
            "value": 1127802028.25,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5\nchange against 1cedf5cc929e (last commit at least a week old): -2.6%\n95% interval: -5.1% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.video.vp8.Vp8RtEncodeBenchmark.encodeFrame clip=synthetic size=720 speed=6 threads=1",
            "value": 11727979.554,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5"
          },
          {
            "name": "com.github.auties00.smalt.video.vp9.internal.Vp9RtEncodeBenchmark.encodeFrame clip=synthetic size=720 speed=6 threads=1",
            "value": 48803140.153,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5"
          },
          {
            "name": "com.github.auties00.smalt.video.vp9.internal.Vp9RtEncodeBenchmark.encodeFrameScalar clip=synthetic size=720 speed=6 threads=1",
            "value": 245193235.169,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 7763 64-Core Processor\nforks: 5"
          }
        ]
      },
      {
        "commit": {
          "author": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "committer": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "id": "f92425ebc74214b8cebc27a6e2403b88d571f4b4",
          "message": "Coverage (container/wav): the calling contract of the WAV muxer\n\nA track WAV cannot carry, a track without a sample rate or a layout, an unknown codec whose WAVEFORMATEX is\nshorter than 16 bytes and a second track are refused; a packet or a finish before the track, a packet of\nanother track, a track or tags after a packet and a packet after the finish are refused too, and a refused\npacket writes nothing. The options compare by their RF64 policy and encapsulation.\n\nCo-Authored-By: Claude <noreply@anthropic.com>",
          "timestamp": "2026-12-20T07:52:17Z",
          "url": "https://github.com/Auties00/Smalt/commit/f92425ebc74214b8cebc27a6e2403b88d571f4b4"
        },
        "date": 1797771832462,
        "tool": "customSmallerIsBetter",
        "benches": [
          {
            "name": "com.github.auties00.smalt.audio.opus.internal.silk.SilkEncoderBenchmark.encode60s config=voiceNote",
            "value": 392286048.083,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.4% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk",
            "value": 55403.262,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.7%\n95% interval: -1.2% to +1.6%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk [-Dsmalt.simd=false]",
            "value": 124678.346,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.6% to +1.6%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=far-end 250 ms [-Dsmalt.simd=false]",
            "value": 126170.822,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.4%\n95% interval: -0.8% to +3.5%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.bgrx1080p kernel=vector",
            "value": 998368.08,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.0%\n95% interval: -0.1% to +0.2%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.nv12Chroma720p kernel=vector",
            "value": 14176.457,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +9.2%\n95% interval: -3.1% to +19.7%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.yuy2720p kernel=vector",
            "value": 115798.672,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +1.2%\n95% interval: -1.5% to +3.2%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=p3",
            "value": 49212880.076,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.8%\n95% interval: -0.4% to +1.7%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=pq-16",
            "value": 580868795.438,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.6%\n95% interval: -1.3% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=aacenc",
            "value": 40477161.71,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.3% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=ac3",
            "value": 28978024.879,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.2%\n95% interval: -0.6% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=alacenc",
            "value": 23481020.866,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.3% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrnb",
            "value": 19302116.624,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.4%\n95% interval: -0.2% to +0.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrwb",
            "value": 47087323.004,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.3%\n95% interval: -0.5% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=av1enc:speed=FASTER:threads=1",
            "value": 250767167.469,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.2%\n95% interval: -4.0% to +5.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=capture",
            "value": 3011676.205,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -4.0%\n95% interval: -4.6% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=convert",
            "value": 3578236.558,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.2%\n95% interval: -1.0% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=dvrec:threads=1",
            "value": 58410096.999,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.2% to +0.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=effects",
            "value": 12812431.91,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.8%\n95% interval: -3.4% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=flacenc",
            "value": 6865280.003,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.6%\n95% interval: -2.6% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=gifdec",
            "value": 4630263.772,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.2%\n95% interval: -3.7% to +26.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=1",
            "value": 32615561.476,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.4%\n95% interval: -0.6% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=2",
            "value": 19419046.81,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.3%\n95% interval: -0.4% to +0.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:rt=true:threads=2",
            "value": 56627252.889,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.0%\n95% interval: -2.0% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=BALANCED:profile=main:threads=1",
            "value": 151690013,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.3%\n95% interval: -0.2% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=FASTEST:profile=baseline:threads=1",
            "value": 87383214.552,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.2%\n95% interval: -0.3% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaac",
            "value": 5595626.608,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.6%\n95% interval: -1.0% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaacenc",
            "value": 50772557.138,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.1%\n95% interval: -0.6% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=jpegsend",
            "value": 17068882.991,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -1.6%\n95% interval: -3.1% to +1.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=mp3enc",
            "value": 49096083.363,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.5%\n95% interval: -1.1% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opuscall",
            "value": 66313377.241,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.1%\n95% interval: -1.2% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opusvoice",
            "value": 58515780.444,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.5%\n95% interval: -0.5% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=pngdec",
            "value": 33065576.57,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.2%\n95% interval: -1.4% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=resample",
            "value": 4230491.908,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +2.4%\n95% interval: -0.6% to +5.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=voice",
            "value": 33090841.327,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.6%\n95% interval: -1.5% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=6:threads=1",
            "value": 79675778.99,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +2.4%\n95% interval: +1.6% to +3.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=8:threads=2:resilient=false",
            "value": 62273126.816,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +2.4%\n95% interval: -1.7% to +4.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp9enc:speed=6:threads=1",
            "value": 218684737.4,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.8%\n95% interval: -1.1% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpanim",
            "value": 459145597.083,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +1.0%\n95% interval: +0.0% to +2.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpdec",
            "value": 4750010.279,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): -0.0%\n95% interval: -1.4% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpenc",
            "value": 168357020.479,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.7%\n95% interval: -1.9% to +6.3%"
          },
          {
            "name": "com.github.auties00.smalt.video.h264.H264DecoderBenchmark.decode stream=720p-baseline-cavlc threads=1",
            "value": 834018986.75,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5\nchange against 60a41a30d14a (60a41a30d): +0.4%\n95% interval: -1.1% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.video.vp8.Vp8RtEncodeBenchmark.encodeFrame clip=synthetic size=720 speed=6 threads=1",
            "value": 7940773.807,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5"
          },
          {
            "name": "com.github.auties00.smalt.video.vp9.internal.Vp9RtEncodeBenchmark.encodeFrame clip=synthetic size=720 speed=6 threads=1",
            "value": 28110159.414,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5"
          },
          {
            "name": "com.github.auties00.smalt.video.vp9.internal.Vp9RtEncodeBenchmark.encodeFrameScalar clip=synthetic size=720 speed=6 threads=1",
            "value": 162853882.586,
            "unit": "ns/op",
            "extra": "runner: Intel(R) Xeon(R) 6975P-C\nforks: 5"
          }
        ]
      },
      {
        "commit": {
          "author": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "committer": {
            "name": "Alessandro Autiero",
            "username": "Auties00",
            "email": "alautiero@gmail.com"
          },
          "id": "160cb06809a58ab05e7a6568349bb4c341f3f084",
          "message": "README: warn that stripLocation can leave a position in 1.0.0",
          "timestamp": "2026-12-26T00:08:25Z",
          "url": "https://github.com/Auties00/Smalt/commit/160cb06809a58ab05e7a6568349bb4c341f3f084"
        },
        "date": 1798374146224,
        "tool": "customSmallerIsBetter",
        "benches": [
          {
            "name": "com.github.auties00.smalt.audio.opus.internal.silk.SilkEncoderBenchmark.encode60s config=voiceNote",
            "value": 447109025.667,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.3%\n95% interval: -0.9% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk",
            "value": 60071.892,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +1.1%\n95% interval: +0.0% to +2.4%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=double talk [-Dsmalt.simd=false]",
            "value": 118829.272,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.2%\n95% interval: -1.6% to +2.0%"
          },
          {
            "name": "com.github.auties00.smalt.audio.voice.VoiceProcessorBenchmark.frame kernels=vector scenario=far-end 250 ms [-Dsmalt.simd=false]",
            "value": 119246.24,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.4%\n95% interval: -3.0% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.bgrx1080p kernel=vector",
            "value": 750872.731,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.2%\n95% interval: -0.5% to +0.7%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.nv12Chroma720p kernel=vector",
            "value": 12191.626,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +5.9%\n95% interval: -17.5% to +12.6%"
          },
          {
            "name": "com.github.auties00.smalt.capture.internal.convert.ConversionBenchmark.yuy2720p kernel=vector",
            "value": 72262.956,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.7%\n95% interval: +0.2% to +1.5%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=p3",
            "value": 64019279.758,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.1%\n95% interval: -0.9% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.image.color.ColorTransformBenchmark.transform transform=pq-16",
            "value": 493099600.5,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.7%\n95% interval: -3.1% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=aacenc",
            "value": 43614105.326,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.0%\n95% interval: -0.7% to +0.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=ac3",
            "value": 31294877.956,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.5%\n95% interval: -0.7% to +1.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=alacenc",
            "value": 29612259.151,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.1%\n95% interval: -0.8% to +3.9%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrnb",
            "value": 24868295.897,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.5%\n95% interval: -2.1% to +2.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=amrwb",
            "value": 55804388.847,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.4%\n95% interval: -1.7% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=av1enc:speed=FASTER:threads=1",
            "value": 272294006.219,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -3.2%\n95% interval: -5.3% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=capture",
            "value": 2421370.76,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.4%\n95% interval: -1.3% to +0.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=convert",
            "value": 2138252.659,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +1.0%\n95% interval: -2.4% to +2.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=dvrec:threads=1",
            "value": 56981506.917,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.2%\n95% interval: -0.6% to +0.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=effects",
            "value": 12953347.075,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.6%\n95% interval: -4.0% to +2.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=flacenc",
            "value": 7449953.712,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.0%\n95% interval: -0.5% to +15.5%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=gifdec",
            "value": 6017590.569,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +32.6%\n95% interval: -26.8% to +39.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=1",
            "value": 34945662.457,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.2%\n95% interval: -1.2% to +1.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264dec:threads=2",
            "value": 21564098.855,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.3%\n95% interval: -0.2% to +0.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:rt=true:threads=2",
            "value": 60010321.029,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.3%\n95% interval: -1.2% to +0.4%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=BALANCED:profile=main:threads=1",
            "value": 167734230.143,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.4%\n95% interval: -1.3% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=h264enc:speed=FASTEST:profile=baseline:threads=1",
            "value": 95811395.193,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.5%\n95% interval: -1.0% to -0.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaac",
            "value": 5939628.239,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.8%\n95% interval: -2.1% to +0.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=heaacenc",
            "value": 67305882.667,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.0%\n95% interval: -0.5% to +0.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=jpegsend",
            "value": 16373813.937,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.1%\n95% interval: -2.2% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=mp3enc",
            "value": 53477734.697,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.3%\n95% interval: -0.5% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opuscall",
            "value": 77943621.173,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.8%\n95% interval: -0.8% to +5.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=opusvoice",
            "value": 67455911.683,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.8%\n95% interval: -1.3% to +1.0%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=pngdec",
            "value": 35324549.694,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.5%\n95% interval: -1.8% to +1.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=resample",
            "value": 4483674.812,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +1.1%\n95% interval: -3.5% to +3.7%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=voice",
            "value": 35712936.552,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.2%\n95% interval: -1.0% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=6:threads=1",
            "value": 91089157.17,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.4%\n95% interval: -1.3% to +2.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp8enc:speed=8:threads=2:resilient=false",
            "value": 64091550.149,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -1.6%\n95% interval: -6.5% to +2.6%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=vp9enc:speed=6:threads=1",
            "value": 254942913.219,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.2%\n95% interval: -1.4% to +0.8%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpanim",
            "value": 471247370.042,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -1.0%\n95% interval: -2.2% to +0.2%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpdec",
            "value": 5236418.551,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.2%\n95% interval: -1.0% to +1.1%"
          },
          {
            "name": "com.github.auties00.smalt.jit.JitEndToEndBenchmark.round spec=webpenc",
            "value": 186701684.729,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.2%\n95% interval: -2.3% to +2.1%"
          },
          {
            "name": "com.github.auties00.smalt.video.h264.H264DecoderBenchmark.decode stream=720p-baseline-cavlc threads=1",
            "value": 877475818.688,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.8%\n95% interval: -2.2% to +1.2%"
          },
          {
            "name": "com.github.auties00.smalt.video.vp8.Vp8RtEncodeBenchmark.encodeFrame clip=synthetic size=720 speed=6 threads=1",
            "value": 8755584.197,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): -0.1%\n95% interval: -2.8% to +1.3%"
          },
          {
            "name": "com.github.auties00.smalt.video.vp9.internal.Vp9RtEncodeBenchmark.encodeFrame clip=synthetic size=720 speed=6 threads=1",
            "value": 34224697.561,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +0.9%\n95% interval: -2.4% to +6.3%"
          },
          {
            "name": "com.github.auties00.smalt.video.vp9.internal.Vp9RtEncodeBenchmark.encodeFrameScalar clip=synthetic size=720 speed=6 threads=1",
            "value": 200437455.179,
            "unit": "ns/op",
            "extra": "runner: AMD EPYC 9V74 80-Core Processor\nforks: 5\nchange against 7cbe49e28b39 (last commit at least a week old): +2.9%\n95% interval: -0.1% to +3.8%"
          }
        ]
      }
    ]
  }
}