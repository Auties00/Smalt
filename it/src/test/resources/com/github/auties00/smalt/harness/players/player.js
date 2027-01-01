// Plays a presentation in one of the players and reports what a viewer sees and hears. The test pictures carry their
// number, the test sounds their language and their second (see Content.java), so that what is shown is judged by the
// pixels and the samples and not by what the player says.
'use strict';

const FPS = 25;
const COLUMNS = 10;

const player = {
  video: null, hls: null, shaka: null, events: [], fatal: [], pictures: [], canvas: null, analyser: null, ear: null,
  watched: false, wall: [], dates: [], change: false, qualities: new Set(), lag: 0,
};

// how long the page did not run although it was to: a machine without time for it, which no player can make up for
let ticked = performance.now();
setInterval(() => {
  const now = performance.now();
  player.lag = Math.max(player.lag, now - ticked - 50);
  ticked = now;
}, 50);

function note(kind, detail) {
  player.events.push(`${(performance.now() / 1000).toFixed(2)} ${kind}: ${detail}`);
}

function wait(milliseconds) {
  return new Promise(done => setTimeout(done, milliseconds));
}

/** Resolves once a condition holds, to false when it does not within the time. */
async function until(condition, seconds) {
  const end = performance.now() + seconds * 1000;
  while (!condition()) {
    if (performance.now() > end) {
      return false;
    }
    await wait(5);
  }
  return true;
}

/** Returns the number in the picture shown now, or -1 for a picture that is none of the test's. */
function number() {
  const context = player.canvas.getContext('2d', {willReadFrequently: true});
  context.drawImage(player.video, 0, 0, 320, 180);
  const upper = context.getImageData(0, 45, 320, 1).data;
  const lower = context.getImageData(0, 135, 320, 1).data;
  let value = 0;
  for (let column = 0; column < COLUMNS; column++) {
    const x = (column * 32 + 16) * 4;
    // the lower half shows the opposite, so that a gray or torn picture is told from a number
    if (Math.abs(upper[x] - lower[x]) < 100) {
      return -1;
    }
    if (upper[x] > lower[x]) {
      value |= 1 << column;
    }
  }
  return value;
}

/**
 * Returns the date Shaka Player gives a time. Its getPlayheadTimeAsDate() takes no later time than the end of the range it
 * seeks in, which a late playlist leaves behind what is playing: there it dates every picture too early by the difference.
 */
function dated(time) {
  const manifest = player.shaka.getManifest();
  if (!manifest) {
    return null;
  }
  const date = manifest.presentationTimeline.getProgramDateTimeForTime(time);
  const start = manifest.presentationTimeline.getPresentationStartTime();
  return date !== null ? new Date(date * 1000) : start === null ? null : new Date((start + time) * 1000);
}

function watch() {
  const seen = (now, picture) => {
    const value = number();
    player.pictures.push([picture.mediaTime, value]);
    player.wall.push([Date.now(), value]);
    // when the presentation says that the picture was made
    const date = player.hls ? player.hls.playingDate : player.shaka && dated(player.video.currentTime);
    if (date) {
      player.dates.push([value, date.getTime() + (picture.mediaTime - player.video.currentTime) * 1000]);
    }
    if (player.watched) {
      player.video.requestVideoFrameCallback(seen);
    }
  };
  player.watched = true;
  player.video.requestVideoFrameCallback(seen);
}

/** Returns the loudest frequency of the last moment, in hertz, or 0 for silence. */
function tone(analyser = player.analyser) {
  const levels = new Float32Array(analyser.frequencyBinCount);
  analyser.getFloatFrequencyData(levels);
  let best = 1;
  for (let bin = 2; bin < levels.length - 1; bin++) {
    if (levels[bin] > levels[best]) {
      best = bin;
    }
  }
  if (!(levels[best] > -70)) {
    return 0;
  }
  const [a, b, c] = [levels[best - 1], levels[best], levels[best + 1]];
  return (best + (a - c) / (2 * (a - 2 * b + c))) * analyser.context.sampleRate / analyser.fftSize;
}

function ranges(list) {
  const result = [];
  for (let i = 0; i < list.length; i++) {
    result.push([list.start(i), list.end(i)]);
  }
  return result;
}

/**
 * Loads a presentation; answers whether it can play.
 *
 * options: player (hls, shaka, native), url, sound (whether the sound is analyzed), config (of the player), language,
 * subtitles, change (whether to change the quality on the way)
 */
async function load(options) {
  const video = player.video = document.getElementById('video');
  player.change = options.change;
  player.canvas = document.createElement('canvas');
  player.canvas.width = 320;
  player.canvas.height = 180;
  for (const kind of ['waiting', 'stalled', 'ended', 'seeking', 'seeked', 'playing']) {
    video.addEventListener(kind, () => note(kind, video.currentTime.toFixed(3)));
  }
  video.addEventListener('error', () => {
    player.fatal.push(`media element: ${video.error.code} ${video.error.message}`);
  });
  if (options.sound) {
    const context = new AudioContext({sampleRate: 48000});
    player.analyser = context.createAnalyser();
    player.analyser.fftSize = 8192;
    player.analyser.smoothingTimeConstant = 0;
    context.createMediaElementSource(video).connect(player.analyser);
    player.analyser.connect(context.destination);
    // hears a moment of 43 ms
    player.ear = context.createAnalyser();
    player.ear.fftSize = 2048;
    player.ear.smoothingTimeConstant = 0;
    player.analyser.connect(player.ear);
    await context.resume();
  }
  if (options.player === 'hls') {
    await loadHls(video, options);
  } else if (options.player === 'shaka') {
    await loadShaka(video, options);
  } else {
    video.src = options.url;
  }
  const loaded = await until(() => player.fatal.length || video.readyState >= 3, 30);
  return loaded && !player.fatal.length;
}

async function loadHls(video, options) {
  const hls = player.hls = new Hls(Object.assign({maxBufferLength: 60, enableWorker: false}, options.config));
  hls.on(Hls.Events.ERROR, (event, data) => {
    const text = `${data.type} ${data.details} ${data.reason || ''} ${data.error ? data.error.message : ''}`;
    if (data.fatal) {
      player.fatal.push(text);
    } else {
      note('hls.js', text);
    }
  });
  const parsed = new Promise(done => hls.on(Hls.Events.MANIFEST_PARSED, done));
  hls.on(Hls.Events.LEVEL_SWITCHED, (event, data) => player.qualities.add(data.level));
  hls.loadSource(options.url);
  hls.attachMedia(video);
  await Promise.race([parsed, wait(20000)]);
  if (options.language) {
    await until(() => hls.audioTracks.length > 0, 5);
    hls.audioTrack = hls.audioTracks.findIndex(track => track.lang === options.language);
  }
  if (options.subtitles) {
    await until(() => hls.subtitleTracks.length > 0, 5);
    hls.subtitleTrack = hls.subtitleTracks.findIndex(track => track.lang === options.subtitles);
    hls.subtitleDisplay = true;
  }
}

async function loadShaka(video, options) {
  shaka.polyfill.installAll();
  const instance = player.shaka = new shaka.Player();
  await instance.attach(video);
  instance.configure({streaming: {bufferingGoal: 60, rebufferingGoal: 0.5}});
  instance.configure({textDisplayFactory: () => new shaka.text.NativeTextDisplayer(instance)});
  if (options.config) {
    instance.configure(options.config);
  }
  if (options.language) {
    instance.configure('preferredAudio', [{language: options.language}]);
  }
  const failed = error => {
    const text = `shaka ${error.severity} ${error.category} ${error.code} ${JSON.stringify(error.data, (key, value) =>
        value instanceof Element || value instanceof ArrayBuffer ? '' : value).slice(0, 400)}`;
    if (error.severity === shaka.util.Error.Severity.CRITICAL) {
      player.fatal.push(text);
    } else {
      note('shaka', text);
    }
  };
  instance.addEventListener('error', event => failed(event.detail));
  instance.addEventListener('gapjumped', () => note('gapjumped', video.currentTime.toFixed(3)));
  instance.addEventListener('stalldetected', () => note('stalldetected', video.currentTime.toFixed(3)));
  const chosen = () => {
    const track = instance.getVariantTracks().find(candidate => candidate.active);
    if (track) {
      player.qualities.add(track.videoId);
    }
  };
  for (const kind of ['adaptation', 'variantchanged', 'trackschanged']) {
    instance.addEventListener(kind, chosen);
  }
  try {
    await instance.load(options.url);
  } catch (error) {
    failed(error);
    return;
  }
  if (options.subtitles) {
    const track = instance.getTextTracks().find(track => track.language === options.subtitles);
    if (track) {
      instance.selectTextTrack(track);
    }
  }
}

/**
 * Plays from the start to the end; answers what was shown, and the tones heard, each with the time it was heard at and
 * whether the rate was steady for the quarter of a second before, longer than the sound a tone is told from.
 */
async function play(rate, seconds) {
  const video = player.video;
  watch();
  video.playbackRate = rate;
  video.play().catch(error => note('play', error));
  // a faster sound is a higher one, which tells its place better than one that was stretched
  video.preservesPitch = false;
  const heard = [];
  let last = 0;
  let pace = video.playbackRate;
  let paced = 0;
  let buffered = [];
  let covered = 0;
  const ended = await until(() => {
    if (player.change && video.currentTime > 3) {
      player.change = false;
      changeQuality();
    }
    if (player.ear && !video.paused && video.readyState >= 3 && performance.now() > last + 20) {
      last = performance.now();
      if (video.playbackRate !== pace) {
        pace = video.playbackRate;
        paced = last;
      }
      heard.push([video.currentTime, tone(player.ear) / pace, paced === 0 || last > paced + 250 ? 1 : 0]);
    }
    const now = ranges(video.buffered);
    const length = now.reduce((sum, range) => sum + range[1] - range[0], 0);
    if (length >= covered) {
      covered = length;
      buffered = now;
    }
    return video.ended || player.fatal.length;
  }, seconds);
  player.watched = false;
  video.preservesPitch = true;
  return state({ended: ended && video.ended, buffered, heard});
}

/** Goes on with the other of two qualities. */
function changeQuality() {
  if (player.hls) {
    player.hls.nextLevel = player.hls.currentLevel === 0 ? 1 : 0;
    return;
  }
  const other = player.shaka.getVariantTracks().find(track => !track.active);
  player.shaka.configure('abr.enabled', false);
  player.shaka.selectVariantTrack(other, true, 1);
}

/** Returns the size of the pictures that the manifest declares for what is played, or null. */
function declared() {
  const chosen = player.hls ? player.hls.levels[player.hls.currentLevel]
    : player.shaka && player.shaka.getVariantTracks().find(track => track.active);
  return chosen && chosen.width ? [chosen.width, chosen.height] : null;
}

/** Returns the time of the oldest picture the player knows of. */
function oldest() {
  if (player.shaka) {
    return player.shaka.seekRange().start;
  }
  const level = player.hls && player.hls.levels[player.hls.currentLevel];
  return level && level.details ? level.details.fragmentStart : 0;
}

function state(extra) {
  const video = player.video;
  const quality = video.getVideoPlaybackQuality();
  return Object.assign({
    time: video.currentTime, duration: video.duration, buffered: ranges(video.buffered),
    seekable: ranges(video.seekable), decoded: quality.totalVideoFrames, corrupted: quality.corruptedVideoFrames,
    soundBytes: video.webkitAudioDecodedByteCount, pictureBytes: video.webkitVideoDecodedByteCount,
    declared: declared(), oldest: oldest(), width: video.videoWidth, height: video.videoHeight,
    pictures: player.pictures, wall: player.wall, dates: player.dates, lag: player.lag,
    events: player.events, fatal: player.fatal, error: video.error ? video.error.message : null,
    qualities: player.qualities.size, stats: player.shaka ? {gaps: player.shaka.getStats().gapsJumped,
      stalls: player.shaka.getStats().stallsDetected} : null,
  }, extra);
}

/** Seeks and lets the picture come up on the screen. */
async function still(time) {
  const video = player.video;
  const painted = new Promise(done => video.requestVideoFrameCallback(done));
  await seekTo(time);
  await Promise.race([painted, wait(5000)]);
  for (let i = 0; i < 3; i++) {
    await new Promise(done => requestAnimationFrame(done));
  }
  return !video.seeking;
}

/** Seeks, answers the picture shown there and the tone heard there after playing on for a moment. */
async function seek(time, picture) {
  const video = player.video;
  video.pause();
  video.playbackRate = 1;
  let shown = null;
  const seeked = new Promise(done => video.addEventListener('seeked', done, {once: true}));
  const painted = new Promise(done => video.requestVideoFrameCallback((now, data) => done(shown = data.mediaTime)));
  video.currentTime = time;
  await Promise.race([Promise.all(picture ? [seeked, painted] : [seeked]), wait(10000)]);
  const result = {time: video.currentTime, landed: !video.seeking, mediaTime: shown, number: picture ? number() : null};
  if (player.analyser) {
    await Promise.race([video.play().catch(error => note('play', error)), wait(5000)]);
    await until(() => video.currentTime >= time + 0.4, 5);
    result.tone = tone();
    result.toneTime = video.currentTime;
    video.pause();
  }
  return result;
}

/**
 * Shows the key frames alone, as fast forward and the thumbnails of a seek bar do, and answers the time asked for or shown
 * and the picture of each. hls.js loads the key frame of a time, Shaka Player plays the track of them.
 */
async function trick(times, seconds) {
  const shown = [];
  if (player.hls) {
    const instance = player.hls.createIFramePlayer();
    if (!instance) {
      return {found: false, shown};
    }
    const video = player.video = document.createElement('video');
    video.muted = true;
    document.body.appendChild(video);
    instance.on(Hls.Events.ERROR, (event, data) => note('hls.js', `${data.type} ${data.details}`));
    let attached = false;
    let listed = false;
    instance.on(Hls.Events.MEDIA_ATTACHED, () => attached = true);
    instance.on(Hls.Events.LEVEL_LOADED, () => listed = true);
    instance.attachMedia(video);
    await until(() => attached, 5);
    // hls.js forgets what is asked for before it has read the playlist, or seeks to where the media ends
    instance.loadMediaAt(times[0]);
    await until(() => listed, 5);
    for (const time of times) {
      const before = shown.length ? shown[shown.length - 1][1] : -1;
      const there = () => video.readyState >= 2 && !video.seeking && Math.abs(video.currentTime - time) < 0.5
        && ![-1, before].includes(number());
      for (let ask = 0; ask < 3 && !there(); ask++) {
        instance.loadMediaAt(time);
        await until(there, 4);
      }
      shown.push([time, video.readyState >= 2 ? number() : -1]);
    }
    return {found: true, shown, events: player.events};
  }
  player.shaka.trickPlay(4, true);
  const played = await play(4, seconds);
  return {found: true, shown: player.pictures, events: player.events, ended: played.ended};
}

const TAP = `registerProcessor('tap', class extends AudioWorkletProcessor {
  process(inputs) {
    if (inputs[0].length) {
      this.port.postMessage([currentTime, inputs[0][0].slice()]);
    }
    return true;
  }
})`;

/**
 * Plays over the start of a second and answers how late its sound is against its time, in milliseconds. The tone changes
 * there, so the samples heard fit the ones the content has at one shift only. The delay of the browser itself is in the
 * answer.
 */
async function lateness(second, base, step) {
  const video = player.video;
  const context = player.analyser.context;
  if (!player.tap) {
    await context.audioWorklet.addModule(URL.createObjectURL(new Blob([TAP], {type: 'text/javascript'})));
    player.tap = new AudioWorkletNode(context, 'tap', {numberOfOutputs: 0});
    player.analyser.connect(player.tap);
  }
  await seekTo(second - 0.8);
  const blocks = [];
  const clocks = [];
  player.tap.port.onmessage = event => blocks.push(event.data);
  await video.play();
  await until(() => {
    if (video.currentTime > second - 0.5) {
      clocks.push(context.currentTime - video.currentTime);
    }
    return video.currentTime > second + 0.6;
  }, 5);
  video.pause();
  player.tap.port.onmessage = null;
  clocks.sort((a, b) => a - b);
  const clock = clocks[clocks.length >> 1];
  let best = -1;
  let found = NaN;
  for (let shift = -0.15; shift < 0.25; shift += 0.0005) {
    let sine = 0;
    let level = 1e-9;
    for (const [start, samples] of blocks) {
      for (let i = 0; i < samples.length; i += 4) {
        const time = start + i / context.sampleRate - clock - shift;
        if (time > second - 0.2 && time < second + 0.2) {
          const tone = base + step * (time < second ? second - 1 : second);
          sine += samples[i] * Math.sin(2 * Math.PI * tone * time);
          level += samples[i] * samples[i];
        }
      }
    }
    const fit = sine / Math.sqrt(level);
    if (fit > best) {
      best = fit;
      found = shift * 1000;
    }
  }
  return {late: found, fit: best, blocks: blocks.length};
}

function seekTo(time) {
  const video = player.video;
  video.pause();
  video.playbackRate = 1;
  const seeked = new Promise(done => video.addEventListener('seeked', done, {once: true}));
  video.currentTime = time;
  return Promise.race([seeked, wait(10000)]);
}

/** Answers the cues of the text tracks that are on, the times and settings as the browser has them. */
async function cues(seconds) {
  const tracks = () => Array.from(player.video.textTracks).filter(track => track.mode !== 'disabled' && track.cues);
  const all = () => tracks().flatMap(track => Array.from(track.cues));
  await until(() => all().length >= seconds, 10);
  return all().map(cue => ({start: cue.startTime, end: cue.endTime, text: cue.text, line: cue.line,
    position: cue.position, align: cue.align, vertical: cue.vertical, size: cue.size}));
}
