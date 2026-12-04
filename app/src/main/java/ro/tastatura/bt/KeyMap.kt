package ro.tastatura.bt

import java.text.Normalizer

/** Caracter -> (cod HID, modificator). Aranjament US, ca la majoritatea tastaturilor. */
object KeyMap {
    const val SHIFT = 0x02
    const val ENTER = 0x28
    const val ESC = 0x29
    const val BACKSPACE = 0x2A
    const val TAB = 0x2B
    const val RIGHT = 0x4F
    const val LEFT = 0x50
    const val DOWN = 0x51
    const val UP = 0x52

    private val map = HashMap<Char, Pair<Int, Int>>()

    init {
        for (i in 0 until 26) {
            map['a' + i] = (0x04 + i) to 0
            map['A' + i] = (0x04 + i) to SHIFT
        }
        "1234567890".forEachIndexed { i, c -> map[c] = (0x1E + i) to 0 }
        "!@#\$%^&*()".forEachIndexed { i, c -> map[c] = (0x1E + i) to SHIFT }
        val plain = "-=[]\\;'`,./"
        val shifted = "_+{}|:\"~<>?"
        val codes = intArrayOf(0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38)
        for (i in codes.indices) {
            map[plain[i]] = codes[i] to 0
            map[shifted[i]] = codes[i] to SHIFT
        }
        map[' '] = 0x2C to 0
        map['\n'] = ENTER to 0
        map['\t'] = TAB to 0
    }

    fun lookup(c: Char): Pair<Int, Int>? = map[c]

    /** ă->a, ș->s, ț->t etc. (o tastatură HID trimite doar taste, nu litere cu diacritice) */
    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
}
