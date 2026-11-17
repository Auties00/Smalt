package com.github.auties00.smalt.audio.voice;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Runs a voice processor and the WebRTC APM oracle ({@link WasmApmOracle}) side by side on the same
 * streams: the scalar processor without flushing tiny values, which must equal the oracle bit for
 * bit, and the processor with flushing, as the public constructor configures it. The mobile echo
 * canceller gets a 40 ms stream delay before every frame, the other configurations a single 0 ms
 * report at the start; a configuration that needs the microphone volume gets the volume the
 * oracle recommended after the previous frame, starting from 128. After every capture frame the
 * statistics of the scalar processor must equal the oracle's: the echo canceller's metrics, and
 * with voice detection the speech probability the oracle's voice activity detector gives the
 * oracle's output. Streams are read at the options' rates: the capture stream at the capture
 * rate, the render stream at the render rate.
 *
 * <p>The oracle runs compiled to JVM bytecode by Chicory. Compiled, it has been seen to produce, in
 * one run out of several and depending on what the JVM compiled before, a single saturated sample
 * of the opposite sign (the 32 kHz stereo clipping case with a post-gain of 8 of
 * {@link MultirateOracleTest}, frame 201), while Chicory's interpreter and every other run give the
 * Java output; so a run whose oracle output or statistics differ is repeated with the oracle on
 * Chicory's interpreter, the authoritative execution of the module, and that run is the result.
 */
final class OracleHarness {
    static final int MOBILE_DELAY_MS = 40;
    static final int INITIAL_ANALOG_LEVEL = 128;

    private OracleHarness() {
    }

    /**
     * The comparison of a run.
     */
    record Result(double maxDifference, long identical, long samples, String javaDigest, String oracleDigest,
                  double flushedMaxDifference, int levelMismatches, int firstMismatchFrame,
                  int statisticsMismatches, String firstStatisticsMismatch) {
    }

    static boolean needsAnalogLevel(VoiceProcessorOptions options) {
        return options.gainControl() == GainControl.ADAPTIVE_ANALOG
                || options.gainControl() == GainControl.MANAGED_ANALOG
                || options.levelControl().map(LevelControlOptions::inputVolumeController).orElse(false);
    }

    static Result run(VoiceProcessorOptions options, RateScenarios.Streams streams) {
        var result = run(options, streams, false);
        if (result.maxDifference() != 0 || result.statisticsMismatches() != 0 || result.levelMismatches() != 0) {
            return run(options, streams, true);
        }
        return result;
    }

    private static Result run(VoiceProcessorOptions options, RateScenarios.Streams streams, boolean interpreted) {
        var mobile = options.echoCancellation() == EchoCancellation.MOBILE;
        var analog = needsAnalogLevel(options);
        var delay = mobile ? MOBILE_DELAY_MS : 0;
        var java = new VoiceProcessor(options, false, false);
        java.setStreamDelayMs(delay);
        var flushed = new VoiceProcessor(options, false, true);
        flushed.setStreamDelayMs(delay);
        var flushedMaxDifference = 0.0;
        var javaDigest = sha256();
        var oracleDigest = sha256();
        var maxDifference = 0.0;
        long identical = 0;
        var levelMismatches = 0;
        var firstMismatch = -1;
        var renderLength = options.renderSampleRate() / 100 * streams.renderChannels();
        var captureLength = options.captureSampleRate() / 100 * streams.captureChannels();
        var outputLength = options.outputSampleRate() / 100 * streams.captureChannels();
        var statisticsMismatches = 0;
        String firstStatisticsMismatch = null;
        try (var oracle = WasmApmOracle.of(options, interpreted);
             var vad = options.voiceDetection() ? new WasmApmOracle.Vad(options.outputSampleRate()) : null) {
            oracle.setStreamDelayMs(delay);
            var level = INITIAL_ANALOG_LEVEL;
            var flushedLevel = INITIAL_ANALOG_LEVEL;
            var render = new float[renderLength];
            var input = new float[captureLength];
            var javaFrame = new float[outputLength];
            var oracleFrame = new float[outputLength];
            var flushedFrame = new float[outputLength];
            var vadFrame = new float[outputLength / streams.captureChannels()];
            var bytes = new byte[4 * outputLength];
            for (var f = 0; f < streams.frames(); f++) {
                for (var i = 0; i < renderLength; i++) {
                    render[i] = streams.render()[f * renderLength + i] / 32768f;
                }
                for (var i = 0; i < captureLength; i++) {
                    input[i] = streams.capture()[f * captureLength + i] / 32768f;
                }
                java.processRender(render, 0);
                flushed.processRender(render, 0);
                oracle.processRender(render, 0);
                if (mobile) {
                    oracle.setStreamDelayMs(delay);
                }
                if (analog) {
                    java.setAnalogLevel(level);
                    flushed.setAnalogLevel(flushedLevel);
                    oracle.setAnalogLevel(level);
                }
                java.processCapture(input, 0, javaFrame, 0);
                flushed.processCapture(input, 0, flushedFrame, 0);
                oracle.processCapture(input, 0, oracleFrame, 0);
                var mismatch = compareStatistics(java.statistics(), oracle.statistics(), vad, oracleFrame, vadFrame,
                        streams.captureChannels());
                if (mismatch != null) {
                    if (firstStatisticsMismatch == null) {
                        firstStatisticsMismatch = "frame " + f + ": " + mismatch;
                    }
                    statisticsMismatches++;
                }
                if (analog) {
                    level = oracle.recommendedAnalogLevel();
                    if (java.recommendedAnalogLevel() != level) {
                        levelMismatches++;
                    }
                    flushedLevel = flushed.recommendedAnalogLevel();
                }
                for (var i = 0; i < outputLength; i++) {
                    var difference = Math.abs((double) javaFrame[i] - oracleFrame[i]);
                    maxDifference = Math.max(maxDifference, difference);
                    flushedMaxDifference = Math.max(flushedMaxDifference,
                            Math.abs((double) flushedFrame[i] - oracleFrame[i]));
                    if (Float.floatToRawIntBits(javaFrame[i]) == Float.floatToRawIntBits(oracleFrame[i])) {
                        identical++;
                    } else if (firstMismatch < 0) {
                        firstMismatch = f;
                    }
                }
                javaDigest.update(littleEndian(javaFrame, bytes));
                oracleDigest.update(littleEndian(oracleFrame, bytes));
            }
        }
        return new Result(maxDifference, identical, (long) streams.frames() * outputLength,
                HexFormat.of().formatHex(javaDigest.digest()), HexFormat.of().formatHex(oracleDigest.digest()),
                flushedMaxDifference, levelMismatches, firstMismatch, statisticsMismatches, firstStatisticsMismatch);
    }

    /**
     * Compares the statistics of a frame with the oracle's.
     *
     * @return a description of the first difference, or {@code null} when they are equal
     */
    private static String compareStatistics(VoiceProcessorStatistics statistics, double[] oracle,
                                            WasmApmOracle.Vad vad, float[] oracleFrame, float[] vadFrame,
                                            int channels) {
        var erl = statistics.echoReturnLossDb();
        var erle = statistics.echoReturnLossEnhancementDb();
        var delay = statistics.echoDelayMs();
        var java = new double[]{erl.isPresent() ? erl.getAsDouble() : Double.NaN,
                erle.isPresent() ? erle.getAsDouble() : Double.NaN,
                delay.isPresent() ? delay.getAsInt() : Double.NaN};
        var names = new String[]{"echo return loss", "echo return loss enhancement", "delay"};
        for (var i = 0; i < 3; i++) {
            if (Double.doubleToLongBits(java[i]) != Double.doubleToLongBits(oracle[i])) {
                return names[i] + " " + java[i] + " != " + oracle[i];
            }
        }
        if (vad == null) {
            return statistics.speechProbability().isPresent() ? "speech probability without voice detection" : null;
        }
        for (var i = 0; i < vadFrame.length; i++) {
            vadFrame[i] = oracleFrame[i * channels] * 32768f;
        }
        var expected = vad.analyze(vadFrame, 0);
        var actual = statistics.speechProbability();
        if (actual.isEmpty() || actual.getAsDouble() != expected) {
            return "speech probability " + actual + " != " + expected;
        }
        return null;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static byte[] littleEndian(float[] frame, byte[] bytes) {
        for (var i = 0; i < frame.length; i++) {
            var bits = Float.floatToRawIntBits(frame[i]);
            bytes[4 * i] = (byte) bits;
            bytes[4 * i + 1] = (byte) (bits >>> 8);
            bytes[4 * i + 2] = (byte) (bits >>> 16);
            bytes[4 * i + 3] = (byte) (bits >>> 24);
        }
        return bytes;
    }

    /**
     * Reads a golden digest file: one {@code key digest} pair per line, {@code #} comments.
     */
    static Map<String, String> loadGoldens(String resource) {
        var goldens = new LinkedHashMap<String, String>();
        try (var in = OracleHarness.class.getResourceAsStream(resource)) {
            if (in == null) {
                return goldens;
            }
            var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                var separator = line.lastIndexOf(' ');
                goldens.put(line.substring(0, separator), line.substring(separator + 1));
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return goldens;
    }

    /**
     * Describes the options a case runs with, the stable part of its golden key.
     */
    static String describe(VoiceProcessorOptions options) {
        var echo = switch (options.echoCancellation()) {
            case OFF -> "noaec";
            case STANDARD -> "aec3";
            case MOBILE -> "aecm-" + options.mobileEchoRoute() + (options.comfortNoise() ? "-cng" : "");
        };
        var description = echo + "|" + options.noiseSuppression();
        if (options.gainControl() == GainControl.MANAGED_ANALOG) {
            var analog = options.analogGainController();
            description += "|agc-MANAGED_ANALOG-" + analog.clippedLevelMin() + "-" + analog.clippedLevelStep() + "-"
                    + analog.clippedRatioThreshold() + "-" + analog.clippedWaitFrames() + "-"
                    + (analog.digitalAdaptive() ? "digital" : "nodigital");
            if (analog.clippingPrediction() != ClippingPrediction.OFF) {
                description += "-" + analog.clippingPrediction() + "-" + analog.predictionWindowFrames() + "-"
                        + analog.referenceWindowFrames() + "-" + analog.referenceWindowDelayFrames() + "-"
                        + analog.clippingThresholdDbfs() + "-" + analog.crestFactorMarginDb() + "-"
                        + (analog.predictedStep() ? "step" : "nostep");
            }
        } else if (options.gainControl() != GainControl.OFF) {
            description += "|agc-" + options.gainControl() + "-" + options.targetLevelDbfs() + "-"
                    + options.compressionGainDb() + "-" + (options.limiter() ? "limiter" : "nolimiter");
        }
        if (options.levelControl().isPresent()) {
            var level = options.levelControl().get();
            description += "|agc2-" + level.fixedGainDb() + "-" + (level.adaptiveDigital() ? "adaptive-"
                    + level.headroomDb() + "-" + level.maxGainDb() + "-" + level.initialGainDb() + "-"
                    + level.maxGainChangeDbPerSecond() + "-" + level.maxOutputNoiseLevelDbfs() : "fixed")
                    + (level.inputVolumeController() ? "-ivc" : "");
        }
        var rate = options.captureSampleRate();
        if (rate != 16000 || options.captureChannels() != 1 || options.renderChannels() != 1) {
            description += "|" + rate + "Hz-" + options.captureChannels() + "x"
                    + options.renderChannels() + (options.multichannelCapture() ? "-mccapture" : "")
                    + (options.multichannelRender() ? "-mcrender" : "");
        }
        if (options.outputSampleRate() != rate || options.renderSampleRate() != rate) {
            description += "|out" + options.outputSampleRate() + "Hz-render" + options.renderSampleRate() + "Hz";
        }
        if (options.highPassFilter() || !options.highPassFilterFullBand()) {
            description += "|hpf" + (options.highPassFilter() ? "-on" : "") + (options.highPassFilterFullBand()
                    ? "" : "-split");
        }
        if (options.preGain() != 1 || options.postGain() != 1) {
            description += "|gain-" + options.preGain() + "-" + options.postGain();
        }
        if (options.voiceDetection()) {
            description += "|vad";
        }
        return description;
    }

    static String key(VoiceProcessorOptions options, RateScenarios.Streams streams) {
        return describe(options) + "|" + streams.name() + "|" + streams.frames();
    }
}
