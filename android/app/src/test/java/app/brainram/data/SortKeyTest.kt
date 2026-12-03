package app.brainram.data

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SortKeyTest {
    private fun assertBetween(a: String?, b: String?) {
        val k = SortKey.between(a, b)
        if (a != null) assertTrue("$a < $k", a < k)
        if (b != null) assertTrue("$k < $b", k < b)
        assertTrue("no trailing 0 in $k", !k.endsWith("0"))
    }

    @Test
    fun boundsAndEdges() {
        assertBetween(null, null)
        assertBetween("V", null)
        assertBetween(null, "V")
        assertBetween(null, "1")
        assertBetween(null, "01")
        assertBetween("A", "B")
        assertBetween("A", "A1")
        assertBetween("AV", "AW")
        assertBetween("z", null)
        assertBetween("zzz", null)
    }

    @Test
    fun repeatedPrependAndAppendStaySorted() {
        var first = SortKey.FIRST
        var last = SortKey.FIRST
        repeat(500) {
            val f = SortKey.between(null, first); assertTrue(f < first); first = f
            val l = SortKey.between(last, null); assertTrue(l > last); last = l
        }
    }

    @Test
    fun randomInsertsKeepOrder() {
        val keys = mutableListOf(SortKey.FIRST)
        val rnd = Random(42)
        repeat(2000) {
            val i = rnd.nextInt(keys.size + 1)
            val k = SortKey.between(keys.getOrNull(i - 1), keys.getOrNull(i))
            keys.add(i, k)
        }
        assertTrue(keys == keys.sorted())
        assertTrue(keys.toSet().size == keys.size)
    }
}
