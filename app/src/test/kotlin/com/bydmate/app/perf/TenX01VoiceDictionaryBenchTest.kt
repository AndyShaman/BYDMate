package com.bydmate.app.perf

import com.bydmate.app.voice.VoiceDictionary
import com.bydmate.app.voice.VoiceLangPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TenX01VoiceDictionaryBenchTest {

    @Test
    fun b01_voiceDictionaryLoader_ru_es_en() {
        for (pack in listOf(VoiceLangPack.RU, VoiceLangPack.ES, VoiceLangPack.EN)) {
            measurePack(pack)
        }
    }

    private fun measurePack(pack: VoiceLangPack) {
        val tag = "B01_${pack.name}"
        val heapBefore = BaselineMetrics.usedHeapMb()
        val allocBefore = BaselineMetrics.threadAllocatedBytes()
        val tCold0 = System.nanoTime()
        var retained: VoiceDictionary? = VoiceDictionary.load(pack)
        val coldMs = (System.nanoTime() - tCold0) / 1_000_000.0
        val allocColdMb = (BaselineMetrics.threadAllocatedBytes() - allocBefore) / (1024.0 * 1024.0)
        val heapAfter = BaselineMetrics.usedHeapMb()
        val retainedHeapMb = (heapAfter - heapBefore).coerceAtLeast(0.0)

        val dict = retained!!
        val keyCount = dict.keyCount
        assertTrue("$tag should have templates", dict.templateCount > 0)
        assertTrue("$tag should have first-token keys", keyCount > 0)

        val warmStats = (1..3).map {
            val a0 = BaselineMetrics.threadAllocatedBytes()
            val t0 = System.nanoTime()
            val d = VoiceDictionary.load(pack)
            val dt = (System.nanoTime() - t0) / 1_000_000.0
            val allocMb = (BaselineMetrics.threadAllocatedBytes() - a0) / (1024.0 * 1024.0)
            assertEquals(keyCount, d.keyCount)
            dt to allocMb
        }
        val warmMedianMs = BaselineMetrics.median(warmStats.map { it.first })
        val warmMedianAllocMb = BaselineMetrics.median(warmStats.map { it.second })

        val (hitLatMs, missLatMs) = measureMatchLatencies(dict, pack, tag)
        val hitP95 = BaselineMetrics.percentile(hitLatMs, 95.0)
        val missP95 = BaselineMetrics.percentile(missLatMs, 95.0)

        BaselineMetrics.emit(tag, "template_count", dict.templateCount)
        BaselineMetrics.emit(tag, "key_count", keyCount)
        BaselineMetrics.emit(tag, "cold_load_ms", BaselineMetrics.fmt2(coldMs))
        BaselineMetrics.emit(tag, "cold_load_alloc_mb", BaselineMetrics.fmt2(allocColdMb))
        BaselineMetrics.emit(tag, "warm_load_median_ms", BaselineMetrics.fmt2(warmMedianMs))
        BaselineMetrics.emit(tag, "warm_load_alloc_mb", BaselineMetrics.fmt2(warmMedianAllocMb))
        BaselineMetrics.emit(tag, "retained_heap_delta_mb", BaselineMetrics.fmt2(retainedHeapMb))
        BaselineMetrics.emit(tag, "match_hit_p50_ms", BaselineMetrics.fmt4(BaselineMetrics.percentile(hitLatMs, 50.0)))
        BaselineMetrics.emit(tag, "match_hit_p95_ms", BaselineMetrics.fmt4(hitP95))
        BaselineMetrics.emit(tag, "match_miss_p50_ms", BaselineMetrics.fmt4(BaselineMetrics.percentile(missLatMs, 50.0)))
        BaselineMetrics.emit(tag, "match_miss_p95_ms", BaselineMetrics.fmt4(missP95))
        BaselineMetrics.emit(tag, "match_1000_total_ms", BaselineMetrics.fmt2((hitLatMs + missLatMs).sum()))

        assertTrue("$tag first-token index must stay compact (< 500 keys, was $keyCount)", keyCount < 500)
        assertTrue("$tag warm load alloc should stay < 10 MB (was $warmMedianAllocMb MB)", warmMedianAllocMb < 10.0)
        assertTrue("$tag warm load should stay well below 500 ms (was $warmMedianMs ms)", warmMedianMs < 500.0)
        assertTrue("$tag match hit p95 should stay < 5 ms (was $hitP95 ms)", hitP95 < 5.0)
        assertTrue("$tag match miss p95 should stay < 5 ms (was $missP95 ms)", missP95 < 5.0)

        @Suppress("UNUSED_VALUE")
        retained = null
        BaselineMetrics.usedHeapMb()
    }

    private fun measureMatchLatencies(
        dict: VoiceDictionary,
        pack: VoiceLangPack,
        tag: String,
    ): Pair<List<Double>, List<Double>> {
        val rawHits = dict.phrases().take(500).map { VoiceDictionary.words(it.first, pack) }.toList()
        val hitQueries = List(500) { i -> rawHits[i % rawHits.size] }
        val missQueries = List(500) { i ->
            when (pack) {
                VoiceLangPack.RU -> VoiceDictionary.words("какая завтра погода в городе номер ${i + 1000}", pack)
                VoiceLangPack.ES -> VoiceDictionary.words("cual es el clima manana en ciudad numero ${i + 1000}", pack)
                VoiceLangPack.EN -> VoiceDictionary.words("what is the weather tomorrow in city number ${i + 1000}", pack)
            }
        }
        repeat(50) { i ->
            dict.match(hitQueries[i % hitQueries.size])
            dict.match(missQueries[i % missQueries.size])
        }
        val (hitLatMs, hitsMatched) = timedMatch(dict, hitQueries)
        val (missLatMs, missesMatched) = timedMatch(dict, missQueries)
        assertTrue("$tag hit queries should match (>= 450)", hitsMatched >= 450)
        assertEquals("$tag miss queries should be null", 0, missesMatched)
        return hitLatMs to missLatMs
    }

    private fun timedMatch(dict: VoiceDictionary, queries: List<List<String>>): Pair<List<Double>, Int> {
        var matched = 0
        val latencies = ArrayList<Double>(queries.size)
        for (q in queries) {
            val t0 = System.nanoTime()
            val res = dict.match(q)
            latencies.add((System.nanoTime() - t0) / 1_000_000.0)
            if (res != null) matched++
        }
        return latencies to matched
    }
}
