package com.pantheraspeech.tts

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipImportTest {
    @get:Rule val temp = TemporaryFolder()

    private fun engine(prefix: String): Map<String, ByteArray> = linkedMapOf(
        prefix + ZipImport.MACINTALK to "test SpeechSynthesis-4.0.74 engine".toByteArray(),
        prefix + ZipImport.DICTIONARY to "dictionary".toByteArray(),
        prefix + "Speech/Voices/Alex.SpeechVoice/Contents/Resources/Alex" to
            byteArrayOf(0, 1, 2, 3, 127),
    )

    private fun archive(entries: Map<String, ByteArray>): File = temp.newFile().also { file ->
        // No explicit directory entries: common ZIP writers omit them.
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
    }

    private fun sources(file: File) = listOf(ZipImport.source(file),
        ZipImport.Source(file.name, file.length(), { file.inputStream() }))

    @Test fun requestedLayoutsImportIdenticallyFromFilesAndStreams() {
        for (prefix in listOf("lion/", "LiOn/", "panthera/LION/",
                "panthera-data/Lion/", "PANTHERA-DATA/lIoN/")) {
            val entries = engine(prefix)
            val file = archive(entries + ("unrelated.txt" to byteArrayOf(9)))
            for (source in sources(file)) {
                val plan = ZipImport.inspect(source)
                assertNull("$prefix: ${plan.refusal}", plan.refusal)
                assertEquals(listOf("lion"), plan.gens)
                val root = temp.newFolder()
                assertEquals(listOf("lion"), ZipImport.extract(source, plan, root, { _, _ -> }, { false }))
                for ((name, bytes) in entries)
                    assertArrayEquals(bytes, File(root, "lion/" + name.removePrefix(prefix)).readBytes())
                assertEquals(listOf("lion"), root.list()!!.toList())
                assertFalse(File(root, "lion/unrelated.txt").exists())
            }
        }
    }

    /** A zip whose names an older tool wrote in a DOS code page, without the
     * zip's UTF-8 flag (panthera-speech#42; ssi263-speech#54, the same class).
     * The check read such a name as Latin-1 and passed the zip, but the
     * extraction read it as UTF-8 and threw -- after OK, possibly hundreds of
     * MB in -- and the streamed check refused the whole zip.  One stray
     * "LÉEME.TXT" ahead of the engine is enough. */
    @Test fun aDosCodePageNameNeitherRefusesNorBreaksTheImport() {
        val entries = linkedMapOf("lion/LÉEME.TXT" to "léame".toByteArray(), "für.txt" to byteArrayOf(1)) +
            engine("lion/")
        val file = temp.newFile().also { f ->
            ZipOutputStream(f.outputStream(), java.nio.charset.Charset.forName("IBM437")).use { zip ->
                for ((name, bytes) in entries) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
            }
        }
        for (source in sources(file)) {
            val plan = ZipImport.inspect(source)
            assertNull(plan.refusal)
            assertEquals(listOf("lion"), plan.gens)
            val root = temp.newFolder()
            assertEquals(listOf("lion"), ZipImport.extract(source, plan, root, { _, _ -> }, { false }))
            for ((name, bytes) in engine("lion/"))
                assertArrayEquals(bytes, File(root, "lion/" + name.removePrefix("lion/")).readBytes())
        }
    }

    /** An engine entry far larger than any real one -- a gigabyte of zeros,
     * about a megabyte in the zip -- is refused, not read whole
     * (panthera-speech#55; ssi263-speech#50, the same class).  The streamed
     * check read every engine entry with readBytes and only then compared it
     * with its cap: an OutOfMemoryError on the check thread, uncaught, took
     * the app down, the TTS service with it.  From a stream, where the size
     * is only known by reading. */
    @Test fun aHugeEngineEntryIsRefusedWithoutReadingItWhole() {
        val file = temp.newFile().also { f ->
            ZipOutputStream(f.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("lion/" + ZipImport.MACINTALK))
                val zeros = ByteArray(1 shl 20)
                repeat(1024) { zip.write(zeros) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("lion/" + ZipImport.DICTIONARY)); zip.write(byteArrayOf(1)); zip.closeEntry()
            }
        }
        val streamed = ZipImport.Source(file.name, file.length(), { file.inputStream() })
        val plan = ZipImport.inspect(streamed)
        assertNotNull(plan.refusal)
        assertTrue(plan.refusal!!, plan.refusal!!.contains("cannot tell which generation"))
    }

    /** Each entry under its cap is not enough (#55, found in review): any
     * folder's MacinTalk is read before the folder is judged, so a zip of
     * many 60 MB "engines" -- a few hundred KB compressed -- filled the heap
     * entry by entry.  What the check keeps is now one budget, all of them
     * together.  Eight of them, from a stream. */
    @Test fun manyLargeEnginesTogetherAreRefusedWithoutFillingTheHeap() {
        val file = temp.newFile().also { f ->
            ZipOutputStream(f.outputStream()).use { zip ->
                val zeros = ByteArray(1 shl 20)
                for (k in 0 until 8) {
                    zip.putNextEntry(ZipEntry("folder$k/" + ZipImport.MACINTALK))
                    repeat(60) { zip.write(zeros) }
                    zip.closeEntry()
                }
            }
        }
        val plan = ZipImport.inspect(ZipImport.Source(file.name, file.length(), { file.inputStream() }))
        assertNotNull(plan.refusal)
    }

    /** The version is found in the bytes now, not in a String made of up to
     * 64 MB of them (#55): the same answers as the pattern it replaces. */
    @Test fun theBinaryVersionSearchMatchesThePattern() {
        val pattern = Regex("SpeechSynthesis-(\\d+(?:\\.\\d+)+)")
        for (text in listOf("..SpeechSynthesis-4.0.74..", "SpeechSynthesis-3.6.59.1x", "SpeechSynthesis-3.",
                "SpeechSynthesis-12 later SpeechSynthesis-3.10.35", "SpeechSynthesis-", "nothing here",
                "SpeechSynthesis-.5 SpeechSynthesis-3.3", "SpeechSynthesis-3..4", "SpeechSynthesis-10.7.9.")) {
            val want = pattern.find(text)?.groupValues?.get(1)
            assertEquals(text, want, ZipImport.binaryVersion(text.toByteArray(Charsets.ISO_8859_1)))
        }
    }

    /** The bounded read behind the check (#55): an honest entry whole, in
     * one array of its own size; a size that lies or is unknown grows only up
     * to the cap; one byte past the cap is refused, and the count of what was
     * taken is right either way. */
    @Test fun aCappedReadKeepsWhatFitsAndRefusesWhatDoesNot() {
        val data = ByteArray(1000) { it.toByte() }
        fun read(declared: Long, cap: Long, bytes: ByteArray = data) =
            ZipImport.readCapped(bytes.inputStream(), declared, cap)
        read(1000, 4096).let { assertArrayEquals(data, it.bytes); assertEquals(1000, it.read) }
        read(10, 4096).let { assertArrayEquals("a size that lies low", data, it.bytes) }
        read(-1, 4096).let { assertArrayEquals("an unknown size", data, it.bytes) }
        read(1000, 1000).let { assertArrayEquals("exactly the cap", data, it.bytes) }
        read(1000, 999).let { assertNull("one byte past the cap", it.bytes); assertEquals(1000, it.read) }
        read(-1, 999).let { assertNull(it.bytes) }
        read(0, 4096, ByteArray(0)).let { assertArrayEquals(ByteArray(0), it.bytes); assertEquals(0, it.read) }
    }

    /** panthera-speech#41: a generation's worker process has the old engine
     * mapped, and an import replaced the folder under it without a word.  The
     * import hands its caller each generation's swap to run, once, while the
     * old folder is still whole and the new one is not yet in its place -- so
     * the caller can stop that generation's worker and keep another from
     * starting until the new folder is there.  (The first fix only announced the
     * swap; the next utterance then started a worker in the middle of it.) */
    @Test fun theSwapOfOneGenerationIsHandedOverOnce() {
        val file = archive(engine("lion/"))
        for (source in sources(file)) {
            val root = temp.newFolder()
            val old = File(root, "lion/old-engine").apply { parentFile!!.mkdirs(); writeText("old") }
            val seen = ArrayList<String>()
            ZipImport.extract(source, ZipImport.inspect(source), root, { _, _ -> }, { false }) { gen, swap ->
                seen.add("$gen before old=${old.exists()} new=${File(root, "lion/" + ZipImport.MACINTALK).exists()}")
                swap()
                seen.add("$gen after old=${old.exists()} new=${File(root, "lion/" + ZipImport.MACINTALK).exists()}")
            }
            assertEquals(listOf("lion before old=true new=false", "lion after old=false new=true"), seen)
        }
    }

    /** The trap in a parameter that is a function taking a function: a
     * caller that forgets to run what it is handed would import nothing and
     * be told it had.  It is told otherwise, and the old folder stays. */
    @Test fun aCallerThatDoesNotRunTheSwapIsNotToldItWorked() {
        val file = archive(engine("lion/"))
        val source = ZipImport.source(file)
        val root = temp.newFolder()
        val old = File(root, "lion/old-engine").apply { parentFile!!.mkdirs(); writeText("old") }
        try {
            ZipImport.extract(source, ZipImport.inspect(source), root, { _, _ -> }, { false }) { _, _ -> }
            fail("an import that swapped nothing reported success")
        } catch (e: java.io.IOException) { /* expected */ }
        assertTrue(old.exists())
        assertEquals(listOf("lion"), root.list()!!.toList())
    }

    /** A zip of two generations whose second turns out incomplete replaces
     * neither: every one is known to be whole before the first is touched.
     * (It used to find out about the second after replacing the first.) */
    @Test fun nothingIsReplacedUnlessEveryGenerationInThePlanIsWhole() {
        fun leopard(prefix: String) = engine(prefix).mapValues { (name, bytes) ->
            if (name.endsWith(ZipImport.MACINTALK)) "test SpeechSynthesis-3.6.59 engine".toByteArray() else bytes }
        val whole = archive(leopard("leopard/") + engine("lion/"))
        val plan = ZipImport.inspect(ZipImport.source(whole))
        assertNull(plan.refusal, plan.refusal)
        assertEquals(listOf("leopard", "lion"), plan.gens)
        // The same plan, read from a zip that has lost Lion's engine since.
        val cut = archive(leopard("leopard/") + engine("lion/").filterKeys { !it.endsWith(ZipImport.MACINTALK) })
        val root = temp.newFolder()
        val old = File(root, "leopard/old-engine").apply { parentFile!!.mkdirs(); writeText("old") }
        val swaps = ArrayList<String>()
        try {
            ZipImport.extract(ZipImport.Source(cut.name, cut.length(), { cut.inputStream() }), plan, root,
                { _, _ -> }, { false }) { gen, swap -> swaps.add(gen); swap() }
            fail("an import with half a generation reported success")
        } catch (e: java.io.IOException) {
            assertTrue(e.message, e.message!!.contains("lion"))
        }
        assertEquals(emptyList<String>(), swaps)
        assertTrue("Leopard was replaced before Lion was found incomplete", old.exists())
        assertEquals(listOf("leopard"), root.list()!!.toList())
    }

    /** A check that outlives its screen can be told to stop reading: it
     * stops at the next read, from a stream and from a file alike. */
    @Test fun aCheckThatIsCancelledStopsReading() {
        val file = archive(engine("lion/"))
        var polls = 0
        val streamed = ZipImport.Source(file.name, file.length(), { file.inputStream() })
        try {
            ZipImport.inspect(streamed) { ++polls > 1 }
            fail("expected the cancel")
        } catch (e: ZipImport.Cancelled) { /* expected */ }
        assertNull(ZipImport.inspect(streamed) { false }.refusal)
        // From a file: not at the first poll, after the directory is read,
        // but at an entry's own -- the one inside the loop over entries.
        polls = 0
        try {
            ZipImport.inspect(ZipImport.source(file)) { ++polls > 1 }
            fail("expected the cancel from a file too")
        } catch (e: ZipImport.Cancelled) { /* expected */ }
        assertEquals(2, polls)
    }

    @Test fun aSingleEngineAtTheRootStillImports() {
        val file = archive(engine(""))
        for (source in sources(file)) {
            val plan = ZipImport.inspect(source)
            assertNull(plan.refusal)
            val root = temp.newFolder()
            ZipImport.extract(source, plan, root, { _, _ -> }, { false })
            assertArrayEquals(engine("").getValue(ZipImport.MACINTALK),
                File(root, "lion/" + ZipImport.MACINTALK).readBytes())
        }
    }

    @Test fun unrecognizedAndMissingGenerationFoldersAreRefusedBeforeEngineReads() {
        for (prefix in listOf("panthera/", "panthera-data/", "panthera/other/",
                "panthera/backup/lion/", "backup/lion/", "other/")) {
            val entries = engine(prefix).map { (name, bytes) ->
                ZipImport.Entry(name, bytes.size.toLong(), 0, 0, 0)
            }
            val plan = ZipImport.plan(entries) { error("invalid layout read engine data") }
            assertTrue("$prefix: ${plan.refusal}", plan.refusal!!.contains("generation folder"))
        }
    }

    @Test fun allGenerationNamesAllowMixedCaseAndStillUseEngineVersions() {
        for ((folder, version, gen) in listOf(
                Triple("TiGeR", "3.3", "tiger"),
                Triple("LEOPARD", "3.6.59", "leopard"),
                Triple("SnowLeopard", "3.10.35", "snowleopard"),
                Triple("lIoN", "4.0.74", "lion"))) {
            val prefix = "panthera-data/$folder/"
            val entries = engine(prefix) + (prefix + ZipImport.INFO_PLIST to
                "<key>CFBundleVersion</key><string>$version</string>".toByteArray())
            for (source in sources(archive(entries))) {
                val plan = ZipImport.inspect(source)
                assertNull(plan.refusal)
                assertEquals(listOf(gen), plan.gens)
            }
        }
    }

    @Test fun outspokenArchivesGetAnExplanationAndAreNeverExtracted() {
        for (prefix in listOf("outspoken/", "outspoken-data/", "OuTsPoKeN-DaTa/")) {
            // Even plausible Panthera data inside the wrong application's wrapper
            // must be refused, as must an archive containing just that directory.
            for (entries in listOf(engine(prefix + "lion/"), mapOf(prefix to byteArrayOf()))) {
                val file = archive(entries)
                for (source in sources(file)) {
                    val plan = ZipImport.inspect(source)
                    assertTrue(plan.refusal!!.contains("Outspoken TTS for Android"))
                    val root = temp.newFolder()
                    try {
                        ZipImport.extract(source, plan, root, { _, _ -> }, { false })
                        fail("Outspoken archive was extracted")
                    } catch (_: IllegalStateException) { }
                    assertTrue(root.list()!!.isEmpty())
                }
            }
        }
    }

    @Test fun missingGenerationOrIncompleteEngineCannotReplaceExistingData() {
        for (entries in listOf(
                mapOf("panthera/readme.txt" to byteArrayOf(1)),
                mapOf("panthera-data/LION/readme.txt" to byteArrayOf(1)),
                mapOf("lion/readme.txt" to byteArrayOf(1)))) {
            val file = archive(entries)
            for (source in sources(file)) {
                val root = temp.newFolder()
                val existing = File(root, "lion/keep").apply { parentFile!!.mkdirs(); writeText("existing") }
                val plan = ZipImport.inspect(source)
                assertNotNull(plan.refusal)
                try {
                    ZipImport.extract(source, plan, root, { _, _ -> }, { false })
                    fail("refused plan was extracted")
                } catch (_: IllegalStateException) { }
                assertEquals("existing", existing.readText())
                assertEquals(listOf("lion"), root.list()!!.toList())
            }
        }
    }
}
