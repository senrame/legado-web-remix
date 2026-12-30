package io.legado.web.service

import okhttp3.ResponseBody

internal fun ResponseBody.readBounded(maxBytes: Int, tooLarge: () -> Nothing): ByteArray {
    require(maxBytes in 1 until Int.MAX_VALUE)
    if (contentLength() > maxBytes) tooLarge()
    val bytes = byteStream().readNBytes(maxBytes + 1)
    if (bytes.size > maxBytes) tooLarge()
    return bytes
}
