package com.github.auties00.smalt.audio.opus.internal.celt;

import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the CELT encoder and decoder to the pure-C libopus 1.6.1 reference (float build, no
 * intrinsics): every expected SHA-256 below was produced by the reference with the harness
 * {@code tools/testdata/opus-oracle/celt.c} (its "enc", "raw" and "bit" modes, driving {@code celt_encode_with_ec}
 * and {@code celt_decode_with_ec} the way {@link CeltEncodeHarness} and {@link CeltOnlyHarness} drive the Java
 * codec) on the same inputs, so a match means bit-identical packets, final ranges and float samples;
 * {@code celt_goldens.py} next to it prints the lines below.
 */
class CeltGoldenTest {
    private static CeltEncodeHarness.Config parse(String args) {
        var v = args.trim().split(" ");
        var i = new int[v.length];
        for (var k = 0; k < v.length; k++) {
            i[k] = Integer.parseInt(v[k]);
        }
        return new CeltEncodeHarness.Config(i[0], i[1], i[2], i[3], i[4], i[5], i[6], i[7], i[8], i[9], i[10], i[11],
                i[12], i[13], i[14], i[15], i[16]);
    }

    @Nested
    @DisplayName("encoder and decoder against celt_encode_with_ec / celt_decode_with_ec")
    class Raw {
        @ParameterizedTest(name = "rate ch frame bitrate vbr cvbr cx pred ana lsb start lfe mask silk inv sch loss = {0}")
        @CsvSource({
            "48000 1 960 64000 1 1 10 2 0 24 0 0 0 0 0 1 0,4211b566db9325a5f855ba9ad4820fbd027f3460260db53d4f22c619ca131692,e73429cc5e425bca2192e29d18b7e148292aa007121f04e6c791efa4b6904a59,1462616e6eed16ff07c2c883f89577df807e95bccf15295f11cd726a5ecf2c93",
            "48000 2 960 128000 1 1 10 2 0 24 0 0 0 0 0 2 0,6f00cbfe933772fcd926ff2fa32e4a302c3b4976f811bc807d1d3f494bffb903,dae87650703a1a6a165878c6d3b9b5c9fefaf2df6068582b0fbb27adfb993e2a,dad6a3b8ef5951915655d78d19dee901e25b1dde30ee629654a156ed4b72fb4b",
            "48000 2 960 128000 1 0 10 2 1 24 0 0 0 0 0 2 0,4cffb8ed68bd5c7d714074be82971365a684a1b569ca99b656e021052cdd71bc,156ff73929458a1f6580ed686c00ae684493cb21a9de80bffcf592cb893441e5,1b1f1eea9029be1937d5fcbbb250ee4e2a94d4c0baa2134e618f847b2a2d42ea",
            "48000 2 960 96000 0 0 10 2 0 24 0 0 0 0 0 2 0,e863a48cc0e3b063ac6363bb5362a0493735163d742045996ad3ce07b1777e4a,49083bb5c4fd545745dfef4d07a77f08d572c1f3871e51d55f5a805976b3c629,e995aaaf3ffde054bfa8dc54fcc7a3e971a59c07088543fb10a97c8c9ba345cf",
            "48000 1 480 32000 1 1 5 2 0 16 0 0 0 0 0 1 0,c2e26f63a7cd543cab067f2876b1e2e42096df9e0996bb7dba176691c50a3353,7559bfe68918abd1ec3e5a74367480dcaad23d18759709a75dd3dc4c932b93fc,701be87834efe8440189983068833c0e6b292965d8e2cd0ee72efa8a4a5c90c3",
            "48000 2 240 64000 0 0 8 2 0 24 0 0 0 0 0 2 0,88d51b0e88853b43bcdae40631f7b6cb0d691ec3ff7f7e645568f2ed0e8d7f0a,ae90eed251f1fef9cbfadc94bcfce72025b3e095c7f80730ca62f641b792ba49,30d79e459b722c3421589194d6b5d536c3c74c8308614d1c38eda3aa940dd1bf",
            "48000 2 120 256000 1 1 10 2 0 24 0 0 0 0 0 2 0,559db373934133ceea3fdb3ab7ccba5002384f57152084b80af6c5dab6a9b5f1,a1d7fa601476b5c27a94cb35f4b2df733a453852695d9130847b5c0555e86402,ccd729aa435791099fdcaecd9e6308e7c14d4e5858275fb8c7bec1166bdced3d",
            "48000 1 120 24000 0 0 3 1 0 24 0 0 0 0 0 1 0,18fd8e2312a08c5659f35f83dace94d89e8599fc7ef894db4b41df45ea95bbe0,92c9b50ba15368aa5ca1f934e891eb53b120188362e333a7cf08ba3d382e7286,2762370ac6090b040f3ecca09a4fa86e0feb30de35c3b162531ca47caa32384a",
            "48000 2 960 510000 1 0 10 2 0 24 0 0 0 0 1 2 0,ba3fe1eda34ec2ae2a677975d9eae608d9b0debf6310fe6689218119e3a8d31e,c9b9fecffe37bd81e902d8fd1a850fa72e857fc42b6dc70ffe01a1d66d3d8cf6,7dee87f7ebb8bf6884dde65593d381d2a95e524f0ae6a3fb7ae7b57a5c67c364",
            "48000 2 960 12000 0 0 0 0 0 24 0 0 0 0 0 2 0,2d45442e10b45cdb555007482a802e356eadd2a202a41f95beb8a69a10606e14,3244463f16a06ccf5726725d0fa56cb554c0319f68b2eb991c79636ba2549aaf,509449d226dd5f32351781756d9e9c623a859fd0a4fd22f54e710258f6f1252c",
            "48000 2 960 48000 1 1 7 2 1 24 0 0 0 0 0 1 0,37b711cae0368edb6ff2a988b47fb0877548c6597fbc3c85baec7478cfdb0a98,84d5ec22911571b3863e4adb89bf5566c8da3321ec500e179966cead9f71a273,a0aa4d6e1853d9e1c31a03b2ee88a986c4a263bec7aa3f2a50c2c979cb6dcd18",
            "16000 1 320 20000 1 1 10 2 0 24 0 0 0 0 0 1 0,befc13ce44064541386efa1e388671c22ab4ca8cee5f61ee32a3cc0cb2e0bdef,4fa79278c39210a60c44f46dcbb568c62d2fb4a3070979fd4529dddbf1669bce,5723eb294bb31cc30d2267f076a09ab184d46b82be95a93a61c2370f5cf0e23a",
            "24000 2 480 40000 1 0 9 2 1 24 0 0 0 0 0 2 0,82d1986b4a4dc8f0612e98fdb9fe8e7830819e062b14fa76984ccda667bd891c,bd16cc6215900c6f08d05d30adb98b97c59bff2638d2ac7d7e4396bf75c2a026,86d7c478b2192fc9c423f028f06826a02f7fcccbc7d3c60b8f9272de46dd05e3",
            "8000 1 160 16000 0 0 4 2 0 16 0 0 0 0 0 1 0,a90c9a5aeef9211d326473e0b06b8e9ea1c214d014f66efdbe7641f74ba56ff9,1ffc386ac419fc071246a54d0b12ed01cfb93899ffb0490a2803ccf46f48e7a3,efb42123d455390aaaee0d0deffc3d5830dba4ae2cf566440ed6eb02fad5f2ec",
            "48000 2 960 32000 1 1 10 2 0 24 17 0 0 1 0 2 0,9e51648bbd0322a595f2b8934e5f43b24568cd077dfa36cc44f3415519526a52,15a30f15d1282be2d152005a70bfb3017915b16edab032aabdd5b0ac9d9b2ebf,33728253b8323bc7673ac1b45390846f63529f01b0bd2c571b861414c453c058",
            "48000 1 480 20000 1 1 10 2 0 24 17 0 0 1 0 1 0,d15d6077c709f15ad935bf0c9cbaf316c4c3a3f238db28177aa4d5f8d12ac7c7,edb9e17d223b13dce816a5f7d6b8747d44bf4df5baca6e931be9248d09aa14f9,3fa971098208d846386163c6dcd002b4f2e19742925fcd4a1fe36f21f612f2a1",
            "48000 1 960 64000 1 1 10 2 0 24 0 1 0 0 0 1 0,3858745de198dee95164954eca199ab4ee45d7215f245fea25c0adacfc2d80b1,3217fe2b9fad1a7a544c438c9e64001fc4caf42d9bde65a2ec8934b95119538c,4df1a7b8d27b6b453b727788815a29f566e75c5e9b5e3a3141f2c9a62c194ac3",
            "48000 2 960 96000 1 1 10 2 0 24 0 0 1 0 0 2 0,fdbbb086f1fe05bf984a8ef8a34fe480befb679d8259a03a7c3c43d3cfeba7bb,219dc1bfea03b3649b9ba22f2d2be7b59e09b374886b0fc0ca7ff454038530c4,6b91e6bfe0c264fd2856031e9d635837766eb87b2a88d1c3c016c8cbd479c1b3",
            "48000 2 960 64000 1 1 10 2 0 24 0 0 0 0 0 2 15,c036b33f329a8b231a37999a9e4555daa52c4c7b01fe8ccde85b6032127206fe,9e6ac4fe273f9464ab18f99780d6fff915852736d0e9f1aa33655c62ef12733c,7605cad9480fd40cf8ec398965e52e10903b4d087b968e15a2187f4ce03f74ce",
            "48000 2 480 64000 1 1 0 2 0 24 0 0 0 0 0 2 0,1c5f157db2a17b02adee5c7ac2846f818c47f1b356ccb0f99f7022b7f0ceacb5,7d8fa577c70ed6e8cd46e31f9c88db13f045eb15ba0eb12fbd8c8758b4e8ba93,0b83dde063f41f7d13c7157ea21f8c32661e5970c164651e5ae84b6f6df29e4f",
            "48000 2 480 64000 1 1 1 2 0 24 0 0 0 0 0 2 0,2af2e2e3aa7433b6f9bcb73569b5eeac6e60bfca488d6a42c9e6358446f0a98e,b1536235fd52e945fdc906e2d1405ded09089438ab4bc5dfdfc46b67887448ba,c911f9719e5aa75365ca997b896a533a3976e675ece0b239e50456ea06ad563b",
            "48000 2 480 64000 1 1 2 2 0 24 0 0 0 0 0 2 0,7ee3fbc6fab2f1a4188660fc8854cd925bc0dba153d548db2adc20d236ce8257,a20bc28fe66b0bddbdc1edcc24837e9bc20c9bff3f49639b6d4aed78ee18ae9b,f055ec0fcf96a883732fe307e7c24729c96889ec9b8a14f16af257b34174101e",
            "48000 2 480 64000 1 1 3 2 0 24 0 0 0 0 0 2 0,dd8e435c954d89869a9afd6f776bd6ac68d3ea4007fa2531ef4c7cd70cb078b1,3a366467a76e0ab4fb0fa768e07d1081a67d0d929d55cc9e695352a028a1856c,d254c4b3b81141be0d2fcd65d608fd980533e34cd7ecef63a55f2225c391e611",
            "48000 2 480 64000 1 1 4 2 0 24 0 0 0 0 0 2 0,3908b4b98ee3519f0850c2c4ecc40ece59cb5310bff6ed0f43059d8112430b21,0fb7f50df040307c69ebdd029c921e488949b3d21a89145c1d1f8130b6c0e6d7,c79e07f4b27edfa6c25c014397052a129c9d4c608d9d2b15c0e63b12570d81db",
            "48000 2 480 64000 1 1 5 2 0 24 0 0 0 0 0 2 0,16d8b1bee46fcb85f04d0a9237c20f128e02824053e54d45f050e2ed5b2c8e43,7a4628f3ec2b83631e39e7ef3fe94e76d658300b53ba8ba5016b2280efb69c96,8faef567706bfe38be36634553a4ee2664ad413079812a1d168290efdbea8598",
            "48000 2 480 64000 1 1 6 2 0 24 0 0 0 0 0 2 0,16d8b1bee46fcb85f04d0a9237c20f128e02824053e54d45f050e2ed5b2c8e43,7a4628f3ec2b83631e39e7ef3fe94e76d658300b53ba8ba5016b2280efb69c96,8faef567706bfe38be36634553a4ee2664ad413079812a1d168290efdbea8598",
            "48000 2 480 64000 1 1 7 2 0 24 0 0 0 0 0 2 0,16d8b1bee46fcb85f04d0a9237c20f128e02824053e54d45f050e2ed5b2c8e43,7a4628f3ec2b83631e39e7ef3fe94e76d658300b53ba8ba5016b2280efb69c96,8faef567706bfe38be36634553a4ee2664ad413079812a1d168290efdbea8598",
            "48000 2 480 64000 1 1 8 2 0 24 0 0 0 0 0 2 0,4ed94f065ee4e118dfaa2a728c767be8b6a082d42df1b98c555bbf6f756985b4,d0d69901937863ed78b69276602a25a34bafd612840f29fa9799710be4f233d6,507558a4095b7340580ef29c90fec275a3f262bc4ed44cdcf977575672ca8209",
            "48000 2 480 64000 1 1 9 2 0 24 0 0 0 0 0 2 0,4ed94f065ee4e118dfaa2a728c767be8b6a082d42df1b98c555bbf6f756985b4,d0d69901937863ed78b69276602a25a34bafd612840f29fa9799710be4f233d6,507558a4095b7340580ef29c90fec275a3f262bc4ed44cdcf977575672ca8209",
            "48000 2 480 64000 1 1 10 2 0 24 0 0 0 0 0 2 0,4ed94f065ee4e118dfaa2a728c767be8b6a082d42df1b98c555bbf6f756985b4,d0d69901937863ed78b69276602a25a34bafd612840f29fa9799710be4f233d6,507558a4095b7340580ef29c90fec275a3f262bc4ed44cdcf977575672ca8209",
            "48000 2 960 160000 1 1 8 2 0 24 0 0 0 0 0 2 0,bb738c1c274c07f29afaaec54d0b451734d7bb9b8d9e519682d866bafddfd6df,30691fc17356152a3ee9c36d66208c5b9c56e983f2f01b51c540da6aea09811e,d1b9b271b273be8f2cd6a4c0962fca6812f1ad5a41060e40ef75ecf2a866395a",
            "48000 1 960 64000 1 1 10 0 0 24 0 0 0 0 0 1 0,d3c9532dc816a346eb1563d9e65a156635ce4488e6b9e8f7b1b97495c99f75e9,89ab6fb4a286cb7a59465ef7b1f0c0774d825e21de88403cbf77d50299787128,e3a7a18ce4de2346eebc3c2d942715f9c6f0d44dfa3f9ec6b2a9688fa499ade7",
            "48000 2 960 64000 1 1 10 1 0 24 0 0 0 0 0 2 0,279cc16d8c2a84c5af7a2ed8e6b69b13cfb71bfb3d2b1da1953c7f0a5ed5ad6f,e0c8e41dd3880fe14ba59d5bee87b78144d480b0df7b57c0e85a862d4cedb502,c2a09a7fb8f50b5a9609610d5f6861cd9fd47d0636641d96e9b59daf2e109cc8"
        })
        @DisplayName("produces identical packets and decodes them to identical samples")
        void encodeDecode(String args, String encoded, String decoded48, String decoded16) {
            var config = parse(args);
            var pcm = CeltEncodeHarness.signal(config.rate(), config.channels(), 3.0);
            var stream = CeltEncodeHarness.encode(config, pcm);
            assertEquals(encoded, CeltOnlyHarness.sha256(stream), "encoded stream");
            var packets = CeltOnlyHarness.parseBit(stream);
            var frame48 = config.frame() * (48000 / config.rate());
            var at48 = CeltOnlyHarness.decodeRaw(packets, 48000, config.channels(), frame48, config.startBand(),
                    config.streamChannels(), 9);
            assertEquals(0, at48.rangeMismatches(), "final ranges");
            assertEquals(decoded48, CeltOnlyHarness.sha256(CeltOnlyHarness.toLittleEndian(at48.samples())), "48 kHz decode");
            var at16 = CeltOnlyHarness.decodeRaw(packets, 16000, config.channels(), frame48, config.startBand(),
                    config.streamChannels(), 0);
            assertEquals(decoded16, CeltOnlyHarness.sha256(CeltOnlyHarness.toLittleEndian(at16.samples())), "16 kHz decode");
        }
    }

    @Nested
    @DisplayName("RFC 8251 CELT-only vectors against opus_decode_float")
    class Rfc8251 {
        private static final Map<String, byte[]> VECTORS = new HashMap<>();

        private static synchronized byte[] vector(String number) throws IOException {
            if (VECTORS.isEmpty()) {
                var archive = Conformance.vector("opus_testvectors-rfc8251.tar.gz");
                try (var in = new GZIPInputStream(Files.newInputStream(archive), 1 << 16)) {
                    readTar(in);
                }
            }
            return VECTORS.get("testvector" + number + ".bit");
        }

        private static void readTar(InputStream in) throws IOException {
            var header = new byte[512];
            while (in.readNBytes(header, 0, 512) == 512) {
                var nameEnd = 0;
                while (nameEnd < 100 && header[nameEnd] != 0) {
                    nameEnd++;
                }
                if (nameEnd == 0) {
                    break;
                }
                var name = new String(header, 0, nameEnd, java.nio.charset.StandardCharsets.US_ASCII);
                var size = Long.parseLong(new String(header, 124, 11, java.nio.charset.StandardCharsets.US_ASCII).trim(), 8);
                var padded = (size + 511) / 512 * 512;
                var base = name.substring(name.lastIndexOf('/') + 1);
                if (base.equals("testvector01.bit") || base.equals("testvector07.bit") || base.equals("testvector11.bit")) {
                    var data = in.readNBytes((int) size);
                    VECTORS.put(base, data);
                    in.skipNBytes(padded - size);
                } else {
                    in.skipNBytes(padded);
                }
            }
        }

        @ParameterizedTest(name = "testvector{0} at {1} Hz x{2}, loss every {3} (burst {4})")
        @CsvSource({
            "01,48000,2,0,1,e3ab9b922eae132c51242342b85233fd5ae573423d02bbb69f9490cf0553453c",
            "01,48000,1,7,1,a76075f365c5b605a80a6b6a5eb5d58224fadfed0c2ebd6a8205cfacd6aa778b",
            "01,16000,2,7,1,b90ee5fc8b544933d9d1aca03290a42e141bb360b5955cfa19506d142945c2d6",
            "01,8000,1,0,1,9de2a277b93392ee3cf4ed2e5c2b47f7087d0d81d17cbc1164bf0d49bd0fa513",
            "01,24000,2,7,1,b9b7e7b4d225a21591b8fd981042959bc9245e881b80da15f39c89d909257cc6",
            "01,12000,1,0,1,5b5ba0bec613cd961b335add94682c68f87ffd86c584dc5e75ebcb1048b90f99",
            "01,16000,1,0,1,5f5fd9fcd1f70a6849b6457a516e2aa3badb323927419a5ba431e0693650778e",
            "01,8000,2,7,1,2f0587c0a05086520858771c34106c23d73439b10b306bef02571c84504b970f",
            "01,48000,2,40,12,c615c1e37c3914d32f1e8095a5699cc66b29f1099a3a3ba8825108028c4bc045",
            "01,48000,1,40,12,4767990d7dcc64b0b9613613b391fdebb77308c10f5da0feafb4da3bcdf3e73c",
            "01,16000,1,25,3,1d02e1f8cbf668377cc328ad71bdd7b9b69d92dc830e44f55715f27b579b7a80",
            "01,16000,2,25,3,23d8ffe8bb36d7115da2335bf9022fd769288375b3f18d79d65f0c2ca7f1e89d",
            "07,48000,2,0,1,81ca25a9c768a2bde1015d3a35b8fc487fbbcd6a72b8454c129dd347a7a23656",
            "07,48000,1,7,1,6b8e4e8d7d9f50ab5a94c28411047ea3105e095d89537180e7a7365bb734aa0d",
            "07,16000,2,7,1,eb231bb3edbc7f7ef83bd16bddab5dc8b05a416232c598e82abb869331ffe391",
            "07,8000,1,0,1,29ee96fbcd7e1e0142c6addc284e4a332f0428ea0f0c9c75fb7c9e846b3341e0",
            "07,24000,2,7,1,0f11b6ea72dcc138502043ea5647a31145ad4e5d0bf9680029282aecae10425f",
            "07,12000,1,0,1,30d502db9bafc958b7e775e31b2cdad9ca887aaa3bb76d0de50312713c10ab14",
            "07,16000,1,0,1,3b50fd2a627767fac7a0cb5cc802ea0d68f1a8945372b73a2c1d674ae1a44d5c",
            "07,8000,2,7,1,8684af7184f2db00b1e0c1df3c0d90a8d7b7297307df033e5a93902cf561a83e",
            "07,48000,2,40,12,a6c92da1f0befbbc246c9c1d548342f81275484f18ece8d7af8964cd23211a9d",
            "07,48000,1,40,12,e1a9a3493df396e9620ae6e8342a753e59d294fc96f1ae723bc581fe9a198539",
            "07,16000,1,25,3,73c193ad55df8c9a66f7c8054cd8cfab84f2faef8db1e90215d2d3c5a6edda9a",
            "07,16000,2,25,3,ca3993d574297efcae3450dd1e470ca14aac691707af4841262ce89768f5ac60",
            "11,48000,2,0,1,7ad8c273395b184d0a14caae54e948d91c38101267fab7d4943543a039d9cdfa",
            "11,48000,1,7,1,bd4f2adcf6867a6ebc54920997c6e41de26d7f753ce87d18d4e0214548b2ea81",
            "11,16000,2,7,1,735aed98d8618c9f16e9286c9b3628cccfd691d408c812bfc255ea45248ed87f",
            "11,8000,1,0,1,3a9b2fa32a4f2e7e9f9bf1e4acb965e0ba3c3ef7812bfd5548b4aed7f344aac3",
            "11,24000,2,7,1,c5db83ad4e8c332163cf8396c252b371b8516e32834a0fee826a8884cccb0638",
            "11,12000,1,0,1,bace102a7e5c60eba77af7b14d718844542afe0f534f0681e4faca1cd571eaeb",
            "11,16000,1,0,1,2b8c4de1e0288688a59bcebc90e308b22f34259ba1791ff3ebbc43e738f36043",
            "11,8000,2,7,1,49717ed9f6770be462449aa0703e361a6ac7c78be19940c248c4fd8f924b7170",
            "11,48000,2,40,12,da54aa7b36f84d71933ed3bc59817ccad0a4d3d7afb8feb5b2356f2bda20f3bd",
            "11,48000,1,40,12,31b1531df49cdcf470fbf6e14a78e1925f6a98cf59a06aa8db5df81deaa9a7f6",
            "11,16000,1,25,3,39f6ab9070f3fd476e916d74b3f703a18840380b867a4fbf7a3f6c2f32d23273",
            "11,16000,2,25,3,95c1c8d6a80d05321ca9e65e46f67b8f8c79f178d515e510b2f6556b3183bce6"
        })
        @DisplayName("decodes with matching final ranges and identical samples")
        void decode(String number, int rate, int channels, int lossEvery, int burst, String expected) throws IOException {
            var packets = CeltOnlyHarness.parseBit(vector(number));
            var decoded = CeltOnlyHarness.decode(packets, rate, channels, lossEvery, burst);
            assertEquals(0, decoded.rangeMismatches(), "final ranges");
            assertEquals(expected, CeltOnlyHarness.sha256(CeltOnlyHarness.toLittleEndian(decoded.samples())));
        }
    }
}
