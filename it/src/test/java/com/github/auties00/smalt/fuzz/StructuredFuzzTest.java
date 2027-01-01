package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.harness.structured.Structured;

/**
 * The structured fuzz targets: the fuzzer changes the description of a valid file and of what is done with it, one byte
 * for each choice, and the rules of the test harness judge the result, some of them with other libraries
 * (tools/fuzz/README.md, Structured targets).
 */
class StructuredFuzzTest {
    @FuzzTest
    void media(byte[] data) throws Exception {
        Structured.fuzz("media", data);
    }

    @FuzzTest
    void writer(byte[] data) throws Exception {
        Structured.fuzz("writer", data);
    }

    @FuzzTest
    void picture(byte[] data) throws Exception {
        Structured.fuzz("picture", data);
    }

    @FuzzTest
    void damage(byte[] data) throws Exception {
        Structured.fuzz("damage", data);
    }
}
