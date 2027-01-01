package com.github.auties00.smalt.testkit.harness;

/**
 * One input of a check.
 *
 * @param format the format under test, for example {@code matroska/aac}
 * @param name what sets the input apart from others of its format, for example {@code encoder-defaults}
 * @param input what the check reads; creating it must be cheap, since every shard creates every case, so files are
 *        named by their {@link Recipe} and made in the body of the check
 * @param <T> the type of the input
 */
public record Case<T>(String format, String name, T input) {
}
