package dev.lethewind.omniread.omnipack

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Regressions for the strictness rules of contract section 9 (review findings contract-1..11). */
@RunWith(RobolectricTestRunner::class)
class PackStrictTest {
    @get:Rule val temp = TemporaryFolder()

    private fun read(bytes: ByteArray) = OmniPack.read(temp.newFile().apply { writeBytes(bytes) })

    private fun rejected(bytes: ByteArray): String = try {
        read(bytes)
        throw AssertionError("应当拒收")
    } catch (expected: OmniPack.Rejected) {
        expected.code
    }

    /** A STORED zip with every header field under the test's control. */
    private fun rawZip(
        entries: List<Pair<String, ByteArray>>, crcOf: Map<String, Long> = emptyMap(),
        centralExtra: ByteArray = ByteArray(0), localExtra: ByteArray = ByteArray(0),
        diskStart: Int = 0, descriptor: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        fun ByteArrayOutputStream.u16(v: Int) { write(v and 255); write((v ushr 8) and 255) }
        fun ByteArrayOutputStream.u32(v: Long) { u16(v.toInt() and 0xFFFF); u16((v ushr 16).toInt() and 0xFFFF) }
        val flags = if (descriptor) 8 else 0
        for ((name, data) in entries) {
            val offset = out.size().toLong()
            val crc = crcOf[name] ?: CRC32().apply { update(data) }.value
            val size = data.size.toLong()
            out.u32(0x04034b50); out.u16(20); out.u16(flags); out.u16(0); out.u32(0)
            out.u32(if (descriptor) 0 else crc); out.u32(if (descriptor) 0 else size); out.u32(if (descriptor) 0 else size)
            out.u16(name.length); out.u16(localExtra.size)
            out.write(name.toByteArray()); out.write(localExtra); out.write(data)
            if (descriptor) { out.u32(0x08074b50); out.u32(crc); out.u32(size); out.u32(size) }
            central.u32(0x02014b50); central.u16(20); central.u16(20); central.u16(flags); central.u16(0); central.u32(0)
            central.u32(crc); central.u32(size); central.u32(size)
            central.u16(name.length); central.u16(centralExtra.size); central.u16(0)
            central.u16(diskStart); central.u16(0); central.u32(0); central.u32(offset)
            central.write(name.toByteArray()); central.write(centralExtra)
        }
        val at = out.size().toLong()
        out.write(central.toByteArray())
        out.u32(0x06054b50); out.u16(0); out.u16(0); out.u16(entries.size); out.u16(entries.size)
        out.u32(central.size().toLong()); out.u32(at); out.u16(0)
        return out.toByteArray()
    }

    private fun withManifest(edit: (String) -> String) = rawZip(packEntries().map { (name, data) ->
        name to if (name == OmniPack.MANIFEST) edit(String(data)).toByteArray() else data
    })

    /** Adds `"x":<value>` as an ignored key at the root of a document. */
    private fun String.ignoring(value: String) = replaceFirst("{", "{\"x\":$value,")

    private val layoutText get() = String(Sample.layout)
    private val briefText get() = String(Sample.brief)

    private fun layoutProblem(text: String): String? {
        val result = read(pack(layout = text.toByteArray()))
        assertNotNull(result.brief)
        assertEquals(result.layout == null, result.problems.isNotEmpty())
        return result.problems.singleOrNull()
    }

    private fun briefProblem(text: String): String? {
        val result = read(pack(brief = text.toByteArray()))
        assertNotNull(result.layout)
        assertEquals(result.brief == null, result.problems.isNotEmpty())
        return result.problems.singleOrNull()
    }

    private fun String.swap(from: String, to: String): String {
        assertTrue("missing $from", contains(from))
        return replaceFirst(from, to)
    }

    @Test fun handWrittenContainerIsAcceptedAsTheBaseline() {
        for (descriptor in listOf(false, true)) {
            assertTrue(read(rawZip(packEntries(), descriptor = descriptor)).problems.isEmpty())
        }
    }

    @Test fun wrongCrcOnAnyEntryRejectsThePack() {
        for ((name, _) in packEntries()) for (descriptor in listOf(false, true)) {
            assertEquals(name, "structure",
                rejected(rawZip(packEntries(), crcOf = mapOf(name to 12345L), descriptor = descriptor)))
        }
    }

    @Test fun emptySidecarDegradesButEmptyPdfOrManifestRejects() {
        val noLayout = read(pack(layout = ByteArray(0)))
        assertNull(noLayout.layout)
        assertNotNull(noLayout.brief)
        val noBrief = read(pack(brief = ByteArray(0)))
        assertNull(noBrief.brief)
        assertNotNull(noBrief.layout)
        assertEquals("too_large", rejected(pack(pdf = ByteArray(0))))
        assertEquals("too_large", rejected(withManifest { "" }))
    }

    private val invalid = listOf(
        "TRUE", "True", "FALSE", "NULL", "nUll", "\"a\u0001b\"", "\"a\tb\"", "\"a\u0000b\"", "\"a\nb\"",
        "\"\\q\"", "\"\\'\"", "\"\\\n\"", "\"\\u+123\"", "1.", "01", "-", ".5", "+1", "1e", "NaN", "Infinity",
        "\"\\ud800\"", "\"\\udc00\"", "\"\\ud800\\u0041\"", "\"\\ud800x\"", "{\"a\":1,\"a\":2}",
        "[{\"a\":{\"b\":1,\"\\u0062\":2}}]", "[1,]", "{\"a\":1,}", "'a'", "/*c*/1", "1 2",
    )

    @Test fun everyDocumentIsStrictRfc8259EvenInsideIgnoredKeys() {
        for (bad in invalid) {
            assertNotNull("layout $bad", layoutProblem(layoutText.ignoring(bad)))
            assertNotNull("brief $bad", briefProblem(briefText.ignoring(bad)))
            assertEquals("manifest $bad", "manifest", rejected(withManifest { it.ignoring(bad) }))
        }
        val fine = "{\"s\":\"\\/\\\"\\\\\\b\\f\\n\\r\\t\\ud83d\\ude00 \u00e9\ud83d\ude00\\u0000\"," +
            "\"n\":[-0,0.5e+3,1E-2,10,true,false,null,{},[]]}"
        assertNull(layoutProblem(layoutText.ignoring(fine)))
        assertNull(briefProblem(briefText.ignoring(fine)))
        assertTrue(read(withManifest { it.ignoring(fine) }).problems.isEmpty())
    }

    @Test fun byteOrderMarkAndBadUtf8AreRefused() {
        assertNotNull(layoutProblem("\ufeff$layoutText"))
        assertNotNull(briefProblem("\ufeff$briefText"))
        assertEquals("manifest", rejected(withManifest { "\ufeff$it" }))
        val bytes = briefText.ignoring("\"?\"").toByteArray()
        bytes[bytes.indexOf('?'.code.toByte())] = 0xC0.toByte()
        assertNull(read(pack(brief = bytes)).brief)
    }

    private fun nested(levels: Int) = "[".repeat(levels) + "]".repeat(levels)
    private fun keys(count: Int) = (0 until count).joinToString(",", "{", "}") { "\"k$it\":0" }

    @Test fun depthKeyCountAndNumberLengthAreBounded() {
        // The root object is level 1, so an ignored value may add 63 more.
        assertNull(layoutProblem(layoutText.ignoring(nested(63))))
        assertNotNull(layoutProblem(layoutText.ignoring(nested(64))))
        assertNotNull(layoutProblem(layoutText.ignoring(nested(100_000))))
        assertNull(briefProblem(briefText.ignoring(keys(256))))
        assertNotNull(briefProblem(briefText.ignoring(keys(257))))
        assertNull(briefProblem(briefText.ignoring("1".repeat(64))))
        assertNotNull(briefProblem(briefText.ignoring("1".repeat(65))))
        assertEquals("manifest", rejected(withManifest { it.ignoring("1".repeat(1500)) }))
    }

    @Test(timeout = 60_000) fun hugeDocumentsAreHandledWithoutBuffering() {
        val manyKeys = buildString {
            append('{')
            var n = 0
            while (length < 30 shl 20) append("\"k").append(n++).append("\":0,")
            append("\"z\":0}")
        }
        assertNotNull(layoutProblem(manyKeys))
        assertNull(layoutProblem(layoutText.ignoring("\"" + "a".repeat(31 shl 20) + "\"")))
    }

    @Test fun zip64DiskNumbersAndBrokenExtraFieldsAreRefused() {
        fun extra(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }
        val harmless = extra(0x99, 0x99, 2, 0, 7, 7)
        assertTrue(read(rawZip(packEntries(), centralExtra = harmless, localExtra = harmless)).problems.isEmpty())
        val zip64 = extra(1, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        for (bad in listOf(zip64, harmless + zip64, extra(0x99, 0x99, 9, 0, 1), extra(0x99, 0x99, 0))) {
            assertEquals("structure", rejected(rawZip(packEntries(), centralExtra = bad)))
            assertEquals("structure", rejected(rawZip(packEntries(), localExtra = bad)))
        }
        assertEquals("structure", rejected(rawZip(packEntries(), diskStart = 3)))
    }

    private fun boxed(x0: String, x1: String, hashedX0: String, hashedX1: String): ByteArray {
        val hash = sha("0|paragraph|$hashedX0,0.000000,$hashedX1,1.000000|t".toByteArray())
        return ("{\"schema_version\":\"omnipaper.layout-ast.v1\",\"doc_sha256\":\"${Sample.id}\",\"engine\":\"e\"," +
            "\"page_count\":1,\"pages\":[{\"page_index\":0,\"width_pt\":1,\"height_pt\":1,\"column_count\":0," +
            "\"blocks\":[{\"block_id\":\"b\",\"reading_order\":0,\"block_type\":\"paragraph\",\"column_id\":-1," +
            "\"bbox_norm\":[$x0,0,$x1,1],\"text\":\"t\",\"lines\":[],\"sha256\":\"$hash\"}]}]}").toByteArray()
    }

    @Test fun negativeZeroKeepsItsSignInBlockHashesAndCanonicalText() {
        val signed = read(pack(layout = boxed("-0.0", "1", "-0.000000", "1.000000")))
        assertTrue(signed.problems.isEmpty())
        assertTrue(OmniPack.canonical(signed).contains("-0.000000,0.000000,1.000000,1.000000"))
        assertNull(read(pack(layout = boxed("-0.0", "1", "0.000000", "1.000000"))).layout)
    }

    @Test fun boxesMayNotLeaveThePage() {
        assertTrue(read(pack(layout = boxed("0", "1", "0.000000", "1.000000"))).problems.isEmpty())
        assertNull(read(pack(layout = boxed("-0.00005", "1", "-0.000050", "1.000000"))).layout)
        assertNull(read(pack(layout = boxed("0", "1.00005", "0.000000", "1.000050"))).layout)
    }

    private fun page(blocks: String) = "{\"schema_version\":\"omnipaper.layout-ast.v1\",\"doc_sha256\":\"${Sample.id}\"," +
        "\"engine\":\"e\",\"page_count\":1,\"pages\":[{\"page_index\":0,\"width_pt\":1,\"height_pt\":1," +
        "\"column_count\":1,\"blocks\":[$blocks]}]}"

    private val line = "{\"text\":\"\",\"bbox_norm\":[0,0,1,1],\"column_id\":0}"
    private val cell = "{\"row\":0,\"col\":0,\"rowspan\":1,\"colspan\":1,\"is_header\":false,\"text\":\"\"," +
        "\"bbox_norm\":[0,0,1,1]}"

    private fun block(n: Int, lines: Int = 0, table: String? = null): String {
        val type = if (table == null) "paragraph" else "table"
        val hash = sha("0|$type|0.000000,0.000000,1.000000,1.000000|".toByteArray())
        return "{\"block_id\":\"b$n\",\"reading_order\":$n,\"block_type\":\"$type\",\"column_id\":0," +
            "\"bbox_norm\":[0,0,1,1],\"text\":\"\",\"lines\":[${List(lines) { line }.joinToString(",")}]," +
            "\"sha256\":\"$hash\"" + (table?.let { ",\"table\":$it" } ?: "") + "}"
    }

    private fun table(rows: String = "1", cols: String = "1", cells: Int = 1) =
        "{\"rows\":$rows,\"cols\":$cols,\"cells\":[${List(cells) { cell }.joinToString(",")}]}"

    @Test fun childCountsTableSizesAndIntegerFieldsAreBounded() {
        assertNull(layoutProblem(page(block(0, lines = 5_000))))
        assertNotNull(layoutProblem(page(block(0, lines = 5_001))))
        assertNull(layoutProblem(page(block(0, table = table("5000", "5000")))))
        for (bad in listOf(table("0"), table(cols = "0"), table("5001"), table(cols = "5001"), table(cells = 0),
            table(cells = 5_001), table("1.0"), table("1e0"), table("2147483648"))) {
            assertNotNull(bad.take(40), layoutProblem(page(block(0, table = bad))))
        }
        val full = List(40) { block(it, lines = 5_000) }
        assertNull(layoutProblem(page(full.joinToString(","))))
        assertNotNull(layoutProblem(page((full + block(40, table = table())).joinToString(","))))
        assertNotNull(layoutProblem(layoutText.swap("\"column_id\": -1", "\"column_id\": -2")))
        assertNotNull(layoutProblem(layoutText.swap("\"column_count\": 2", "\"column_count\": -1")))
    }

    @Test fun briefListsReferencesAndStringsAreBounded() {
        fun notes(count: Int) = briefText.substringBefore("\"related_notes\"") + "\"related_notes\":[" +
            List(count) { "{\"note_id\":\"n\",\"excerpt\":\"\",\"updated_at\":\"\"}" }.joinToString(",") +
            "],\"total_bytes\":1}"
        assertNull(briefProblem(notes(64)))
        assertNotNull(briefProblem(notes(65)))
        val analogy = "{\"frame_id\":\"f\",\"title\":\"\",\"summary\":\"\",\"mismatch_risk\":\"\"," +
            "\"origin_space\":\"work\",\"source_refs\":[]}"
        fun analogies(count: Int) = briefText.substringBefore("\"analogies\"") + "\"analogies\":[" +
            List(count) { analogy }.joinToString(",") + "],\"related_notes\":[],\"total_bytes\":1}"
        assertNull(briefProblem(analogies(64)))
        assertNotNull(briefProblem(analogies(65)))
        for (page in listOf("p00", "p01", "p1000000")) {
            assertNotNull(page, briefProblem(briefText.swap("/p0/", "/$page/")))
        }
        fun titled(title: String) = briefText.swap("Coordinate-Preserving Spatial Reading", title)
        assertNull(briefProblem(titled("a".repeat(65_536))))
        assertNotNull(briefProblem(titled("a".repeat(65_537))))
        assertNull(briefProblem(titled("\ud83d\ude00".repeat(32_768))))
        assertNotNull(briefProblem(titled("\ud83d\ude00".repeat(32_769))))
    }

    @Test fun spaceIsTrimmedWithTheContractWhitespaceSet() {
        fun spaced(value: String) = briefText.swap("\"space\": \"work\"", "\"space\": \"$value\"")
        for (bad in listOf("health\u0085", "\u0085", "\u3000HeAlTh\u00a0", "\\u001chealth\\t", " ")) {
            assertNotNull(bad, briefProblem(spaced(bad)))
            assertNotNull(bad, briefProblem(briefText.swap("\"origin_space\": \"work\"", "\"origin_space\": \"$bad\"")))
        }
        for (good in listOf("healthy", "\u200bhealth", "work\u0085")) assertNull(good, briefProblem(spaced(good)))
    }

    @Test fun requiredRootFieldsAndTheIgnoredRootOriginSpace() {
        assertNull(briefProblem(briefText.ignoring("0").swap("\"x\":0", "\"origin_space\":\"health\"")))
        assertNotNull(layoutProblem(layoutText.swap("\"engine\"", "\"engine_\"")))
        for (name in listOf("schema_version", "doc_sha256")) {
            assertNotNull(name, layoutProblem(layoutText.swap("\"$name\"", "\"${name}_\"")))
            assertNotNull(name, briefProblem(briefText.swap("\"$name\"", "\"${name}_\"")))
        }
    }

    @Test fun persistedSidecarsAreHeldToTheSameRules() {
        val file = temp.newFile().apply { writeText(briefText.ignoring("TRUE")) }
        val failure = runCatching { OmniPack.readBrief(file, Sample.id) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }
}
