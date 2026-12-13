window.BENCHMARK_DATA = {
  "lastUpdate": 1797190491418,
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
      }
    ]
  }
}