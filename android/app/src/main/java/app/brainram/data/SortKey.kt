package app.brainram.data

/**
 * Fractional indexing: a key strictly between two neighbours, so a reorder writes
 * only the moved row and concurrent reorders never renumber the list.
 * Keys are base-62 digit strings compared as plain strings; they never end in the
 * lowest digit, which keeps a key below every existing one always available.
 */
object SortKey {
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val BASE = DIGITS.length

    /** Key for the first row of an empty list. */
    val FIRST: String = DIGITS[BASE / 2].toString()

    /**
     * A key with [before] < key < [after]; null means unbounded on that side.
     * Requires before < after when both are given.
     */
    fun between(before: String?, after: String?): String {
        require(before == null || after == null || before < after) { "$before !< $after" }
        val sb = StringBuilder()
        var i = 0
        // Walk digit by digit: lo/hi are the neighbours' digits at i while their
        // prefixes still match what we emitted, else the open bounds.
        var loTight = before != null
        var hiTight = after != null
        while (true) {
            val lo = if (loTight) digitAt(before!!, i) else 0
            val hi = if (hiTight) digitAt(after!!, i, BASE) else BASE
            if (hi - lo > 1) {
                sb.append(DIGITS[(lo + hi) / 2])
                return sb.toString()
            }
            // No room at this position: copy lo and look further right, where the
            // upper bound is no longer binding once lo < hi.
            sb.append(DIGITS[lo])
            if (lo < hi) hiTight = false
            i++
        }
    }

    private fun digitAt(s: String, i: Int, pastEnd: Int = 0): Int =
        if (i < s.length) DIGITS.indexOf(s[i]).also { require(it >= 0) { "bad key $s" } } else pastEnd
}
