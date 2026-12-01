package io.github.hamtit.kompressor.zstd

import java.io.IOException

/** Thrown when the input is not valid Zstandard data, is truncated, or exceeds the configured limits. */
public class ZstdException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal fun corrupted(what: String): Nothing = throw ZstdException("Corrupted zstd data: $what")
