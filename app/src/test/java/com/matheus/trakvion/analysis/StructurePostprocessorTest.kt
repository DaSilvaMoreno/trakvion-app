package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.SectionKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class StructurePostprocessorTest {

    private val info = StructureModelInfo.AllInOneHarmonix

    /**
     * Saídas do All-In-One (PyTorch, 8 modelos) para "Welcome to the War" (CC BY-SA 3.0, Wikimedia Commons) e o
     * resultado da pós-análise em Python (allin1 + DBN do madmom portado), gerados por
     * tools/allin1-poc/dump_fixture.py.
     */
    private fun fixture(name: String): Pair<StructureActivations, JSONObject> {
        val bytes = javaClass.classLoader!!.getResourceAsStream("analysis/$name.logits.bin")!!.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val t = buf.int
        fun read() = FloatArray(t) { buf.float }
        val beat = read()
        val down = read()
        val section = read()
        val function = Array(info.labels.size) { read() }
        val json = JSONObject(javaClass.classLoader!!.getResourceAsStream("analysis/$name.expected.json")!!.reader().readText())
        return StructureActivations(beat, down, section, function) to json
    }

    private fun doubles(json: JSONObject, key: String) = json.getJSONArray(key).let { a -> List(a.length()) { a.getDouble(it) } }

    @Test
    fun `intervalos de batida iguais aos do madmom`() {
        val expected = listOf(28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51,
            52, 53, 54, 55, 56, 58, 59, 60, 61, 63, 64, 65, 67, 68, 70, 71, 73, 74, 76, 78, 79, 81, 83, 84, 86, 88, 90, 92,
            94, 96, 98, 100, 102, 105, 107, 109)
        assertEquals(expected, DownbeatTracker.beatIntervals(60.0 * 100 / 215, 60.0 * 100 / 55, 60).toList())
    }

    @Test
    fun `batidas, tempos fortes, BPM e secoes iguais ao allin1 em Python`() {
        val (act, expected) = fixture("welcome_to_the_war")
        val result = StructurePostprocessor.analyze(act, info)

        val beats = doubles(expected, "beats")
        assertEquals(beats.size, result.beatsMs.size)
        beats.zip(result.beatsMs).forEach { (e, got) -> assertTrue("batida $e x $got", abs(e * 1000 - got) <= 1) }
        val downbeats = doubles(expected, "downbeats")
        assertEquals(downbeats.map { Math.round(it * 1000) }, result.downbeatsMs)
        assertEquals(expected.getInt("bpm"), result.bpm)

        val segments = expected.getJSONArray("segments")
        assertEquals(segments.length(), result.modelSegments.size)
        for (i in 0 until segments.length()) {
            val e = segments.getJSONObject(i)
            val got = result.modelSegments[i]
            assertEquals(e.getString("label"), got.label)
            assertEquals(e.getDouble("start"), got.start, 0.011)
            assertEquals(e.getDouble("end"), got.end, 0.011)
        }
    }

    private fun seg(start: Double, end: Double, label: String, p: Float = 0.8f) = ModelSegment(start, end, label, p)

    @Test
    fun `pre-refrao e interludio sao regras marcadas e com confianca descontada`() {
        val beats = (0 until 400).map { it * 0.5 }  // 120 BPM
        val out = StructurePostprocessor.suggestions(
            listOf(
                seg(0.0, 0.3, "start"), seg(0.3, 10.0, "intro"), seg(10.0, 40.0, "verse"), seg(40.0, 56.0, "verse"),
                seg(56.0, 80.0, "chorus"), seg(80.0, 90.0, "inst"), seg(90.0, 120.0, "verse"), seg(120.0, 150.0, "chorus"),
                seg(150.0, 160.0, "solo"), seg(160.0, 165.0, "break"), seg(165.0, 180.0, "outro"), seg(180.0, 180.2, "end"),
            ),
            beats, beatsPerBar = 4,
        )
        assertEquals(
            listOf(SectionKind.Intro, SectionKind.Verse, SectionKind.PreChorus, SectionKind.Chorus, SectionKind.Interlude,
                SectionKind.Verse, SectionKind.Chorus, SectionKind.Solo, SectionKind.Break, SectionKind.Outro),
            out.map { it.kind },
        )
        assertEquals(listOf(1, 2), out.filter { it.kind == SectionKind.Verse }.map { it.number })
        val pre = out[2]
        assertTrue(pre.heuristic)
        assertEquals("verse", pre.modelLabel)
        assertEquals(0.8f * StructurePostprocessor.HEURISTIC_DISCOUNT, pre.confidence, 1e-6f)
        assertEquals(40_000L to 56_000L, pre.startMs to pre.endMs)
        assertFalse(out[3].heuristic)
    }

    @Test
    fun `trecho de menos de 1 s vira parte do vizinho`() {
        val out = StructurePostprocessor.suggestions(
            listOf(seg(0.0, 0.4, "intro"), seg(0.4, 20.0, "verse"), seg(20.0, 296.65, "chorus"),
                seg(296.65, 309.59, "outro"), seg(309.59, 309.62, "outro")),
            emptyList(), beatsPerBar = null,
        )
        assertEquals(listOf(SectionKind.Verse, SectionKind.Chorus, SectionKind.Outro), out.map { it.kind })
        assertEquals(0L, out.first().startMs)
        assertEquals(309_620L, out.last().endMs)
    }

    @Test
    fun `verso longo antes do refrao continua verso e inst junto da intro continua instrumental`() {
        val beats = (0 until 400).map { it * 0.5 }
        val out = StructurePostprocessor.suggestions(
            listOf(seg(0.0, 10.0, "intro"), seg(10.0, 20.0, "inst"), seg(20.0, 40.0, "verse"), seg(40.0, 60.0, "verse"),
                seg(60.0, 80.0, "chorus")),
            beats, beatsPerBar = 4,
        )
        assertEquals(
            listOf(SectionKind.Intro, SectionKind.Instrumental, SectionKind.Verse, SectionKind.Verse, SectionKind.Chorus),
            out.map { it.kind },
        )
        assertEquals(listOf(1, 1), out.filter { it.kind == SectionKind.Verse }.map { it.number })
        assertTrue(out.none { it.heuristic })
    }
}
