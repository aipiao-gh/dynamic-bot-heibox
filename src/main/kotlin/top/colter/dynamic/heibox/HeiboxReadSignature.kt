package top.colter.dynamic.heibox

import java.security.MessageDigest
import java.util.HexFormat

// Read-request compatibility port. See META-INF/THIRD-PARTY-NOTICES.
internal object HeiboxReadSignature {
    private const val ALPHABET = "AB45STUVWZEFGJ6CH01D237IXYPQRKLMN89"

    fun sign(path: String, timestamp: Long, nonce: String): String {
        val normalizedPath = path.trim('/').split('/').filter(String::isNotEmpty).joinToString("/", "/", "/")
        // The web client signs the next second while sending the current second.
        val parts = listOf(map((timestamp + 1).toString(), 2), map(normalizedPath), map(nonce))
        val input = buildString {
            for (index in 0 until parts.maxOf { it.length }) {
                for (part in parts) {
                    part.getOrNull(index)?.let(::append)
                }
            }
        }.take(20)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8)))
        val tail = digest.takeLast(6).map { it.code }
        // Coefficients from the web client's field operations over GF(2^8).
        val matrix = listOf(listOf(17, 20, 6, 3), listOf(3, 17, 20, 6), listOf(6, 3, 17, 20), listOf(20, 6, 3, 17))
        val mixed = matrix.sumOf { row ->
            row.indices.fold(0) { acc, index -> acc xor multiply(tail[index], row[index]) }
        } + tail[4] + tail[5]
        return map(digest.take(5), 4) + (mixed % 100).toString().padStart(2, '0')
    }

    private fun map(value: String, trim: Int = 0): String =
        value.map { ALPHABET[it.code % (ALPHABET.length - trim)] }.joinToString("")

    private fun multiply(value: Int, factor: Int): Int {
        var result = 0
        var term = value
        var bits = factor
        while (bits != 0) {
            if (bits and 1 != 0) result = result xor term
            term = ((term shl 1) and 255) xor if (term and 128 != 0) 27 else 0
            bits = bits ushr 1
        }
        return result
    }
}
