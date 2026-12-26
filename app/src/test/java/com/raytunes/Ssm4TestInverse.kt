package com.raytunes

/**
 * TEST-ONLY inverse of the app's SSM4 encryption, used to prove the app encrypts its outgoing blocks
 * correctly (encrypt, then invert, must give back the original). It lives in the test sources on purpose:
 * the app itself only encrypts and can't decrypt anything.
 */
object Ssm4TestInverse {
    private val S = intArrayOf(5, 6, 7, 1, 9, 12, 13, 8, 10, 13, 2, 11, 15, 4, 0, 3, 11, 4, 6, 0, 15, 2, 13, 9, 5, 12, 1, 10, 3, 13, 14, 8)
    private val KEY = intArrayOf(0x5FB1, 0xA7CA, 0x42DA, 0xB740)

    private fun round(half: Int, k: Int): Int {
        val v = (half xor k) and 0xFFFF
        val r = (S[v and 0x1F] and 0xF) or ((S[(v shr 4) and 0x1F] and 0xF) shl 4) or
            ((S[(v shr 8) and 0x1F] and 0xF) shl 8) or ((S[((v shr 12) and 0xF) or ((v and 1) shl 4)] and 0xF) shl 12)
        return ((r and 7) shl 13) or (r ushr 3)
    }

    fun invert(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices step 4) {
            val v = ((data[i].toInt() and 0xFF) shl 24) or ((data[i + 1].toInt() and 0xFF) shl 16) or
                ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
            var l = v and 0xFFFF
            var h = (v ushr 16) and 0xFFFF
            for (r in 0 until 4) { val n = round(l, KEY[r]) xor h; h = l; l = n }
            out[i] = (l shr 8).toByte(); out[i + 1] = l.toByte(); out[i + 2] = (h shr 8).toByte(); out[i + 3] = h.toByte()
        }
        return out
    }
}
