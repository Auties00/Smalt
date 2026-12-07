// Writes the region geometry, text effects and images of the IMSC test documents that use the TTML2 and IMSC 1.1
// styles Smalt carries (tts:textOutline, tts:textShadow, tts:opacity, tts:position) or the image profile, as imscJS
// (sandflow/imscJS, BSD-2-Clause) computes them, for core's ImscStylesConformanceTest.
//
// Usage: node styles.js <extracted imsc-tests directory> > ../../../core/src/test/resources/subtitle/imsc-styles.tsv
// with imsc 1.1.5 and its dependency sax 1.2.1 on NODE_PATH (see README.md for the pinned tarballs).
// With a second argument --all, every document of the directory is written, whatever styles it uses: core's
// TtmlProfilesTest reads the documents Smalt writes in each TTML profile back this way
// (node styles.js ../../../core/src/test/resources/subtitle/ttml-profiles --all > .../ttml-profiles.tsv).
//
// Output: a header comment, then one line per paragraph or image shown during each stretch of time between two
// consecutive media time events of imscJS, tab separated:
//   P <document> <start us> <end us> <region x> <region y> <region width> <region height> <textAlign>
//     <displayAlign> <run>...
//   I <document> <start us> <end us> <region x> <region y> <region width> <region height> <source> <forced>
// Region geometry is in fractions of the root container. Each run is a span's text and its effects joined by
// U+001F: the text color, the outline ("none" or color:thickness) and the first shadow ("none" or
// color:x:y:blur), colors as rrggbbaa with the region's opacity applied to their alpha, lengths in pixels of a
// root container 288 pixels high. Text hidden by tts:visibility is left out; line breaks are \n.
'use strict';
const fs = require('fs');
const path = require('path');
const imsc = {fromXML: require('imsc/src/main/js/doc').fromXML, generateISD: require('imsc/src/main/js/isd').generateISD};

const STYLING = 'http://www.w3.org/ns/ttml#styling';
const ITTS = 'http://www.w3.org/ns/ttml/profile/imsc1#styling';
const SMPTE = 'http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt';
const KEYS = ['textOutline', 'textShadow', 'opacity', 'tts:position', 'backgroundImage', '<image'];
const REFERENCE_HEIGHT = 288;

function walk(directory, files) {
    for (const entry of fs.readdirSync(directory, {withFileTypes: true})) {
        const full = path.join(directory, entry.name);
        if (entry.isDirectory()) {
            walk(full, files);
        } else if (entry.name.endsWith('.ttml')) {
            files.push(full);
        }
    }
    return files;
}

function style(element, name, namespace) {
    return element.styleAttrs ? element.styleAttrs[(namespace || STYLING) + ' ' + name] : undefined;
}

function number(value) {
    return String(Math.round(value * 10000) / 10000);
}

function hex(color, opacity) {
    const alpha = Math.round(color[3] * opacity);
    return [color[0], color[1], color[2], alpha].map(c => c.toString(16).padStart(2, '0')).join('');
}

// a computed length as a fraction of the root container height, under a width to height ratio
function heightFraction(length, ratio) {
    return length.rh + length.rw * ratio;
}

function widthFraction(length, ratio) {
    return length.rw + length.rh / ratio;
}

function runs(element, opacity, ratio, out) {
    if (element.kind === 'br') {
        out.push({text: '\n'});
        return;
    }
    if ('text' in element) {
        if (style(element, 'visibility') === 'hidden') {
            return;
        }
        const outline = style(element, 'textOutline');
        const shadow = style(element, 'textShadow');
        out.push({
            text: element.text,
            color: hex(style(element, 'color'), opacity),
            outline: !outline || outline === 'none' ? 'none'
                : hex(outline.color, opacity) + ':' + number(heightFraction(outline.thickness, ratio) * REFERENCE_HEIGHT),
            shadow: !shadow || shadow === 'none' ? 'none'
                : hex(shadow[0].color, opacity) + ':' + number(heightFraction(shadow[0].x_off, ratio) * REFERENCE_HEIGHT)
                + ':' + number(heightFraction(shadow[0].y_off, ratio) * REFERENCE_HEIGHT) + ':'
                + number((shadow[0].b_radius ? heightFraction(shadow[0].b_radius, ratio) : 0) * REFERENCE_HEIGHT)
        });
        return;
    }
    for (const child of element.contents || []) {
        runs(child, opacity, ratio, out);
    }
}

function geometry(region, ratio) {
    const origin = style(region, 'origin') || style(region, 'position');
    const extent = style(region, 'extent');
    return [widthFraction(origin.w, ratio), heightFraction(origin.h, ratio), widthFraction(extent.w, ratio),
        heightFraction(extent.h, ratio)].map(number);
}

function visit(element, region, opacity, ratio, prefix, lines) {
    if (element.kind === 'p') {
        const out = [];
        runs(element, opacity, ratio, out);
        lines.push(['P'].concat(prefix, geometry(region, ratio), [style(element, 'textAlign'),
            style(region, 'displayAlign')], out.map(run => run.text === '\n' ? '\\n'
            : [run.text.replace(/\t/g, ' ').replace(/\r?\n/g, '\\n'), run.color, run.outline, run.shadow]
                .join('\u001f'))).join('\t'));
        return;
    }
    if (element.kind === 'image') {
        lines.push(['I'].concat(prefix, geometry(region, ratio), [element.src,
            String(style(element, 'forcedDisplay', ITTS) === true)]).join('\t'));
        return;
    }
    for (const child of element.contents || []) {
        visit(child, region, opacity, ratio, prefix, lines);
    }
}

function micros(seconds) {
    return Math.round(seconds * 1e6);
}

const root = process.argv[2];
const all = process.argv[3] === '--all';
const lines = ['# imscJS 1.1.5 styles of the w3c/imsc-tests documents; regenerate with tools/testdata/imsc-oracle'];
for (const file of walk(root, []).sort()) {
    const name = path.relative(root, file).split(path.sep).join('/');
    const text = fs.readFileSync(file, 'utf8');
    if (!all && !KEYS.some(key => text.includes(key))) {
        continue;
    }
    let doc;
    try {
        doc = imsc.fromXML(text, {info: () => false, warn: () => false, error: () => false, fatal: () => true});
    } catch (exception) {
        doc = null;
    }
    if (!doc) {
        continue;
    }
    const extent = /<tt[^>]*\stts:extent="\s*([\d.]+)px\s+([\d.]+)px\s*"/.exec(text);
    const ratio = extent ? Number(extent[1]) / Number(extent[2]) : 16 / 9;
    const events = doc.getMediaTimeEvents();
    for (let index = 0; index + 1 < events.length; index++) {
        const start = events[index];
        const end = events[index + 1];
        if (!isFinite(start) || !isFinite(end) || end <= start) {
            continue;
        }
        const isd = imsc.generateISD(doc, start, {info: () => false, warn: () => false, error: () => false,
            fatal: () => true});
        for (const region of isd.contents) {
            const opacity = style(region, 'opacity');
            visit(region, region, opacity === undefined ? 1 : opacity, ratio, [name, micros(start), micros(end)], lines);
        }
    }
}
process.stdout.write(lines.join('\n') + '\n');
