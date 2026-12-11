package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.testkit.Caches;
import com.github.auties00.smalt.audio.opus.internal.OpusDefines;
import com.github.auties00.smalt.audio.opus.internal.OpusMultistreamDecoder;
import com.github.auties00.smalt.audio.opus.internal.OpusMultistreamEncoder;
import com.github.auties00.smalt.testkit.Codecs;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that the multistream encoder is bit-exact with libopus 1.6.1: for each configuration the
 * SHA-256 of the packets and final ranges (in {@code opus_demo} bitstream form) must equal the hash
 * the reference C library produces ({@code opus_multistream_surround_encoder_create} and
 * {@code opus_multistream_encode_float}, or {@code opus_multistream_encode} for 16-bit input, float
 * build without SIMD or FMA contraction, the same controls and the same silence padding) on the
 * same input, and Smalt's multistream decoder must reproduce, sample for sample, the float output
 * the libopus multistream decoder gives for those packets.
 *
 * <p>{@code tools/testdata/opus-oracle} regenerates the reference hashes: its generator writes the
 * inputs below as 16-bit PCM with the same integer operations, and its harness also reproduces the
 * single-stream goldens of {@link OpusEncoderGoldenTest}, which validates the build. The inputs
 * mix the decoded RFC 8251 test vectors 03 (speech), 07 and 11 (music) with per-channel time
 * offsets, so the channels differ, and a 64-tap moving average of music as the LFE channel.
 */
class OpusMultistreamGoldenTest {
    /**
     * Name, input, rate, channels, family, application, bitrate, mode, complexity, frame us, signal,
     * max bandwidth, FEC, loss, DTX, 16-bit input, SHA-256 of the bitstream, SHA-256 of the libopus
     * decoder's float output for it.
     */
    static final String[] GOLDENS = {
            "s51_256 surround6_4 48000 6 1 audio 256000 vbr 10 20000 auto auto 0 0 0 0 196ac67f284843d3bb6fdd64839ee46f2a38c213c5acd0909a4d44a3ab7c6319 8ac05ef2ac59544189e0dbb2c5f16dda10f41b55ae0496fc1991a5e7cf02e7f2",
            "s51_128cvbr surround6_4 48000 6 1 audio 128000 cvbr 10 20000 auto auto 0 0 0 0 7167989d3747685c867f34f96722e553e99cb03765a13d7ac4cf0e7ea15b1f8b a87ae250738ecb2f9d47ddfd588105caaab3bc1d4de728acfda493312742a1af",
            "s51_96cbr surround6_4 48000 6 1 audio 96000 cbr 10 20000 auto auto 0 0 0 0 b57d0b9d6e19134668e77ec3291e5b70f0a4a7a4833baa9473564f5f144368ee 986c345c1a86b74b4eee14b2187045b62bdb0bdc36021ca47c1d7c27c0a8ca9d",
            "s51_64 surround6_4 48000 6 1 audio 64000 vbr 10 20000 auto auto 0 0 0 0 3f7f3ab4e47968a857737b82cd4326c36e203a8fda9fb5b60b77b207827f22d5 adbe0331668b233cb0c88caaae3036079e3f3346335b9d91e466aa4dd3f2c876",
            "s51_voip48 surround6_4 48000 6 1 voip 48000 vbr 10 20000 auto auto 0 0 0 0 55a335b379f412e9b3e1f2992aeca8d7b269c1305680ed89b358f82268070abe fde53d77fe94395afb8af355e021bd333acd54d7ddd02205a14dc44689a20c45",
            "s51_voip32_fec surround6_4 48000 6 1 voip 32000 vbr 9 20000 voice auto 1 10 1 0 61eb53335757c184076df5168ff315d2df8036470f470d7f2650fa46349b35e5 5b054795fdfa452b527ab1138982b68f5678f6984f1026027cf16ea781257c0f",
            "s51_10ms surround6_4 48000 6 1 audio 192000 vbr 10 10000 auto auto 0 0 0 0 f5eed589a1b94c47797730e32f775b80ea9fd049d2e83ad2d869a55c256888f2 a26bb711be9d0684e719043f4f685476e1435e6fca3f5ca3e9aba9ee91a0f44f",
            "s51_2_5ms surround6_4 48000 6 1 audio 320000 vbr 10 2500 auto auto 0 0 0 0 6b7462aded80407a2cb897d8b220bef3913bdcf10b8918ae44d8202bce9c9870 d399d22db70676082157a9f855ab7caf5c2082e048f37b69794a788ba2d7f4ee",
            "s51_40ms surround6_4 48000 6 1 audio 160000 vbr 10 40000 auto auto 0 0 0 0 44b763fd836c3ac8d63739f94da3e1e4cf2faff1609e1bc043eb67199887c0df e450eb56d2241e019f768e859decf23055373565e4fd8a1ffaa0fb9acc1fd662",
            "s51_60ms_cbr surround6_4 48000 6 1 audio 128000 cbr 10 60000 auto auto 0 0 0 0 c9afbbeb6bc818ec5f4df5c5d9e55a8f01a02cf08534a3488dd8614c21e6c854 1a4a980492045887cb81ac878943c4768b09e49c27f8e53d125f6345fae55c22",
            "s51_120ms surround6_4 48000 6 1 voip 64000 vbr 10 120000 auto auto 0 0 0 0 b4c349347cb66a2896d58346f2f4b9fbd2d895e6ec8d348e76cff35d4c07ad61 1a38bc0960db2322e35da2281437c34d723bd1178b1d8e4d9a14ee305ded561d",
            "s51_100ms surround6_4 48000 6 1 audio 128000 vbr 10 100000 auto auto 0 0 0 0 bd900bf8340dfe656af6c79425706f9fda30145d2a321456f3bf6c63848c70ce 44ee26bd2ea5d3b00e23e6b47626fa231832c15a476d297c878ca585325ac82d",
            "s51_c5 surround6_4 48000 6 1 audio 192000 vbr 5 20000 auto auto 0 0 0 0 001626389f1e3fb555ef542deffa2d077c34c4f6b10a642b719c432f63e7626d 42fd402d04e76609144aca383c386b85735f4fc9a9a9ed7c7f461d4390352f22",
            "s51_c0 surround6_4 48000 6 1 audio 192000 vbr 0 20000 auto auto 0 0 0 0 20b8b8b104aac8a35cac09df771cc5c22522a5ae3fe7f16f62b652610f18c600 7ac3af2166bb191f7e0ae19fbd96f69d7a1dbc7ba8588860b8b4524c2ad23aa9",
            "s51_24k surround6_4 24000 6 1 audio 160000 vbr 10 20000 auto auto 0 0 0 0 2fba3dad39e43a0a321918fe59b72e21e02441fb78001f0130b261f53ecc5251 a11024e3c3a9f90c7f03699285f52fd712d1f028482324b7658b3ee4146372c0",
            "s51_16k surround6_4 16000 6 1 voip 96000 vbr 10 20000 auto auto 0 0 0 0 229a46c147f65e18a6f9ba2a1ad06584d22743d98beaf3e4be05f205a53ec158 3fd3cf5a01da9a6e666b6b9d7c5c1293f6a689f1e2fd6fe2502892c7caf5be77",
            "s51_8k surround6_4 8000 6 1 voip 48000 vbr 10 20000 auto auto 0 0 0 0 389ac47842b1894fcc15182ff9a33fa07385e07a58225619720c75a7dbba2b05 88499c2bfd1e032b68de10a434bbc8d652a1187f6e68a7c24c5a86f9d5487da0",
            "s51_lowdelay surround6_4 48000 6 1 lowdelay 256000 vbr 10 10000 auto auto 0 0 0 0 87c190cc358d2a5a10a0404b3e4d1930b8ed767517e82534a51abd27625fcdeb 6f17e5af15a0f845eb0a05a58701da0b295194b88bd1d30b92be14c745002344",
            "s51_silk surround6_4 48000 6 1 silk 96000 vbr 10 20000 auto auto 0 0 0 0 6cd477e889378423238493e9e3939c8158740987df985b75004f606af5f516d3 a89c35caaf67b6ed2b470d1d6fce8d7f0c687355114a465b5783d1bf209b89d6",
            "s51_celt surround6_4 48000 6 1 celt 192000 vbr 10 20000 auto auto 0 0 0 0 23c09c22743caf92d8cb6ae4e3dc80abb63ad0f70c07bdbbb45ae59213e16ab1 03bf8e8d77fff4626eb358e4a51e7ad544e8ca42a24af87772076830db2a57aa",
            "d4_silk_cbr40 surround4_4 16000 4 255 silk 64000 cbr 10 40000 auto auto 0 0 0 0 872f09f1a9b0777ed4e27c595441a0bb0c2a28161fd56286071b046814b24298 07c31cb37b922cbc55690a4b4707a7b125d3d041aee6d45682bf5d263e6b9c8e",
            "s51_music surround6_4 48000 6 1 audio 192000 vbr 10 20000 music auto 0 0 0 0 be03741127bd66ed67672f9b71f6aa7efca5c84a977885ce52f34269f7b07baa c0474200cad3bb604a2a232d3221656f8257fa6bdd0ba269ad78ffc33e61184c",
            "d6_music_swb surround6_4 48000 6 255 audio 192000 vbr 10 20000 music swb 0 0 0 0 ee4eddca062f8a0eb7d126627c2810bf99b7e2f407fe0919c4e15b2037b2ab70 a076429b7e98872ed1b4927cf555e0bd17d0d37df13aa5c796d315c6a1905f9f",
            "d4_wb_voip surround4_4 16000 4 255 voip 64000 vbr 10 20000 voice wb 0 0 0 0 b61ed43a3dbc02a7c049ef055faad9a79de762f4058b12e20e99be89214b1e00 e19367c7cdd3fe492270bf4239a0600d760672a8ea34ef7fdb4aa7670ba66a8c",
            "s51_s16 surround6_4 48000 6 1 audio 224000 vbr 10 20000 auto auto 0 0 0 1 5478c76293c2fc82f968cdb04f79c50e4426cea0b4f24ed8fb2dcfe08d89592e 9bdf7fba4d56593dd15fecfeb9681920bde82ed8c3ce0e1245cf9cbfbe8fd7f4",
            "s71_320 surround8_4 48000 8 1 audio 320000 vbr 10 20000 auto auto 0 0 0 0 681ddb98ac2ac09fe6213d06d1df06d9a04893e86ac4fe1d132f7df2031943e3 24bb28c2ee92c107d39a0416b38024fe6d6e1d39a4842414594ed29820c862a2",
            "s71_cbr160 surround8_4 48000 8 1 audio 160000 cbr 8 20000 auto auto 0 0 0 0 59b7aebfcd23f6e5e6cdcf84d2697142efdf96e9d1ab40c9bb9a596c72d04959 5c0c82e3b0fe9b4ae60ba70192717691d62954ab5cafe636f7ce77a662a2e4c8",
            "s71_cvbr96 surround8_4 48000 8 1 audio 96000 cvbr 10 20000 auto auto 0 0 0 0 202c54bb9d9021efc348cfbe47febca9d6b1311718ed51f4868f359ebb7dfb36 21db73350ae293afa4de0839b565cdeff4ce914f2914015fcbc00a5633fc6073",
            "s30 surround3_4 48000 3 1 audio 128000 vbr 10 20000 auto auto 0 0 0 0 dc0c3a38558c1fd8cd95966d4cbb243bdf161d8c3b153ff24b098eb4ff2fce63 c3d0278303a37f164e7e637ea19bde72846d9674e103d480058659077baaf5d9",
            "s40 surround4_4 48000 4 1 audio 160000 vbr 10 20000 auto auto 0 0 0 0 a2aa90e91469f2df714191c5e1e6474c5df3b88c057fda3d1240ab50ab9f2b85 03050225fadc81e36fcdb237aef61bbef731d3f773c8081a2c9e4cdd0a3f8ed0",
            "s50 surround5_4 48000 5 1 audio 192000 vbr 10 20000 auto auto 0 0 0 0 be128d6fb3b71099337da2f63e320edab7a7425ce4a7e675adf572a1ed43f4c2 a550f451fb20595e9f1273e57c191d2356fa441c39159f40cbcef644f2c3c1a7",
            "s61 surround7_4 48000 7 1 audio 224000 vbr 10 20000 auto auto 0 0 0 0 637ccf92643f368cbb96c0681a2adf10ccb61543a32b2b51b7493e4325595ba0 68a16b2d97446dac72d1458d6024810aa795d2c7e27e6c6192bf63cbd58c748a",
            "v2 surround2_4 48000 2 1 audio 96000 vbr 10 20000 auto auto 0 0 0 0 1e6d6becf7187bbf6cc671d1cc7836f2506d659dd7e92fe56b1f7778eea6d6b0 bde1234dd1f70458353f0037805cb9ec2edcf1e6ff02936a21c7aff1273562a0",
            "v1 surround1_4 48000 1 1 audio 48000 vbr 10 20000 auto auto 0 0 0 0 e308280836e37dfab541c24e282d461ddb1834a4d003ed830d506a8bc2dcddcd f59ebaf48b5d997873a3e6b0dfd72e29c4e375f0323932750c9aa640452efd2d",
            "d6 surround6_4 48000 6 255 audio 192000 vbr 10 20000 auto auto 0 0 0 0 48cffc39774befa79aed4365905aab186f893497ba0c19157587275df4add631 477db45d91528d68e55e84b0fa8a5fed96122b022ed588e4b430d4df5d95f84f",
            "d6_auto surround6_4 48000 6 255 audio auto vbr 10 20000 auto auto 0 0 0 0 09227c0df4bbbde3973b8433c532661762c36ee9b3217c36d8bef789e86f294a 3e38dc80920e349ffcaff10fade0cf96b7e6a5986572dfa45be8596b34160c93",
            "d6_max surround6_4 48000 6 255 audio max vbr 10 20000 auto auto 0 0 0 0 003d53f846fd9a80560425d3974eee182b9dbb9fc60afb11280b2ff24d0a9ae0 6a832896fd9e06ac4cf83c040f4e38241c465cfb9f62f8f51704b9344c25cb6b",
            "d6_cbr_auto surround6_4 48000 6 255 audio auto cbr 10 20000 auto auto 0 0 0 0 52331aa0b846e21ace2be2621b9deeaed36d306e590058fb04ff74a9197c0b3a dc085f8c54a4d41745050a54f116d4f511a29dc3c85a51a877ca60fd767927be",
            "d2 surround2_4 48000 2 255 voip 48000 vbr 10 20000 auto auto 0 0 0 0 a88597e076620807be6c39914563d3f9d248ab1ffdebc615e5afe50af05407c3 8a729aefa6a8608056689e4195c3f3c89bcd46ace6dcf81d4128ee5ae1b72cf7",
            "d3_16k surround3_4 16000 3 255 voip 36000 vbr 10 20000 auto auto 0 0 0 0 1108915d5d64f6fd745e8b7df482ec1497d9f9469a9f9c3c5c2aeb421cae1648 4ffb03f53bbdc56efc1459b1a373b7f1c10d9d62a7001fada85f63736fb329bb",
            "amb4 surround4_4 48000 4 2 audio 128000 vbr 10 20000 auto auto 0 0 0 0 46ac5f763dfa82bb80181b47f040797366706c520675da3ed5c99fe7dbb205f2 a3c292f4700d526914e39b932f9505fff6ff9f62fd47a21e7d32e576ea066a1b",
            "amb6 surround6_4_nolfe 48000 6 2 audio 160000 vbr 10 20000 auto auto 0 0 0 0 64569378b1873027c8338e5b66f61f19abd957e7d81e1efad210271872fc86b3 74a23dff537b3fb94c702ac2af5f63dfe6e3a34e3b0fbf9700f341f9663b7e7b",
            "amb9_auto surround8_4_nolfe 48000 8 255 audio auto vbr 10 20000 auto auto 0 0 0 0 7ab0fd70d1a2b4c27ea2dc74631d8c5616fc18f37f9b574416aa37216e15ea0e 23b38e5094db253760e622cddbda2600f9afbf4e7a157a2321ae13d6ed29bdb5",
            "q51 quiet6_4 48000 6 1 audio 128000 vbr 10 20000 auto auto 0 0 0 0 0bf19bf4a1699dfe4dd09476ea48d16c6898591f2e4ab518c6616fa4e44fc90a 31e0a83c380d62755152a0ce4c2498593a327bf25e0f9917dec2cc364ece8038",
            "q51_s16 quiet6_4 48000 6 1 audio 128000 vbr 10 20000 auto auto 0 0 0 1 a075371330811ef9e915cc0245314dd7eb69f8c848a7b00269c7e11f1529f8b5 ad98af4160698e3d2e317c08d31236e99b017a87e0b403203fdbb1ac183ea320",
            "qd6 quiet6_4 48000 6 255 audio 128000 vbr 10 20000 auto auto 0 0 0 0 93416e905adc7a797bcf486ffa22f801ba9ce692667ecf742f8d9f216a08a712 b312d1fe237dd15750c8be10176c1a3b13cae98d128965907bc6b4272b463841",
            "amb9_f2_auto amb9_2 48000 9 2 audio auto vbr 10 20000 auto auto 0 0 0 0 f12ae1529d49d65541c88048ded5c62deed8370079c657dea5896bac47a39ecf 68a40a66dda346d7b1cfe4bc95007c400b50205cde29622f2b1981883a087e1a",
            "amb11_f2_max amb11_2 48000 11 2 audio max vbr 10 20000 auto auto 0 0 0 0 cefc9f2e9de6a93041c9ef2a6ea54d01741c26ac6e29b6f8cefa90efd7840ee2 d8cd13b2e1b597588eaf71205649654cadd8a051a4e552e0759f81ac346e622a",
            "amb4_f2_cbr amb4_4 48000 4 2 audio 96000 cbr 10 20000 auto auto 0 0 0 0 321bf97b8e2761d85a424825e52b39b513f209804d50cf3c02a798d5111058d2 ba73af2e1756149109edc41610e8dfde2c3de19ff689a2166fb853bc59aeaea3",
            "amb9_f2_cbr_auto amb9_2 48000 9 2 audio auto cbr 10 20000 auto auto 0 0 0 0 a945788035daaef2cc6b3648596d12f7c1022ea0b4982ca321a7345f878313a5 34c932fa66b15097add2b4fb2cc07891b4fb52cf9086fe03d6a6d88344962801",
            "amb6_f2_voip_fec amb6_4 16000 6 2 voip 64000 vbr 10 20000 voice auto 1 10 1 0 c0263b8d7d1b27976a5dc2cadd82ab8e84dbe0275ec550321f242f624d01e789 6b8bbc7746c5c5c82824754cea7f35a04e28af697f196ac2f7950926c5dc3b5f",
            "amb4_f2_lowdelay amb4_4 48000 4 2 lowdelay 128000 vbr 10 5000 auto auto 0 0 0 0 af83b776a64a3480de5690f2b707e2d92076f1d545c499ba529d8c9cf24842ed ca68d0b89c12bf0549e5d6a90c1e4e756e0fd71ca037a4c38d1ba1eda973ec02",
            "amb11_f2_s16_60ms amb11_2 48000 11 2 audio 200000 cvbr 10 60000 auto auto 0 0 0 1 eafe87ddd9e1ae243892ef2eb8e22444d62073cb70cf74527f2fa2d9f1f90201 cf86103a81cf0449c08041851c3c478b5cb645fc1ac09f6eaf6f6d2ea44d9a1a",
            "s51_12k surround6_4 12000 6 1 voip 64000 vbr 10 20000 auto auto 0 0 0 0 7931599ee13a95c6c61c5d56753fb1a356c5e71e16765ada5f60ce8cd71dffe8 c3cb19ab5c77cfaa9d463b83f1c8bd746d6dbde1852cb4767849d1d929a0ce2f",
            "s71_100ms_cbr surround8_4 48000 8 1 audio 256000 cbr 10 100000 auto auto 0 0 0 0 32e60b43d04a3cdd3a7905001460a47cecafc20181482e932ae35b8d1627d758 cde384934a08f1a5841fa1a79b13011a60700e3714a7dce59689d8997bc6ca79",
            "s51_cbr_2_5ms surround6_4 48000 6 1 audio 64000 cbr 10 2500 auto auto 0 0 0 0 79ce31da83aca0c7b08b0ceafd3453a6817b371b43d2beaa2056883d2c425f5b 753725e77df54ac3f5c8d3a8db0288c19720d59bfbbadb85bf8bc093c50ccbd7",
            "d6_cbr120 surround6_4 48000 6 255 audio 192000 cbr 10 120000 auto auto 0 0 0 0 c97c5a1dab4d9e9cd3504258b88df66ae0d2139cc482293c2ea78883e7249a7f 56602ce1c5f64c365d4073bc23aed0fcfa6ed48e8a098687dfd3820c665079f3",
            "q51_dtx quiet6_4 48000 6 1 audio 96000 vbr 10 20000 auto auto 0 0 1 0 cace6babe6e9ad1959122d0a51a855948ab3d9909ec930ce8316b34dee362e17 9d67331a78aab3621c96a70703e9c51975b0412237de38141ef8486cae0f7155",
            "s51_cvbr60_loss surround6_4 48000 6 1 audio 160000 cvbr 10 60000 auto auto 0 15 0 0 26b8f46601566983cd702b84fe5320f63f0b8c3b9f426abe234621c56d99fb9a 6c81f7d1bb25f8595080196c49db6db62a4dea536c5c3c7e0487633002d25d60",
    };

    /**
     * The SHA-256 of each input as interleaved little-endian 16-bit PCM, as the generator writes it.
     */
    private static final Map<String, String> INPUT_HASHES = Map.ofEntries(
            Map.entry("surround1_4", "de5ae0ec720a533e3d60eabb2478fab2ea78192f28b6b2ada5ee5118b344f936"),
            Map.entry("surround2_4", "befd973f8628fc32f2ca7d6e581e4a9d93073f255f3490d7cb9ab0390e1ef1a1"),
            Map.entry("surround3_4", "f33163d384283a59b853d882510a216562c63d3d8f3b2045c0f47332ddb842c2"),
            Map.entry("surround4_4", "c5cd6f6276f7716448e9edd71a701f5417aae61adeeeeebbeb6a0a6d6bce6c26"),
            Map.entry("surround5_4", "b6c3f95dd1be6d9cac62199d550b3f745f1a0020cd8c77fceae1ce6725b290f0"),
            Map.entry("surround6_4", "071d0fd04c400edcfa181353ce804379bcf8bab5fb6baeb379163f28a9853f23"),
            Map.entry("surround6_4_nolfe", "80f69b95a27446e96890d5552c8276833f64f024e5c41190531c5d4b262e087a"),
            Map.entry("surround7_4", "ece3d87ac57a14650b0d3073c177caa85a6f2f28c157c78ab434cb16fba12f14"),
            Map.entry("surround8_4", "93af79faa01a2d723e4b8ada1337c5da98428455f1e94c7edd2930a35da02b90"),
            Map.entry("surround8_4_nolfe", "b665797a089d60e9e1eb69561aa89f806b9d7b21eb3a963c5823e3a072072db5"),
            Map.entry("quiet6_4", "c09e6b509768f21a62a6a2ee600965c2fb26d887f9a940a4f045bd623eeea40f"),
            Map.entry("amb4_4", "697f44a1afe3da96781c7b2dd669cb7fc6a9bdb703e519e95e34fefcd8aeba1b"),
            Map.entry("amb6_4", "360675e45336dcf9980400ffd61b5ba2950ac66770005911123d801c739deb9f"),
            Map.entry("amb9_2", "771613e6228afff74a685bf910f6353c087dcb12701151a63c70d4d90a277adb"),
            Map.entry("amb11_2", "820f5da9b4d5b643616adab3b58a2afa7f0955ce0af62f3390e8682e45b83ac2"),
            Map.entry("amb16_2", "3578bd1d90c34dca335632ed3e56b1b4b3ebf5e7e4b0a1be5eb9f3465dc62969"),
            Map.entry("amb18_2", "14682c5082983d19438b20f8ff08df3af249f99648ec73c7248185f408af7269"),
            Map.entry("amb25_1", "1349d0330bfb05eeddb6a8d8d7c08e2857f67fe2d1117049d5411ed246514e25"),
            Map.entry("amb36_1", "d10e18c1de72e0de284b9e6d83406648dcc31ea99c9f09599322893a2131ae33"),
            Map.entry("amb38_1", "4cf2d0a29701f0ac864e842e7eb42487e2adb24ee62dbd7ddc1d1f7b54dc2702"));

    /**
     * The source of each surround channel in Vorbis order: test vector, side (0 left, 1 right) and
     * offset in frames.
     */
    private static final int[][] SOURCES = {
            {7, 0, 0}, {11, 0, 24000}, {7, 1, 0}, {11, 1, 72000}, {3, 0, 0}, {7, 0, 120000}, {11, 0, 168000}, {3, 1, 96000}
    };

    private static final Map<String, short[]> INPUTS = new ConcurrentHashMap<>();

    private static final Map<Integer, short[]> VECTORS = new ConcurrentHashMap<>();

    static Stream<String> goldens() {
        return Stream.of(GOLDENS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("produces the same packets and final ranges as the libopus reference")
    void bitExact(String line) throws Exception {
        bitExact(line, 6 * 1275 + 12 + 2);
    }

    static Stream<String> variableGoldens() {
        return Stream.of(GOLDENS).filter(line -> !line.split(" ")[7].equals("cbr"));
    }

    // Below one maximal packet per stream the streams are coded one after the other, which must not
    // change a variable-bitrate stream whose packets stay far smaller.
    @ParameterizedTest(name = "{0}")
    @MethodSource("variableGoldens")
    @DisplayName("codes the streams one after the other with the same result when the packet space is smaller")
    void sequential(String line) throws Exception {
        bitExact(line, 6 * 1275 + 12 - 1);
    }

    private void bitExact(String line, int capacityPerStream) throws Exception {
        var f = line.split(" ");
        var input = input(f[1]);
        var rate = Integer.parseInt(f[2]);
        var channels = Integer.parseInt(f[3]);
        var encoder = new OpusMultistreamEncoder(rate, channels, Integer.parseInt(f[4]), switch (f[5]) {
            case "voip" -> OpusDefines.OPUS_APPLICATION_VOIP;
            case "audio" -> OpusDefines.OPUS_APPLICATION_AUDIO;
            case "silk" -> OpusDefines.OPUS_APPLICATION_RESTRICTED_SILK;
            case "celt" -> OpusDefines.OPUS_APPLICATION_RESTRICTED_CELT;
            default -> OpusDefines.OPUS_APPLICATION_RESTRICTED_LOWDELAY;
        });
        configure(encoder, f);
        var frame = (int) ((long) rate * Integer.parseInt(f[9]) / 1_000_000);
        var s16 = f[15].equals("1");
        var total = input.length / channels;
        var target = (long) total + encoder.lookahead();
        var floats = new float[frame * channels];
        var shorts = new short[frame * channels];
        var packet = new byte[encoder.streamCount() * capacityPerStream];
        var out = new ByteArrayOutputStream();
        var decoder = new OpusMultistreamDecoder(rate, channels, encoder.streamCount(), encoder.coupledStreamCount(),
                encoder.mapping());
        var planes = new float[channels][decoder.maxFrameSize()];
        var route = new int[channels];
        for (var c = 0; c < channels; c++) {
            route[c] = c;
        }
        var decodedDigest = MessageDigest.getInstance("SHA-256");
        var interleaved = ByteBuffer.allocate(4 * channels * decoder.maxFrameSize()).order(ByteOrder.LITTLE_ENDIAN);
        long coded = 0;
        long position = 0;
        var index = 0;
        while (coded < target) {
            for (var i = 0; i < frame * channels; i++) {
                var sample = position * channels + i;
                var value = sample < (long) total * channels ? input[(int) sample] : 0;
                shorts[i] = value;
                floats[i] = (1.0f / 32768) * value;
            }
            position += frame;
            var length = s16 ? encoder.encode(shorts, 0, frame, packet, 0, packet.length)
                    : encoder.encodeFloat(floats, 0, frame, packet, 0, packet.length);
            assertTrue(length > 0, "encode failed at packet " + index + ": " + length);
            writeInt(out, length);
            writeInt(out, encoder.finalRange());
            out.write(packet, 0, length);
            var samples = decoder.decode(packet, 0, length, planes, 0, route, decoder.maxFrameSize(), false, false);
            assertEquals(frame, samples, "decoded duration of packet " + index);
            assertEquals(encoder.finalRange(), decoder.finalRange(), "decoder final range of packet " + index);
            interleaved.clear();
            for (var i = 0; i < samples; i++) {
                for (var c = 0; c < channels; c++) {
                    interleaved.putFloat(planes[c][i]);
                }
            }
            decodedDigest.update(interleaved.array(), 0, interleaved.position());
            coded += frame;
            index++;
        }
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()));
        assertEquals(f[16], digest, "bitstream of " + f[0]);
        assertEquals(f[17], HexFormat.of().formatHex(decodedDigest.digest()), "libopus decode of " + f[0]);
    }

    @ParameterizedTest(name = "{0} channels, family {1}")
    @org.junit.jupiter.params.provider.CsvSource({"0, 0", "256, 255", "3, 0", "9, 1", "0, 1", "2, 2", "5, 2", "228, 2",
            "49, 3", "1, 3", "6, 4", "4, 254"})
    @DisplayName("rejects a family that does not code the channel count, as opus_multistream_surround_encoder_init")
    void rejects(int channels, int family) {
        assertThrows(IllegalArgumentException.class,
                () -> new OpusMultistreamEncoder(48000, channels, family, OpusDefines.OPUS_APPLICATION_AUDIO));
    }

    @ParameterizedTest(name = "{0} channels, family {1}")
    @org.junit.jupiter.params.provider.CsvSource({"1, 0, 1, 0, 0", "2, 0, 1, 1, 0;1", "3, 1, 2, 1, 0;2;1",
            "6, 1, 4, 2, 0;4;1;2;3;5", "8, 1, 5, 3, 0;6;1;2;3;4;5;7", "4, 2, 4, 0, 0;1;2;3",
            "11, 2, 10, 1, 2;3;4;5;6;7;8;9;10;0;1", "3, 255, 3, 0, 0;1;2"})
    @DisplayName("lays out the streams and the mapping table as libopus")
    void layout(int channels, int family, int streams, int coupled, String table) {
        var encoder = new OpusMultistreamEncoder(48000, channels, family, OpusDefines.OPUS_APPLICATION_AUDIO);
        assertEquals(streams, encoder.streamCount());
        assertEquals(coupled, encoder.coupledStreamCount());
        assertArrayEquals(Stream.of(table.split(";")).mapToInt(Integer::parseInt).toArray(), encoder.mapping());
    }

    static Stream<String> publicGoldens() {
        return Stream.of(GOLDENS).filter(line -> {
            var f = line.split(" ");
            return !(f[4].equals("1") && Integer.parseInt(f[3]) <= 2);
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("publicGoldens")
    @DisplayName("the public encoder emits the reference packets from planar input in any chunking")
    void publicEncoder(String line) throws Exception {
        var f = line.split(" ");
        var input = input(f[1]);
        var channels = Integer.parseInt(f[3]);
        var encoder = new OpusEncoder(options(f));
        if (f[6].equals("max")) {
            encoder.setMaximumBitrate();
        }
        var s16 = f[15].equals("1");
        var total = input.length / channels;
        var wave = waveOrder(f);
        var out = new ByteArrayOutputStream();
        if (s16) {
            var frame = encoder.options().frameSize();
            var interleaved = new short[frame * channels];
            var packet = new byte[encoder.streamCount() * 1500];
            long coded = 0;
            long target = (long) total + encoder.delay();
            while (coded < target) {
                for (var i = 0; i < frame; i++) {
                    for (var v = 0; v < channels; v++) {
                        var sample = (coded + i) * channels + v;
                        interleaved[i * channels + wave[v]] = sample < (long) total * channels ? input[(int) sample] : 0;
                    }
                }
                var length = encoder.encode(interleaved, 0, frame, packet, 0, packet.length);
                writeInt(out, length);
                writeInt(out, encoder.finalRange());
                out.write(packet, 0, length);
                coded += frame;
            }
        } else {
            var random = new java.util.Random(total);
            var position = 0;
            var packets = new java.util.ArrayList<com.github.auties00.smalt.track.Packet>();
            com.github.auties00.smalt.testkit.Throwing.Consumer<com.github.auties00.smalt.track.Packet> sink = packet -> {
                packets.add(packet);
                writeInt(out, packet.data().length);
                writeInt(out, encoder.finalRange());
                out.writeBytes(packet.data());
            };
            while (position < total) {
                var count = Math.min(total - position, 1 + random.nextInt(3000));
                var planes = new float[channels][count];
                for (var v = 0; v < channels; v++) {
                    for (var i = 0; i < count; i++) {
                        planes[wave[v]][i] = (1.0f / 32768) * input[(position + i) * channels + v];
                    }
                }
                Codecs.encode(encoder, new com.github.auties00.smalt.audio.AudioBuffer(encoder.layout(),
                        encoder.sampleRate(), planes, count), sink);
                position += count;
            }
            Codecs.finish(encoder, sink);
            for (var i = 0; i < packets.size(); i++) {
                assertEquals((long) i * encoder.frameSize(), packets.get(i).pts(), "timestamp of packet " + i);
            }
        }
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()));
        assertEquals(f[16], digest, "public bitstream of " + f[0]);
    }

    /** Returns the public options of a golden line. */
    static OpusEncoderOptions options(String[] f) {
        var channels = Integer.parseInt(f[3]);
        var builder = OpusEncoderOptions.builder()
                .format(Integer.parseInt(f[2]), channels)
                .channelMapping(switch (f[4]) {
                    case "1" -> OpusChannelMapping.VORBIS;
                    case "2" -> OpusChannelMapping.AMBISONIC;
                    case "3" -> OpusChannelMapping.AMBISONIC_PROJECTION;
                    default -> OpusChannelMapping.DISCRETE;
                })
                .application(switch (f[5]) {
                    case "voip" -> OpusApplication.VOIP;
                    case "audio" -> OpusApplication.AUDIO;
                    case "silk" -> OpusApplication.RESTRICTED_SILK;
                    case "celt" -> OpusApplication.RESTRICTED_CELT;
                    default -> OpusApplication.RESTRICTED_LOWDELAY;
                })
                .bitrateMode(switch (f[7]) {
                    case "vbr" -> OpusBitrateMode.VBR;
                    case "cvbr" -> OpusBitrateMode.CONSTRAINED_VBR;
                    default -> OpusBitrateMode.CBR;
                })
                .complexity(Integer.parseInt(f[8]))
                .frameDurationMicros(Integer.parseInt(f[9]))
                .signal(switch (f[10]) {
                    case "voice" -> OpusSignal.VOICE;
                    case "music" -> OpusSignal.MUSIC;
                    default -> OpusSignal.AUTO;
                })
                .maxBandwidth(switch (f[11]) {
                    case "nb" -> OpusBandwidth.NARROWBAND;
                    case "mb" -> OpusBandwidth.MEDIUMBAND;
                    case "wb" -> OpusBandwidth.WIDEBAND;
                    case "swb" -> OpusBandwidth.SUPERWIDEBAND;
                    default -> OpusBandwidth.FULLBAND;
                })
                .inbandFec(f[12].equals("1"))
                .packetLossPercent(Integer.parseInt(f[13]))
                .dtx(f[14].equals("1"));
        if (!f[6].equals("auto") && !f[6].equals("max")) {
            builder.bitrate(Integer.parseInt(f[6]));
        }
        return builder.build();
    }

    /**
     * Returns the plane of the public layout each coded channel of a golden line feeds: the WAVE
     * position for the Vorbis mapping, the coded position otherwise.
     */
    static int[] waveOrder(String[] f) {
        var channels = Integer.parseInt(f[3]);
        var order = new int[channels];
        for (var v = 0; v < channels; v++) {
            order[v] = f[4].equals("1") ? com.github.auties00.smalt.internal.header.VorbisChannelOrder.waveIndex(channels, v) : v;
        }
        return order;
    }

    static void configure(OpusMultistreamEncoder encoder, String[] f) {
        encoder.setBitrate(switch (f[6]) {
            case "auto" -> OpusDefines.OPUS_AUTO;
            case "max" -> OpusDefines.OPUS_BITRATE_MAX;
            default -> Integer.parseInt(f[6]);
        });
        encoder.setVbr(!f[7].equals("cbr"));
        encoder.setVbrConstraint(f[7].equals("cvbr"));
        encoder.setComplexity(Integer.parseInt(f[8]));
        encoder.setSignal(switch (f[10]) {
            case "voice" -> OpusDefines.OPUS_SIGNAL_VOICE;
            case "music" -> OpusDefines.OPUS_SIGNAL_MUSIC;
            default -> OpusDefines.OPUS_AUTO;
        });
        switch (f[11]) {
            case "nb" -> encoder.setMaxBandwidth(OpusDefines.OPUS_BANDWIDTH_NARROWBAND);
            case "mb" -> encoder.setMaxBandwidth(OpusDefines.OPUS_BANDWIDTH_MEDIUMBAND);
            case "wb" -> encoder.setMaxBandwidth(OpusDefines.OPUS_BANDWIDTH_WIDEBAND);
            case "swb" -> encoder.setMaxBandwidth(OpusDefines.OPUS_BANDWIDTH_SUPERWIDEBAND);
            default -> {
            }
        }
        if (f[12].equals("1")) {
            encoder.setInbandFec(1);
        }
        if (!f[13].equals("0")) {
            encoder.setPacketLossPerc(Integer.parseInt(f[13]));
        }
        if (f[14].equals("1")) {
            encoder.setDtx(true);
        }
    }

    static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    /** Returns one of the deterministic inputs, as interleaved 16-bit samples in Vorbis order. */
    static short[] input(String name) throws IOException {
        return Caches.get(INPUTS, name, OpusMultistreamGoldenTest::build);
    }

    private static short[] vector(int n) throws IOException {
        return Caches.get(VECTORS, n, k -> OpusVectors.readPcm16(
                OpusVectors.directory().resolve(String.format("testvector%02d.dec", k))));
    }

    private static short[] build(String name) throws IOException {
        if (name.startsWith("amb")) {
            // Channel c: vector 07, 11 or 03, side (c / 3) % 2, 24000 c frames later, divided by 1 + isqrt(c).
            var parts = name.substring("amb".length()).split("_");
            var channels = Integer.parseInt(parts[0]);
            var frames = Integer.parseInt(parts[1]) * 48000;
            var out = new short[frames * channels];
            int[] vectors = {7, 11, 3};
            for (var c = 0; c < channels; c++) {
                var source = vector(vectors[c % 3]);
                var n = source.length / 2;
                var side = (c / 3) % 2;
                var divisor = 1 + (int) Math.sqrt(c);
                for (var i = 0; i < frames; i++) {
                    out[i * channels + c] = (short) Math.floorDiv(source[2 * ((i + 24000 * c) % n) + side], divisor);
                }
            }
            checkHash(name, out);
            return out;
        }
        if (name.startsWith("quiet")) {
            // The surround input 48 dB down, where the effective input depth changes the coding.
            var loud = build("surround" + name.substring("quiet".length()));
            var out = new short[loud.length];
            for (var i = 0; i < out.length; i++) {
                out[i] = (short) Math.floorDiv(loud[i], 256);
            }
            checkHash(name, out);
            return out;
        }
        var parts = name.substring("surround".length()).split("_");
        var channels = Integer.parseInt(parts[0]);
        var frames = Integer.parseInt(parts[1]) * 48000;
        var lfe = parts.length < 3;
        var lfeIndex = switch (channels) {
            case 6 -> 5;
            case 7 -> 6;
            case 8 -> 7;
            default -> -1;
        };
        var out = new short[frames * channels];
        for (var c = 0; c < channels; c++) {
            if (lfe && c == lfeIndex) {
                var source = vector(7);
                var n = source.length / 2;
                var acc = 0;
                for (var i = 0; i < frames; i++) {
                    acc += source[2 * (i % n)];
                    if (i >= 64) {
                        acc -= source[2 * ((i - 64) % n)];
                    }
                    out[i * channels + c] = (short) Math.floorDiv(acc, 64);
                }
                continue;
            }
            var source = vector(SOURCES[c][0]);
            var n = source.length / 2;
            for (var i = 0; i < frames; i++) {
                out[i * channels + c] = source[2 * ((i + SOURCES[c][2]) % n) + SOURCES[c][1]];
            }
        }
        checkHash(name, out);
        return out;
    }

    private static void checkHash(String name, short[] out) {
        var bytes = ByteBuffer.allocate(out.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        bytes.asShortBuffer().put(out);
        try {
            var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.array()));
            assertEquals(INPUT_HASHES.get(name), digest, "input " + name);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.CsvSource({"mozilla-test-3-LCR.opus, 0", "mozilla-test-4-quad.opus, 0",
            "mozilla-test-5-5.0.opus, 0", "mozilla-test-7-6.1.opus, 0", "mozilla-test-8-7.1.opus, 0",
            "xiph-opus-shinjuku.uncoupled.opus, 0", "xiph-opus-tron.6ch.tinypkts.opus, 0",
            "xiph-sintel-master-51.opus, 120"})
    @DisplayName("the multistream decoder decodes real opusenc family 1 files as libopus does")
    void realFiles(String name, int seconds) throws Exception {
        // opusenc's surround files from 3.0 to 7.1, stereo coded as two uncoupled mono streams, 5.1 in 2.5 ms
        // packets one per page, and the first two minutes of a film's 5.1 mix
        OpusDecoderDifferentialTest.assertMatchesLibopus(com.github.auties00.smalt.testkit.Conformance.vector(name),
                seconds);
    }
}
