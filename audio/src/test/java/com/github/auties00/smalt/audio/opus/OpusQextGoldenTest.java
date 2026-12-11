package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.testkit.Caches;
import com.github.auties00.smalt.audio.opus.internal.OpusDefines;
import com.github.auties00.smalt.audio.opus.internal.OpusMultistreamDecoder;
import com.github.auties00.smalt.audio.opus.internal.OpusMultistreamEncoder;
import com.github.auties00.smalt.audio.opus.internal.OpusStreamDecoder;
import com.github.auties00.smalt.audio.opus.internal.OpusStreamEncoder;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the quality extension (QEXT) of libopus 1.6 against the reference built with {@code ENABLE_QEXT}
 * ({@code --enable-qext}): the encoder with {@code OPUS_SET_QEXT} at 48 and 96 kHz, single stream and 5.1, and the
 * decoder of its streams at 96, 48 and 24 kHz, with concealment and with the extensions ignored, must reproduce the
 * reference's packets, final ranges and float output bit for bit; so must the decode of the RFC 8251 vectors by a
 * decoder of that build, whose band split gains round differently from the build without the extension.
 *
 * <p>The inputs are cut from the decoded RFC 8251 vectors with integer operations only, with a 32-bit LCG adding white
 * noise up to the Nyquist frequency so the extra bands carry signal ({@code gen.py}'s {@code high_band}).
 * {@code tools/testdata/opus-oracle/qext_goldens.py} prints the lines below from the {@code qext.c} harness of
 * {@code build.py}'s third build.
 */
class OpusQextGoldenTest {
    /**
     * Name, input, rate, channels, family ({@code s} for one stream), application, bitrate, mode, complexity, frame
     * duration in us, {@code OPUS_SET_QEXT}, then the SHA-256 of the bitstream in {@code opus_demo} form and of the
     * float decodes of {@link #DECODES} (one stream) or {@link #MS_DECODES} (multistream).
     */
    private static final String[] ENCODES = {
            "q48_320 hf48000_2_3 48000 2 s audio 320000 vbr 10 20000 1 c53ad658cb86f6f9d8f7eb75de0dc52953b3c6afdfc6091adb497081483d7ee1 8585c431cc3a95086100db7a867abc84c99f32166d79932a4a955f773de67086 e273d00abb1efd80100334cd89f2085b6647b784c4c960fabbbfccfc0f04fd19 6b578652f6dd2ffa8b97de319e0016c80241e724f772feb641b3cdd60e896626 419c3e8388dae86693ce2789addd323cd652a604b83646d1bbf3ab8bb86d4646 5b4953069d09ed033f30d3c23de2ae35db16f5830816ccc31aeae3f27ef8485f",
            "q48_510cbr hf48000_2_3 48000 2 s audio 510000 cbr 10 20000 1 7b9585321745d55dcf32a5128fb2606d34e23f7648c1935e126454d25f1cd84b e61a9e9322429ac445842e59dc9454d237272a38a0e6ac83f2aaf2b0cc2b5704 e30f96113f2972621cc6b6e8b8428e5abc560bff510a05a7a02d3fdc21b7b86b 993579d13af466299cd8c4daff1e3790f830f93f37382a1ac56612febaffbe28 2cd5d234d4142a3c485aa700f9d0bf845477444748c25d6e2d9e0fde1b4bfd7e 105c209add8b0ff041fcc1ad4da0397237dc09c203458c16e2bcd5fa73c7861d",
            "q48m_256cvbr hf48000_1_3 48000 1 s audio 256000 cvbr 9 10000 1 ce569314007ab91a071c82b0ec97a4a65820954a45600ccd366c5ddc47731509 bb92fffb4376a513e8e354d3e439340e12966bd7ef07b4c0c64369cf1ae41f13 543b5802687db864d224d22d087b212144323b8bfcde0468420acc4a67424437 a2b20f4e4723ffbbc3a54a444047cc3faf6b9c5b589af61754d96cca38555c55 426897e68ea8a08aa1f1d663e4409907ea18ff6069f88b330919b6e4019d6643 e7d4aae25d127c94507befd6b1e93d79b00948aa7f928724db9317fc4c8039f8",
            "q48_max5 hf48000_2_3 48000 2 s celt max cbr 10 5000 1 d477005d9aea636ba53d1c3e3a7312839dab64eed9bfd5afad10705ed90207c6 eb2dd203e93740590e5e29474cf516c011c05a26aa3e3a6501544644f67a2ccc b937554de9494095e7836c84297dd5a49d9dcd8c44c37102a98f3be482ec8fa0 9e1d706112a2f63b4a24afca184ba13431bc683a0e8346a9de5b4668928c335a 85e6d702188c23c985a10b8577edf5720d1cb0e9ca4d9c6c877a6be403bfe993 38eea9fe6a555a2129f92137ed153c35b9779b459b108991810474ab416b21b2",
            "q48_40ms hf48000_2_3 48000 2 s audio 700000 vbr 10 40000 1 ab37fc7cd334233ba772449add6448e82aa09dfa7970d5ce68111b1c6d34dd8b 11cfc5a183fc2d08a4e337af22dfe4510aff80cec1751b51b9bb168d7916c764 cb0dde7ecddacfbeebfa60cb2892155c52e37a2a263a1e4a6fae9a0469ea67e7 da3137a206a3c356600edbc085496ea39c4bef07dbcf353c2ef464ffb0b761b7 85d0e42e2313f423c28f9be815d1bb6e21afe6edec81660b74a41a28d5b7f1af dde1e86c7bde124138005c06dd5bcab3b59c72835d663f9fedf3e686387f5455",
            "q48_low hf48000_2_3 48000 2 s audio 96000 vbr 10 20000 1 6e9c701d3b05d79bdd27e497b254449743cb4f4b5228de9dbcbfda7ed71e624f 1d3ab646316308e9430be21b377a972428df2c26ba3af851ca37fe3a71b9e923 ac2872af8efd937636f179ab7de4f3daf19ffaca186d5e94a8e31df2ee538691 ab4eb1cba83ff54eb793bc1faed440f28fc1009d8e4816a0ec907ce9857578fe 172eb935a747e89097753e537212d02d8dd19531a468aac239c4ac99b7a18b9d 2dfbde6b1f5cc8d5410d069e21cba28530db9b1cfdb2d00cc0603b6aaf653bb2",
            "q96_512 hf96000_2_3 96000 2 s audio 512000 vbr 10 20000 1 4418a5cd7028868cbc4957386f33fd6002062de53a15ffaf8a0bff6953e3996c b69a75a576b7776c7523a6e7e503b8e652c9770af1b56a225aab5ea41133d9a0 74d6f8819a3969395db8bd8980d4bfb7bcb6db3aeb35427faa1dbeb9784f272c 449106991cf89243410739592d0ebb849d227ee4a779768db56ee60d5477c8cf 8b840a1ca71669ac61d38847833b7979433deed8d438a047dd2a3881f12ebcd4 d0fd5d4e635cdaccbdb124b2ec22327b3b15e9aac1a832ca212a711313ab9604",
            "q96_off hf96000_2_3 96000 2 s audio 256000 vbr 10 20000 0 6d78da4118101b2c5a55b491fd1d6d9608b7928fa497575d7db1f788fcef253f c886bbb53bc74e59c7b1abeaa97b793180bf81848d5bddf5bf278fa1e1c96192 6ad05b3f5244b347b1075cc24c8b85a5923fa5c1a556556fdf63ac716608790d c2d6d3cb8d769fd8f7ef87d59daef14c7207733c402cac22472a46b5c27cadc8 c886bbb53bc74e59c7b1abeaa97b793180bf81848d5bddf5bf278fa1e1c96192 8abfbbdfdc8150eb0e65bd3992dec62c2b9534935b5089ce31a2c67fffd9d85e",
            "q96m_400 hf96000_1_3 96000 1 s audio 400000 vbr 5 5000 1 d23bb6745ba61b08a6903646d1201cd6a246bcf869b0b0bc71cc35d5f7f35226 fde30bd2a48da7832bb10a3dde824f4cd0a2b6d4aa19d4a329c6456e7d79eba4 34346476c99d34310c97589079045ed055d4a847427ea7bfb00bbda7f392ee72 091ca4f52411e849391b4646880705cec0e4498528a4a6127212dbacc9bdb93e 20feb5a9c4c5977088cde3220abe773e08b6a49a12856c872f743f2a966107c5 20419aaa76cefa5e47fc7256ca0f4c577faed3eea41bae1394188ca493652b56",
            "q96_celt2_5 hf96000_2_3 96000 2 s celt 640000 cbr 10 2500 1 00faa1b0f378bca3293cbf6077714ebc91b14b22211c2996cff579537faab07c d7e61f5321e7e8c0edcfa35337ad431a895b69a3ab98d03bed75cd6a1d45d9dd b110d0cb470a1d7fcabbb8186551889cb8b8158f21870eba873f693922a3a61c c8a82b99329a84242ad20852fe130800efb7640d070e701d681c0e57ec64f0f1 476ced8e735377a41f9b303a73d89c8395a99b32493d435b5f59135f75841ed6 6ea2d7b176f3bcd4953052b935d650b43051a2d90d82597709cbcb4dd5e837ca",
            "q96_60ms hf96000_2_3 96000 2 s audio 1000000 vbr 10 60000 1 c6e9700e7d4d2a5e7796b8884a8fc99a9f4cc32e44ff88993cbc9bcb0c1b5052 7e2ae5092d1eade25f424c2764f1f99474ca248792b7a63aa9fdfa169d597b15 c593f9d4e351ed9de632ec43a0160b7c28dead433d1bfc5ce3a3c5d286d2b5fc 0dcfb9f473ab06762dbc6bd32f9191c68c3965c05b0e3a858557dc4f494bede4 e7f2c7053d185ac2a2415c878b38df72fd35028de46eca586042a34c8646d5ba c3d4bc642cc589cf5f28bacf036132a532dd1fe2da4c1d3acae527932602b11c",
            "q96_c0 hf96000_2_3 96000 2 s audio 300000 vbr 0 20000 1 de9a8a8f8b426cbab7bc3523aada159197b7d422e38fadc4f82f22eeec116c44 7bde5424b08f42536001c044f05713a6f581f50eef86b490b96cb80409d03450 f9562707f90577847432540d0f3e3490e178459d76ddfaaa14c8cf0a30c625ee 57eed00e8345ef4a0794eb77bde795b35513315ed4706863cfa4e717b6fb82a2 a10dd3dcd913119653cebdf908a2b706c33e75a88af98687875f9f30c22f7b76 4f7b71a0e39edccb32f77d499736a533670cacfe13e7c64ee3500178b9eb009b",
            "q96_voip24 hfspeech96000_1_3 96000 1 s voip 24000 vbr 10 20000 0 e6fb3d52c829fc069418a809c87f2466f1fc61fe77e3fc6cbedd57c236a449bf 0f1fcce1e761253cbf43bb271fea858a389902dfe578ec88e0c247f801ec4794 09494947d212ee6177c6e30eee8dd6cb27dbb10478fe62ac0f2663866e99a3f1 4bf530184ccaaea8c6abcf7cceee2748909747bc8323b0ac0d51920577a0cd8f 0f1fcce1e761253cbf43bb271fea858a389902dfe578ec88e0c247f801ec4794 d71abfd722d0eaf16b31e857456d93a0c00619a176089a57ad171af962b91037",
            "q96_voip48 hfspeech96000_1_3 96000 1 s voip 48000 vbr 10 20000 1 8a9bd61d005d8a1ca1345dcad8a92c36cc23e1ddf00f043672746cdfc6afe181 4f578ed28df685839fd5089cf3df2e529aa223f0a9fa7bc5b9aee8b7a6a3a6e4 a97a8768bdf61d80e322a44411d242a6a2ed06851acb1fc7ffc9ed50c542ac35 92330248e9c48040ab473a1db90ea32559cf829a302d6cc65ce7a0ef8f8e9e38 4f578ed28df685839fd5089cf3df2e529aa223f0a9fa7bc5b9aee8b7a6a3a6e4 f8322d17b50e487dd79a2547ca0be4f526c494325377d842f206a1fc6e5d2cef",
            "q96_silk hfspeech96000_1_3 96000 1 s silk 32000 vbr 10 20000 1 6e96eceb85774a4ff6f9e8f410470ded6a24e98abb6d6400379029b9c5b4e1e0 080764c49e3297453797bc8a4fdc68ade03b9f8bebc44113cc17646b493504d4 02a3078dcab81565bcaadf7cc948c2e1a6bc186039dca929436b41bc40a34042 a511f504e6fed83f660838df17b879257c857ee0d93bfb211c20523f6cf9958e 080764c49e3297453797bc8a4fdc68ade03b9f8bebc44113cc17646b493504d4 d9119be7c98772c3b4613f4d4a19d4ab426af5da008917739e8fa7546c9a377d",
            "q96_hybrid hf96000_2_3 96000 2 s voip 64000 vbr 10 20000 1 0a7b749e362176f629deb30d181c72b4608ca12696c8954ebea507421fb8fb67 5bc923f644fcadc9668021040375ce13f9520740ad73cf7d8a5047e8cddc221b dcd12be176a4525d62b1fc2613d0f4e3635e17056f24b25c4882d1acc1dc09dc f38683c2a0c987691492b727fd2983f17b269b87c3f2cca996fc3696ab52396c 5bc923f644fcadc9668021040375ce13f9520740ad73cf7d8a5047e8cddc221b 9a478fc203549e7c04eca8bfc9628d1cbc48292d9f5adf6a135d802942379a6e",
            "q96_lowdelay hf96000_2_3 96000 2 s lowdelay 128000 cvbr 8 10000 1 6d4073a6f18503ae10b0a7bb660a5af7c31a6abb66b5c5168820f55a28793869 ea9af23bc80f08cc329bae60a9e8c37b1c989dca87a49056c21607d168ab0909 c73f25ab8919abcedd170802b3d09bd36b51c2ba199526c122ff25d99158eb02 050f0d9d3a167a064a6f0084865f048210f86ca25361c260c8710c7674e5d4d2 6c4ebad5f59685c462a9bd558d84d01c93a5af1580b01057d438306251ce5a58 6944483ffac491b86167a481ca0d364bbbf58dcdfc6693685249e6b3a30a6291",
            "m96_51 hf96000_6_3 96000 6 1 audio 1500000 vbr 10 20000 1 eea03e5bf5fdb314ac0fbb9b087db896cb213856c9f17c24222d005fa52ec28f 66c6edc5d52efa6fcd3083dd28c6c0f1d9e31dc432eb85f0305d3ecdd34c7c86 05736928cbed8db4753ec1f81e7e4417b67931522c8145f47ec664453a4c4438",
            "m48_51 hf48000_6_3 48000 6 1 audio 1200000 vbr 10 20000 1 dec901d5ce8eac026fc7ddf7c8617ad60f4fb8883c39b78cd016c0950cb2a110 da1d6d403b299fc875cd974e48324c999c4856cdcc3d9c8ac426bdc9913cf5a7 4361624c1c132975dca90c7913c217bbff8fd351ed15f3b30b5123f09fa53c8f",
            "m96_51_off hf96000_6_3 96000 6 1 audio 256000 cbr 10 10000 0 79b9ea62852525e36d23ac2ac926ccbb1d4380e9fefe25969635d01f691a6dae 6559cfccba992911e469bec961786580dd480d17c1c3a52a472b61b7c7303f6c ae3fb1cc210f379015e67d1ef4545a391dd6877468739e8812113a25d8fd5d50",
    };

    /**
     * Vector, rate, channels, concealment interval and the SHA-256 of the float decode of the RFC 8251 vector.
     */
    private static final String[] VECTORS = {
            "01 96000 2 0 020eeee0733698bc89186ab44a46f88b31234b35497edd0ea121d39719c9465e",
            "01 48000 2 0 9f5c722a150d4b3ece6818ea73c36b57e383e2644feb2f92ebab9e2255135d1f",
            "01 96000 1 7 9cede3c222e5a14685b3f041025f5b8204d1a614dcf557808d76f19906080418",
            "02 96000 2 0 fa6024c6ac8f2da6c9fbfa6759af958b7f46ae1ef8db632fe562dc08365e5ea3",
            "02 48000 2 0 2e622f6d9b84f7101a615f084820fe300f98788942aba74f23f6b0fcff22496a",
            "02 96000 1 7 b1de66749de442a5b387f71a73173050d41df98ff4230ef8738c48639612e32a",
            "03 96000 2 0 f3b13cfcd5892d90603b59f77449c2558c491981aaa136fa569f6b411049778d",
            "03 48000 2 0 cd86b1180003a7825107eccaa39997f003104f5beb668374ded4143ad1892cc9",
            "03 96000 1 7 705139610ff0db9b621b2f0e37df857d398ce528ab45c548340c4be4ef772d14",
            "04 96000 2 0 e822746e6f2e397e3eec400df821a7627bd73f670bd9fdaeca7e3a2714786acc",
            "04 48000 2 0 052723e2cb3bca89f73f7258e5c2f57a83593866e1f978dc1230caac8759b4c2",
            "04 96000 1 7 e901f91bbb75162832f2ecfad3d75ba16afcfa627978987dc87a57af69d0bdc0",
            "05 96000 2 0 4d38d34cbf306548545c8de1bf17e38cfcfb25513b377183a698cc9865fb7e52",
            "05 48000 2 0 187bd745c6a1434b238f829123938d6dc3ffe3ac777f8f646b63dc97cf8825ec",
            "05 96000 1 7 07e85891aac25500851f2538e9bc6b0e129a1ba688b0bc4be6a8b2931fe20932",
            "06 96000 2 0 b97d793347d5a9efd97f81617549e3f1cc76b1714f8d79e2669f4bb1a2e47b3d",
            "06 48000 2 0 3c1784d84691dbea159c8ec6c363a27ea069fb2dcfab23c35485a11f8433a575",
            "06 96000 1 7 8aa51d719790cef389db5d71c405288b2d5e9d97073845d3b7d872c08d8e6514",
            "07 96000 2 0 6f129f7c9221243328ce182d58c45ebcf6260209d074d3acf0464d2275af63ab",
            "07 48000 2 0 aebad28292759550178ea6f89c94c10cc0352c41bf1efda44d5fb872a161f715",
            "07 96000 1 7 3ca1951f3a5acf00ecac6d2d2c60b3173ee85d4d52ce00200450827e214f3f74",
            "08 96000 2 0 0893302196aee74b82677885c3d432d5f1ef1b29e706d3e53388ceab0d6def63",
            "08 48000 2 0 094f0a7d01a3afcc94a6813200d76e41dffa3836a000f6ce1a8a83a5adb0c3a4",
            "08 96000 1 7 f67ff858d6eb5cdcc13bda5cf2a2fbf2bb4cefa842259306f121909aea1bdab3",
            "09 96000 2 0 050598f77de703a026d7cccc353d962fc40a72e994ef1f90a193106323b88f09",
            "09 48000 2 0 fec8b0615c694d8c1b637419f4a9470edbbcd6a22ec97a573c6b9c461bf9f7ae",
            "09 96000 1 7 30846eb6de05e227fff253290b3ac05ab065c4e1697967c9a2aeb59300c48dd4",
            "10 96000 2 0 1f9787bf15d317295f41d7659200b06a228fb6b68a26eaff415e196873e31966",
            "10 48000 2 0 7d35e1b9c5109f2a3e02ca5eceeccb6b53d187aba0c2b064567677c4445e1b89",
            "10 96000 1 7 6e87f2ea0c00e6cce87eccf9bfe41ddf962b3f8323ab594ddb4c63a4d93d3cdb",
            "11 96000 2 0 4765ea1db37d4fb37f1a790d768a0a7384f6a318c5ab1a316c199c1713a42e3e",
            "11 48000 2 0 119a14f982a7e5b334a289005048691126c749ccb6a2fbf574aa06cd5f2c2d32",
            "11 96000 1 7 9b0d747d17c80aff842c05bacb19ab28df8e8fa3b53b8abe9bd51a9a2f0a44b2",
            "12 96000 2 0 93ab360fea25cc55cfd23b8041edd96f97c99d7c5e6a711e46148a81e1e9a3b7",
            "12 48000 2 0 3a586d0d05a2260dea9e542d02f187a2567c64447ea6cedb829bef5db863964a",
            "12 96000 1 7 75944bc11fda808bc21802d950add759f3f8ba28d11b1182ec53b84b77746063",
    };

    /**
     * The single-stream decodes of an encoded stream: output rate ({@code same}, {@code other} for the other of 48 and
     * 96 kHz, or a rate), concealment interval (every packet {@code n} with {@code n % interval == interval - 1} is
     * concealed), and whether the extensions are ignored.
     */
    private static final String[][] DECODES = {
            {"same", "0", "0"}, {"same", "7", "0"}, {"other", "0", "0"}, {"same", "0", "1"}, {"24000", "0", "0"}
    };

    /**
     * The multistream decodes of an encoded stream, as {@link #DECODES}.
     */
    private static final String[][] MS_DECODES = {{"same", "0", "0"}, {"other", "0", "0"}};

    private static final Map<String, short[]> INPUTS = new ConcurrentHashMap<>();

    static Stream<String> encodes() {
        return Stream.of(ENCODES);
    }

    static Stream<String> singleStreamEncodes() {
        return Stream.of(ENCODES).filter(line -> line.split(" ")[4].equals("s") && !line.split(" ")[6].equals("max"));
    }

    static Stream<String> vectors() {
        return Stream.of(VECTORS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encodes")
    @DisplayName("encodes and decodes as libopus built with --enable-qext")
    void bitExact(String line) throws Exception {
        var f = line.split(" ");
        var rate = Integer.parseInt(f[2]);
        var channels = Integer.parseInt(f[3]);
        var single = f[4].equals("s");
        var packets = new ArrayList<byte[]>();
        var ranges = new ArrayList<Integer>();
        var out = new ByteArrayOutputStream();
        var multistream = encode(f, input(f[1]), packets, ranges, out);
        assertEquals(f[11], sha256(out.toByteArray()), "bitstream of " + f[0]);
        var specs = single ? DECODES : MS_DECODES;
        for (var d = 0; d < specs.length; d++) {
            var outRate = switch (specs[d][0]) {
                case "same" -> rate;
                case "other" -> rate == 96000 ? 48000 : 96000;
                default -> Integer.parseInt(specs[d][0]);
            };
            var loss = Integer.parseInt(specs[d][1]);
            var ignore = specs[d][2].equals("1");
            var decoded = single
                    ? decodeSingle(packets, ranges, outRate, channels, loss, ignore)
                    : decodeMultistream(packets, ranges, outRate, channels, multistream);
            assertEquals(f[12 + d], sha256(decoded), "decode " + String.join(" ", specs[d]) + " of " + f[0]);
        }
    }

    /**
     * Encodes an input with the internal encoders of the quality extension build as the {@code qext enc} harness does:
     * frame by frame with {@code encodeFloat}, padding with silence until the coded length reaches the input length plus
     * the look-ahead.
     *
     * @return the multistream encoder, or {@code null} for a single stream
     */
    private static OpusMultistreamEncoder encode(String[] f, short[] input, List<byte[]> packets, List<Integer> ranges,
                                                 ByteArrayOutputStream out) {
        var rate = Integer.parseInt(f[2]);
        var channels = Integer.parseInt(f[3]);
        var single = f[4].equals("s");
        var frame = (int) ((long) rate * Integer.parseInt(f[9]) / 1_000_000);
        var application = application(f[5]);
        var qext = f[10].equals("1");
        OpusStreamEncoder encoder = null;
        OpusMultistreamEncoder multistream = null;
        if (single) {
            encoder = new OpusStreamEncoder(rate, channels, application, true);
            encoder.setBitrate(bitrate(f[6]));
            encoder.setVbr(!f[7].equals("cbr"));
            encoder.setVbrConstraint(f[7].equals("cvbr"));
            encoder.setComplexity(Integer.parseInt(f[8]));
            encoder.setQext(qext);
        } else {
            multistream = new OpusMultistreamEncoder(rate, channels, Integer.parseInt(f[4]), application, true);
            multistream.setBitrate(bitrate(f[6]));
            multistream.setVbr(!f[7].equals("cbr"));
            multistream.setVbrConstraint(f[7].equals("cvbr"));
            multistream.setComplexity(Integer.parseInt(f[8]));
            multistream.setQext(qext);
            assertEquals(qext, multistream.qext());
        }
        var lookahead = single ? encoder.lookahead() : multistream.lookahead();
        var total = input.length / channels;
        var target = (long) total + lookahead;
        var buffer = new float[frame * channels];
        var capacity = single ? 3825 * 6 : multistream.streamCount() * (6 * 3825 + 12 + 2);
        var packet = new byte[capacity];
        long coded = 0;
        long position = 0;
        while (coded < target && total > 0) {
            for (var i = 0; i < frame * channels; i++) {
                var sample = position * channels + i;
                buffer[i] = sample < (long) total * channels ? (1.0f / 32768) * input[(int) sample] : 0;
            }
            position += frame;
            var length = single ? encoder.encodeFloat(buffer, 0, frame, packet, 0, capacity)
                    : multistream.encodeFloat(buffer, 0, frame, packet, 0, capacity);
            assertTrue(length > 0, "encode failed at packet " + packets.size() + ": " + length);
            var range = single ? encoder.finalRange() : multistream.finalRange();
            writeInt(out, length);
            writeInt(out, range);
            out.write(packet, 0, length);
            packets.add(Arrays.copyOf(packet, length));
            ranges.add(range);
            coded += frame;
        }
        return multistream;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleStreamEncodes")
    @DisplayName("codes and decodes the same streams through the public encoder and decoder")
    void publicApi(String line) throws Exception {
        var f = line.split(" ");
        var rate = Integer.parseInt(f[2]);
        var channels = Integer.parseInt(f[3]);
        var options = OpusEncoderOptions.builder()
                .format(rate, channels)
                .application(switch (f[5]) {
                    case "voip" -> OpusApplication.VOIP;
                    case "audio" -> OpusApplication.AUDIO;
                    case "silk" -> OpusApplication.RESTRICTED_SILK;
                    case "celt" -> OpusApplication.RESTRICTED_CELT;
                    default -> OpusApplication.RESTRICTED_LOWDELAY;
                })
                .bitrate(Integer.parseInt(f[6]))
                .bitrateMode(switch (f[7]) {
                    case "vbr" -> OpusBitrateMode.VBR;
                    case "cvbr" -> OpusBitrateMode.CONSTRAINED_VBR;
                    default -> OpusBitrateMode.CBR;
                })
                .complexity(Integer.parseInt(f[8]))
                .frameDurationMicros(Integer.parseInt(f[9]))
                .qualityExtension(f[10].equals("1"))
                .build();
        var input = input(f[1]);
        var packets = OpusEncoderGoldenTest.encodePublic(options, input);
        var decoder = new OpusDecoder(OpusDecoderOptions.builder().sampleRate(rate).channels(channels)
                .qualityExtension(true).build());
        var pcm = new float[rate / 1000 * 120 * channels];
        var decoded = new ByteArrayOutputStream();
        var expected = new ArrayList<byte[]>();
        encode(f, input, expected, new ArrayList<>(), new ByteArrayOutputStream());
        assertEquals(expected.size(), packets.size(), "packet count of the public encoder");
        for (var i = 0; i < packets.size(); i++) {
            var data = packets.get(i).data();
            assertArrayEquals(expected.get(i), data, "public encoder packet " + i);
            var samples = decoder.decode(data, 0, data.length, pcm, 0, rate / 1000 * 120);
            var bytes = ByteBuffer.allocate(4 * samples * channels).order(ByteOrder.LITTLE_ENDIAN);
            for (var s = 0; s < samples * channels; s++) {
                bytes.putFloat(pcm[s]);
            }
            decoded.write(bytes.array());
        }
        assertEquals(f[12], sha256(decoded.toByteArray()), "public decode of " + f[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    @DisplayName("decodes the RFC 8251 vectors as the decoder built with --enable-qext")
    void vectors(String line) throws Exception {
        var f = line.split(" ");
        var rate = Integer.parseInt(f[1]);
        var channels = Integer.parseInt(f[2]);
        var loss = Integer.parseInt(f[3]);
        var packets = new ArrayList<byte[]>();
        var ranges = new ArrayList<Integer>();
        for (var packet : OpusVectors.readBit(OpusVectors.directory().resolve(
                String.format("testvector%02d.bit", Integer.parseInt(f[0]))))) {
            packets.add(packet.data());
            ranges.add(null);
        }
        assertEquals(f[4], sha256(decodeSingle(packets, ranges, rate, channels, loss, false)),
                "decode of vector " + f[0]);
    }

    /**
     * Decodes packets with a single-stream decoder of the quality extension build, as the {@code qext dec} harness
     * does, checking the final range of every decoded packet when the extensions are decoded.
     */
    private static byte[] decodeSingle(List<byte[]> packets, List<Integer> ranges, int rate, int channels, int loss,
                                       boolean ignore) {
        var decoder = new OpusStreamDecoder(rate, channels, true);
        decoder.setIgnoreExtensions(ignore);
        assertTrue(decoder.qext());
        var max = rate / 1000 * 120;
        var pcm = new float[max * channels];
        var out = ByteBuffer.allocate(4 * channels * max * packets.size()).order(ByteOrder.LITTLE_ENDIAN);
        for (var n = 0; n < packets.size(); n++) {
            int samples;
            if (loss > 0 && n % loss == loss - 1) {
                samples = decoder.decodeNative(null, 0, 0, pcm, 0, decoder.lastPacketDuration(), false, false, null,
                        false);
            } else {
                var data = packets.get(n);
                samples = decoder.decodeNative(data, 0, data.length, pcm, 0, max, false, false, null, false);
                if (!ignore && ranges.get(n) != null) {
                    assertEquals((int) ranges.get(n), decoder.finalRange(), "final range of packet " + n);
                }
            }
            assertTrue(samples > 0, "decode failed at packet " + n + ": " + samples);
            for (var i = 0; i < samples * channels; i++) {
                out.putFloat(pcm[i]);
            }
        }
        return Arrays.copyOf(out.array(), out.position());
    }

    /**
     * Decodes packets with a multistream decoder of the quality extension build, checking every final range.
     */
    private static byte[] decodeMultistream(List<byte[]> packets, List<Integer> ranges, int rate, int channels,
                                            OpusMultistreamEncoder encoder) {
        var decoder = new OpusMultistreamDecoder(rate, channels, encoder.streamCount(), encoder.coupledStreamCount(),
                encoder.mapping(), true);
        var planes = new float[channels][decoder.maxFrameSize()];
        var route = new int[channels];
        for (var c = 0; c < channels; c++) {
            route[c] = c;
        }
        var out = ByteBuffer.allocate(4 * channels * decoder.maxFrameSize() * packets.size())
                .order(ByteOrder.LITTLE_ENDIAN);
        for (var n = 0; n < packets.size(); n++) {
            var data = packets.get(n);
            var samples = decoder.decode(data, 0, data.length, planes, 0, route, decoder.maxFrameSize(), false, false);
            assertTrue(samples > 0, "decode failed at packet " + n + ": " + samples);
            assertEquals((int) ranges.get(n), decoder.finalRange(), "final range of packet " + n);
            for (var i = 0; i < samples; i++) {
                for (var c = 0; c < channels; c++) {
                    out.putFloat(planes[c][i]);
                }
            }
        }
        return Arrays.copyOf(out.array(), out.position());
    }

    private static int application(String name) {
        return switch (name) {
            case "voip" -> OpusDefines.OPUS_APPLICATION_VOIP;
            case "audio" -> OpusDefines.OPUS_APPLICATION_AUDIO;
            case "silk" -> OpusDefines.OPUS_APPLICATION_RESTRICTED_SILK;
            case "celt" -> OpusDefines.OPUS_APPLICATION_RESTRICTED_CELT;
            default -> OpusDefines.OPUS_APPLICATION_RESTRICTED_LOWDELAY;
        };
    }

    private static int bitrate(String value) {
        return value.equals("max") ? OpusDefines.OPUS_BITRATE_MAX : Integer.parseInt(value);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    /** Returns one of the deterministic inputs ({@code gen.py}'s {@code hf} and {@code hfspeech}). */
    private static short[] input(String name) throws IOException {
        return Caches.get(INPUTS, name, key -> {
            var speech = key.startsWith("hfspeech");
            var parts = key.substring(speech ? "hfspeech".length() : "hf".length()).split("_");
            return highBand(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]),
                    speech ? 3 : 11, speech ? 0x7f : 0x7ff);
        });
    }

    /** Mirrors {@code gen.py}'s {@code high_band}. */
    private static short[] highBand(int rate, int channels, int seconds, int vector, int mask) throws IOException {
        var src = OpusVectors.readPcm16(OpusVectors.directory().resolve(String.format("testvector%02d.dec", vector)));
        var n = src.length / 2;
        var frames = seconds * rate;
        var out = new short[frames * channels];
        var seed = 1L;
        for (var i = 0; i < frames; i++) {
            for (var c = 0; c < channels; c++) {
                var side = c % 2;
                var delay = 37 * (c / 2);
                int value;
                if (rate == 96000) {
                    var j = i / 2 - delay;
                    int a = src[2 * Math.floorMod(j, n) + side];
                    value = i % 2 == 0 ? a : (a + src[2 * Math.floorMod(j + 1, n) + side]) >> 1;
                } else {
                    value = src[2 * Math.floorMod(i - delay, n) + side];
                }
                seed = (seed * 1103515245L + 12345) & 0xFFFFFFFFL;
                value += (int) ((seed >> 16) & mask) - (mask + 1) / 2;
                out[i * channels + c] = (short) Math.max(-32768, Math.min(32767, value));
            }
        }
        return out;
    }
}
