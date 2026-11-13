package com.github.auties00.smalt.audio.opus;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that the decoder is bit-exact with the libopus 1.6.1 reference decoder (float build
 * without SIMD): every RFC 8251 vector is decoded like {@code opus_demo -d} at 48 kHz and 24 kHz stereo,
 * 16 kHz and 12 kHz mono and 8 kHz stereo, once intact and once with every seventh packet replaced by an empty packet (which
 * runs the packet-loss concealment exactly as {@code opus_demo} does), and the SHA-256 of the
 * 16-bit output must equal the reference's: that of {@code tools/testdata/opus-oracle/vecdec.c}, whose lines
 * {@code opus_decoder_goldens.py} prints.
 */
class OpusDecoderGoldenTest {
    /** Vector, rate, channels, SHA-256 of the intact decode, SHA-256 of the lossy decode. */
    private static final String[] GOLDENS = {
            "01 48000 2 bffd3eba52c77b7dba2423c2ad61c013c67c3eded087102723cb3ab858649720 bc697ecb3df2e648417ca10e7b7f32857f2fbba28a882a25250878470adcdcf1",
            "01 16000 1 56a581f7c2d42fd8ee11c57bb8e29cddbf74bdb08cb6e554a36ccfd04d9df59f f2acc5cf724d1f48548d5a6f51ad47b040b845f7ba7eeb58ef8f394cdd088eb9",
            "02 48000 2 4ad3b7aeaea242acc96cafebee69edb0914abc2e46c0c884f812ce10bbee4dbc b9ec5c8f926cdf71311730c5a70efe0f19a1165b6fc344942603731eebcb6eee",
            "02 16000 1 adad099a4c955b5a2c7926902c287e6c5c04bf232600acefd343601a258d492f 62cb13775b811b7e800cbb74e41e0e71ad4412f4707f4b38a07573d74beeea19",
            "03 48000 2 e00f4ee27f007d849fb67f4386db93254631d2ff31b580394d854819560f1bc7 82860b3d4f8bbe7893b7ba944545fd48f83e0d7e920f266108fd09f036cf3314",
            "03 16000 1 b361fe6d30f06d13778328667de6eb7cfc098ebb46345dc07fcb3fc4337da7fb 9d1c21f1aff6d89a0658258852256b0473b35cae5ad610a8316209a320aaa06e",
            "04 48000 2 ce7450716f4911284332e76dab66518dcfd5c84e320c0a8a54014e658f5c6908 dec198198c84499cec36994ca6a55c62f7354f52cb2dcd968bf3bee3a00b7eb0",
            "04 16000 1 c29a0dcca024b208efb09dbf19e395bb9f9ffe15eae1a0c2b72a6b2213717527 19bef49aee00d8088a72adb6182f5d95aca2718d84d82ad06b1944f92de52d0a",
            "05 48000 2 8d1416bddb7d81f62646f92583b8c8e73854a0940222754fcc807bc6a8c53009 ce26d1edd8f1c55ce514642ee0eec58cf6260aa6803de63f276ee91b3b483d54",
            "05 16000 1 eab67e1c312427aa110322a15660f1b35020664277b0597aaff66b972416c71f 09aeaf68e90b7e03e5de925ec47ec41f74ad990a2a332a869f97109250c1c5e2",
            "06 48000 2 6081684a1d373fa8ab20e40f4d227ed5f32d9ad7e485b8858dc4e721de4cde95 b5a8c0c72d779deaacbb1f79d8074f556b71ed1e9019ee092b002466c94f8ea8",
            "06 16000 1 1ff987eabfe6f55883ec0a81c1556ec320c645ea52226e5dc945d20715fbff89 0b136f02847bd940f872021b63139595f6484d243215a7d4cefbea28b1f46c51",
            "07 48000 2 ed3bd69be6ca6bdb7a3d205dd87b7a9369fcd6388dd2e8204b1702f2ad72a81d 572018088097bf7434ad4d3135c75fcdfc5dcc93ad66923c7e4417ebdb8051fb",
            "07 16000 1 6dd1b87aa31ab7ea9d344a6521274d2d7d848856d8c5950ed8fdd43e3bdd9ba5 19e482bb6fa01aeac070e52cb2fee4affb75ed581435a66ada9f19d4820466ed",
            "08 48000 2 3ee2d551a97fc470c6d4fbec36240c7f1cc055454f9166ae436296f0e3a3f5b0 e063412b8dc3127213192dc6017bca1625cbae816e8c174834b54673c7c659c8",
            "08 16000 1 bf1fbadd361849e732193aaacf0ad6e34bbc791f729a9b092fe4a8e045cfb2d7 27f7575f9935c59fc066555d36fd7ba23acdf1af4af266eb334cf83fc883e42d",
            "09 48000 2 029330d95253b762b5e4d93d349a4135990e71d6dfb10fdd83db66b157feaa3f 6ccf5b1ec02cf974cd6c5dbd899f50fc7ecf9c137976d9a9782c1b315150b6ba",
            "09 16000 1 c6496529d6b13ccec14522140f14394a23c44af59613c05bbb84cd965de41703 b659dff44b8e8710eddf281a927fe502803e380d4108395c6d1d9d7d3345fdb1",
            "10 48000 2 50678e103ddb7cdb2354228fed0a865ca0177ffd9df70a7d3a48f925c0d68db8 6e23cc17d13a4db9a3242c0fecaf9c254f0f00bba86487621bcef2ab723d9b96",
            "10 16000 1 6ee500f9f2d3e754a273a26885ad0d40426ae112e88f1c054b0c9648eaee1735 dfa00b5db06473c7f5a66d0b83ef0e81b0463be8d7298475de6907353d52161e",
            "11 48000 2 f0fdcca82a85d5ade18d625e74d37a674c9207a89d9710c0de47e7cb4d37ca86 0ede9afa08f0c028b522a5f7421f2d778d99f10a1eb20b86c5943196e2876c1e",
            "11 16000 1 c34b2b3e8f9cbfbb21b22fc81680ae331bc565a716eb2c50f9756f80c100ba1f 62e9d86751ca8461371813219eb5a426859fe56763e56e41c76bfe4ae121bb59",
            "12 48000 2 1bceff1ad90b65cd02e39a238430fcdb89114721cf10dc0fcec1a95de0655143 5fe9286d22e306a84816a401d1a9b79987e81bf74aa5985697d34c702b48d829",
            "12 16000 1 033772097854f5eac5cae2e101c7fcb594a310a20643494f96d60b0cdeab9da1 8e815d551d741401bed5704ff5bbed931594b40524883a02052a8e99552e5380",
            "01 24000 2 e1344b3ac220988d2b803f78759e0ea81c9d997bf0870ff43f345b46630f190a cdce85de9812b81490e0cff2582850443659b8e264298e5f6c0df8442e8e97e1",
            "01 12000 1 0c9b965642038e82b0b860681454a023217057f84b59db234de479463e2fd1ca 408c574ee773e7f05292f1a9935481081e0da457dd2d2f980ec1d52112eecf7a",
            "01 8000 2 cc9a5ca8b57a361ba0611657c1e9c345276a7f307f2c0a84de1a21608804ee55 d765dfa22c902ca34e6ed325de9dc80ef3bc88ec30607cf67bf91141f18ca98f",
            "02 24000 2 992b6b74e83e433e5aefcee6041a0789f7cef9c3b754c56ee33c867af01783f7 98086d5f11ccd420969073b096d44f6e937ba1741cfecc570f4a27539ccfe9f9",
            "02 12000 1 e815e62d80d0726273fc748bf2df6905d7404c383613816309315cf18e610498 a8c8cbaaff73d7e2133ae9d740eb30ca14e3e70aaa52879e76409111c45d2403",
            "02 8000 2 4c66762001f1b612fe3a07b25731361b460d82dbefa62864ea6048c1f1826097 43ff9bc7303342d1000265e0b85bf8ed1ef4716b455f52ac45b4123e7ff4c83c",
            "03 24000 2 cc55826534587959a9dad7692c1774893c46267a3cab84a91c88da4cdbac85a9 cb36d542ce01a06ca827aae6aa529b65871bba903649e9ab5914d07f3bc56af5",
            "03 12000 1 9b67f878718b7f3da774676b3c5f94ae816147549331bec28de8e5c15e70f46e af61100ca7bcb63d65e5e8f354504c8176d5a658ef158dc24e6e330d822d8767",
            "03 8000 2 6e22f0ea150d26556ec4372066d828efea18c28585361a510685a9cac90fae85 35a65efcda27f7bd0010da074bf2e7644a52ce04540e43f4133404f5a685cd6a",
            "04 24000 2 39f408a2105e7c5600ba4475c1c8930144d07bea74bb15be735b6e344e7e9362 50da062b28a30529739bc32b5014d0f758d1fc9a3ae0bb7c149b370a544588f0",
            "04 12000 1 2b7f4c4348ac62a3337607c2338dd4d0e2213de0d39e198af2fb8b53bd609eb3 e6e0138e4b01d658a2940b3b06a0d2c8264f56fe0f4b5e99e8100957c98fbae4",
            "04 8000 2 b00196f0a6912d9db1a826433924a0337d0cc542f2d64adbcdd68bc092e3000e d069bc399caddfe80d57709dc1d316c6982054c81ce68aa41d4a1f9be1567dba",
            "05 24000 2 4715ae0c01b7b3a32be1e8d615015e96008cc146552f27ebac7c623a86c42619 e7f2fca8fabe5dd35d5a9317161c39c11eb04900949b367fdf4d04c69d541dea",
            "05 12000 1 2ff76a1533dee9e0c003874c31b992cf16e2dc85ca9d30dd5c7f8d81d0bbe171 ab81ef2349b7f49e4751f4e2159c04996c981726466b695315015443a72fdb2b",
            "05 8000 2 57cd78e21031678858c7a7b481d197ead528dd2640f024962517e5272696f4ed a47e89dd0303290cf58586c2bd33df78c21e27e2615ac5392c6011a97a9c2705",
            "06 24000 2 8c05c57db846dfd0a32a989d35a89d66226d3aeca5cb15ebfbf2ad2f644dd698 fb52ead16d58c3dbbe7309a6696c1b49f0225ce7624bb3781a4ac3cb7642396a",
            "06 12000 1 cadd4b96bef52fa84802597715b9779a83c71ae509351b9d7cee66d4ef6ff14d 65e8cba5fea885247c33a913b34af1f7b030962c60d6a136093a7d3b3fe2e816",
            "06 8000 2 3f189f4d0d684188c4e5c31ad0148fef713eab4be1c83c40fdd9ee3e33fd73d2 f577a85d0d34916264d37229b3d0b280c0915f9dc1da67a12a0910d78485d841",
            "07 24000 2 cffcd95f8f21ef5cab55484d18c5d70372c7db5adede2cd897344bd436d0f6ae a3f1117fe78865c72122f61f6a194db6e97eef5a76066e8e5c46b3ad77c49880",
            "07 12000 1 25a932e86b3c7af8d441aa4da5ae27b955ad5c29a12804aa5943ec75589871fd 80aa2446a3871163ed81d7ad51f806bed8ec4196782bb0b31dc224afcda64c8a",
            "07 8000 2 ed72bb598c472bba2d49f142f69cb39f502f8e9d908e552428885f21819f0845 d0224d2908b46834b648441ed7dfa1fd016703bcef48c992be3ecf8f23a42f14",
            "08 24000 2 5b0e78ea8747dce94ebf4247003dfd5c069cf2914a496bfa52d9b6f2324f3abd 8fa37333d22459168eaa99447220af638625dac1b194616012fcf8a00a7794a9",
            "08 12000 1 2829e9d1ec8fcd5985c7dccbe379be37c444faf14c2967b63eab363fa5bed81c 0d92f6a8995d1fdf501a41726665c929facf5b433a552b5a2d9cd81127b8b2e7",
            "08 8000 2 ac6aaf5cf67987e9a42b769606833ad7818bf661423fd6add4898aff708ad3c2 4295ecf228ff27f035e923ac484dc5c65de505ab4450a90a91c300aff9793607",
            "09 24000 2 5b42363a39a49061de69e65224f3ab23f8cb5245e4c8a3e6177b36db048a891d 468c2df0a174896bba0bc2b5652e6890a3f939c7629810d1e05b64cbf2f41e20",
            "09 12000 1 94e42a67bd0d205e62e3e10667a8b3163b2ca97a0272f8f9edb996349fa9c866 ae130fa6c40e579ad9db26101747ef7ef07107cf9c7dd8aee6739a55ad9accb8",
            "09 8000 2 df67ecdc8e9f1cc2b858f5bab2c109ce1991bc76e918bec2ef2938eedfffb040 6054c2568341cce56095d6e36fb734883dc1ab5422184deb701998304d7c8ab7",
            "10 24000 2 9a7feb4d17a67ed4a3d78a165e43b7c24bcb74c881e4dd0c6847ca757e987714 a00e1635c111cba4c84ddd19e6984e6294eaa8a7ff0062daede1d10612cd18d9",
            "10 12000 1 01f26fa1af8c2656421a305e2c785e27f025daeeccd4077b0be3952f28d28ae1 97e2e25eed458808fa8d97c1017886ce81e1a88e996d111a24fa79cb2e7544cd",
            "10 8000 2 e5d55c1c7c49a8cc9b3dc82dcc8ef2d8f5059dcca5e088f92283291bf4006037 76419028c3600e9fa2e3401ca73e5c4d0fb84bf8e644bec39ebd7b31da3a6d09",
            "11 24000 2 f68a2cc443bb6a5d1f29b8d64259692303fca117ea941e4c626c24f28a58ace7 9118dd6a1f808349e7e386afb1ddfb9f5595e6b69c731ce10b5138287679d089",
            "11 12000 1 896b75df377047b92b7552ea5ad727e63cf651d8a1c8c08b0d6dc5cd3d73a048 1c42d7cf6239a33a5c6ba3320f2b7f2c15c78fd1060c0d7958992efc688f2137",
            "11 8000 2 6cd2933c0e8a67d4d2d1ee5b0ece99de19bb6440bb5ac6d62d64610653a4645f e2fce933a72fb9a9e314ee7159dba26cd2429d72363ea85e9197e84ab1daa6ed",
            "12 24000 2 98a27fe5f870980366580d720cbb7a3c7f6a3f3b74551d1ffb3f7ef37d028ac1 d2469ae608c2bc8e6c50adca2a29b19c8096573648e9a61f0f22cc68f993402b",
            "12 12000 1 f0e92b64736ec2bd728839a6ce6328b9d9420eb496190f1a24789a70843d0f7a 82fa1228d1a14654c3a6fe1a08c48484a99c9a9aa0e9034e86c858e74df47ac1",
            "12 8000 2 8ca3d64c2029f48f07a3d2d94f9262d00fa29c6590f4ae0250824f8ac3af27d8 d4bed80aa3ea1d0c770c4ebad3d15dec6c7129cc62743ecc2efa388ca925e7a7",
    };

    static Stream<String> goldens() {
        return Stream.of(GOLDENS);
    }

    static String hash(short[] samples) throws Exception {
        var bytes = new byte[samples.length * 2];
        for (var i = 0; i < samples.length; i++) {
            bytes[2 * i] = (byte) samples[i];
            bytes[2 * i + 1] = (byte) (samples[i] >> 8);
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("decodes intact and lossy streams bit-exactly like the libopus reference")
    void bitExact(String line) throws Exception {
        var f = line.split(" ");
        var rate = Integer.parseInt(f[1]);
        var channels = Integer.parseInt(f[2]);
        var packets = OpusVectors.readBit(OpusVectors.directory().resolve("testvector" + f[0] + ".bit"));
        assertEquals(f[3], hash(OpusConformanceTest.decode(packets, rate, channels)), "intact decode");
        var lossy = new ArrayList<OpusVectors.BitPacket>();
        for (var i = 0; i < packets.size(); i++) {
            lossy.add(i % 7 == 3 ? new OpusVectors.BitPacket(new byte[0], packets.get(i).finalRange()) : packets.get(i));
        }
        assertEquals(f[4], hash(OpusConformanceTest.decode(lossy, rate, channels)), "decode with concealed packets");
    }
}
