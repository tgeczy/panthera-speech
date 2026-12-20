package com.pantheraspeech.tts

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream

/**
 * Engine data from a zip file.
 *
 * The desktop add-on extracts a generation's folder -- `Speech` and
 * `SpeechDictionary.framework` and the rest -- and a person zips that folder
 * to get it onto a phone in one piece. The zip may hold the folder itself
 * (`lion/Speech/...`), or its contents at the top (`Speech/...`), or all four
 * generations side by side. Named generation folders may also sit immediately
 * inside panthera/ or panthera-data/. These directory names
 * are matched without regard to case. The folder's name is never trusted, because
 * "lion.zip" with Leopard inside is an easy thing to make. The engine says
 * what it is: `Info.plist` beside the MacinTalk binary names its version, and
 * where an extraction carries no plist (Lion's does not), the binary itself
 * does, in its build path. 3.3 is Tiger, 3.6 Leopard, 3.10 Snow Leopard and
 * 4.0 Lion; 4.1 is Mountain Lion's 64-bit engine, refused by name.
 *
 * Reading the zip is `java.util.zip`, which is the platform's own: nothing
 * here needs a library, and nothing needs a licence.
 *
 * Two passes. The check reads the central directory at the end of the file
 * when the file can be seeked -- a few kilobytes, so the question "what is
 * in here?" is answered before the confirm dialog, not after seven hundred
 * megabytes of Alex have been inflated. A source that cannot seek (a cloud
 * provider's pipe) is scanned front to back instead, which is slower and
 * gives the same answer. The import itself is one streamed pass, written
 * into `<gen>.importing` beside the real folder and swapped in only at the
 * end, so a failed or cancelled import leaves what was there alone.
 */
object ZipImport {
    const val MACINTALK = "Speech/Synthesizers/MacinTalk.SpeechSynthesizer/Contents/MacOS/MacinTalk"
    const val INFO_PLIST = "Speech/Synthesizers/MacinTalk.SpeechSynthesizer/Contents/Info.plist"
    const val VERSION_PLIST = "Speech/Synthesizers/MacinTalk.SpeechSynthesizer/Contents/version.plist"
    const val DICTIONARY = "SpeechDictionary.framework/Versions/A/SpeechDictionary"
    const val VOICES = "Speech/Voices/"
    /** Visible so that removing a generation also clears a half-finished
     * import of it, the way it clears ProtectedStorage.MOVING. */
    const val IMPORTING = ".importing"

    /** How a name without the zip's UTF-8 flag is read: Latin-1, which takes
     * every byte (panthera-speech#42; ssi263-speech#54, the same class).  An
     * older tool -- or 7-Zip by default -- writes a non-ASCII name in a DOS
     * code page without the flag, and the one-argument ZipInputStream reads it
     * as UTF-8 and throws: the streamed check refused the whole zip, and the
     * extraction failed after OK, possibly hundreds of MB in, though the
     * seekable check had passed it.  A flagged name is UTF-8 as before; the
     * seekable check already read names this way, and an engine is found by
     * its content, never by a stray readme's name. */
    private val NAMES = Charsets.ISO_8859_1

    /** The most of an entry the check ever holds: a plist, and the engine
     * binary it reads a version from.  Real Apple data is far below both. Read
     * in pieces and dropped past these, so neither a huge entry nor one that
     * lies about its size can fill the heap (panthera-speech#55;
     * ssi263-speech#50, the same class): an OutOfMemoryError on the check
     * thread is not caught, and took the app and its TTS service down. */
    private const val PLIST_CAP = 1L shl 20
    private const val ENGINE_CAP = 64L shl 20
    /** All that a streamed check keeps at once, every engine and plist in
     * the zip together: one entry's cap.  Real engine binaries are a few MB,
     * so a zip of all four generations is far inside it. */
    private const val KEPT_BUDGET = ENGINE_CAP

    private fun capFor(name: String) =
        if (name.endsWith("Info.plist") || name.endsWith("version.plist")) PLIST_CAP else ENGINE_CAP

    /** The bytes, twice over: a fresh stream from the start for the import,
     * and the same file as a channel when it can be seeked, for the check. */
    class Source(val name: String, val size: Long,
                 private val stream: () -> InputStream,
                 private val seekable: (() -> FileChannel?)? = null) {
        fun open(): InputStream = stream()
        fun channel(): FileChannel? = try { seekable?.invoke() } catch (e: Exception) { null }
    }

    /** A zip on disk, by path: the adb route, and the tests. */
    fun source(file: File) = Source(file.name, file.length(),
        { FileInputStream(file) }, { FileInputStream(file).channel })

    /** A zip the system picker handed over. Its display name and size come
     * from the provider; a provider that will not say a size says -1. */
    fun source(ctx: Context, uri: Uri): Source {
        val resolver = ctx.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "zip"
        var size = -1L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }
                        ?.let { i -> if (!c.isNull(i)) name = c.getString(i) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }
                        ?.let { i -> if (!c.isNull(i)) size = c.getLong(i) }
                }
            }
        } catch (e: Exception) { /* the name is a courtesy */ }
        if (size < 0) try {
            resolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
        } catch (e: Exception) { /* then the progress counts files instead */ }
        return Source(name, size,
            { resolver.openInputStream(uri) ?: throw IOException("Cannot open $name") },
            seekable@{
                val pfd = resolver.openFileDescriptor(uri, "r") ?: return@seekable null
                val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
                // A pipe answers a size of zero, or throws; a file answers.
                val seekable = try { stream.channel.size() > 0 } catch (e: IOException) { false }
                if (seekable) stream.channel else { stream.close(); null }
            })
    }

    // ---- what is in the zip ----------------------------------------------

    class Entry(val name: String, val size: Long, val compressed: Long,
                val method: Int, val offset: Long)

    /** One engine folder inside the zip. */
    class Found(
        val prefix: String,       // what precedes Speech/: "lion/", or ""
        val version: String?,     // "3.6.59"; null when nothing named it
        val gen: String?,         // the generation that version is; null if none
        val voices: Int,
        val dictionary: Boolean,
        val bytes: Long,          // unpacked, everything under the prefix
        val files: Int,
    )

    /** The answer to "can this be imported, and as what?". Either `refusal`
     * says why not, in words meant for the person holding the phone, or
     * `found` lists what will be imported. */
    class Plan(val found: List<Found>, val refusal: String?) {
        val gens: List<String> get() = found.mapNotNull { it.gen }
        val bytes: Long get() = found.sumOf { it.bytes }
    }

    /** `cancelled()` is polled between reads, and stops the check with
     * [Cancelled] at the next one: a check outlives the screen that started
     * it, and should not go on reading a zip nobody is waiting for.  A read
     * that never returns is not interrupted; the thread waits it out. */
    fun inspect(source: Source, cancelled: () -> Boolean = { false }): Plan {
        val channel = source.channel()
        return if (channel != null) channel.use { inspectSeekable(it, cancelled) }
        else inspectStreamed(source, cancelled)
    }

    /** The version in a plist: `CFBundleVersion`, else the short version. */
    fun plistVersion(text: String): String? {
        for (key in listOf("CFBundleVersion", "CFBundleShortVersionString")) {
            val m = Regex("<key>$key</key>\\s*<string>([^<]+)</string>").find(text) ?: continue
            return m.groupValues[1].trim()
        }
        return null
    }

    /** The version in the binary's build path: Leopard's, Snow Leopard's and
     * Lion's engines carry `SpeechSynthesis-3.6.59` and the like. Tiger's
     * does not, and needs its plist. */
    fun binaryVersion(bytes: ByteArray): String? {
        // Searched in the bytes, not in a String made of them: up to 64 MB of
        // binary as a String is up to 128 MB more on the check thread (#55).
        // The same as the pattern SpeechSynthesis-(\d+(?:\.\d+)+).
        var at = 0
        while (true) {
            at = indexOf(bytes, VERSION_MARK, at)
            if (at < 0) return null
            var i = at + VERSION_MARK.size
            val start = i
            var parts = 0
            while (true) {
                val digits = i
                while (i < bytes.size && bytes[i] in '0'.code.toByte()..'9'.code.toByte()) i++
                if (i == digits) break                 // no digit: no number here
                parts++
                if (i < bytes.size && bytes[i] == '.'.code.toByte() &&
                    i + 1 < bytes.size && bytes[i + 1] in '0'.code.toByte()..'9'.code.toByte()) i++
                else break
            }
            if (parts >= 2) return String(bytes, start, i - start, Charsets.ISO_8859_1)
            at += 1
        }
    }

    private val VERSION_MARK = "SpeechSynthesis-".toByteArray(Charsets.ISO_8859_1)

    private fun indexOf(bytes: ByteArray, mark: ByteArray, from: Int): Int {
        var i = from
        val last = bytes.size - mark.size
        outer@ while (i <= last) {
            for (k in mark.indices) if (bytes[i + k] != mark[k]) { i++; continue@outer }
            return i
        }
        return -1
    }

    /** Which generation a MacinTalk version belongs to, or null. */
    fun genFor(version: String): String? {
        val parts = version.split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return when {
            major == 3 && minor <= 5 -> PantheraEngine.GEN_TIGER
            major == 3 && minor <= 9 -> PantheraEngine.GEN_LEOPARD
            major == 3 -> PantheraEngine.GEN_SNOW_LEOPARD
            major == 4 && minor == 0 -> PantheraEngine.GEN_LION
            else -> null
        }
    }

    /** Why a version is refused, in a sentence with the version in it. */
    fun refusalFor(version: String): String {
        val major = version.substringBefore('.').toIntOrNull()
        return if (major != null && major >= 4)
            "MacinTalk $version is Mountain Lion's or later, a 64-bit-only engine. " +
            "This app runs the 32-bit engines: Tiger 3.3, Leopard 3.6, Snow Leopard 3.10 and Lion 4.0."
        else
            "MacinTalk $version is not a version this app knows. It runs Tiger 3.3, " +
            "Leopard 3.6, Snow Leopard 3.10 and Lion 4.0."
    }

    /** Slashes one way, and nothing that leaves the folder. Null means the
     * entry is not a file worth looking at: a directory, Finder's resource
     * forks, a desktop services file. */
    fun cleanName(raw: String): String? {
        val name = raw.replace('\\', '/')
        if (name.endsWith("/")) return null
        val parts = name.split('/')
        if (parts.any { it == "__MACOSX" } || parts.last() == ".DS_Store") return null
        return name
    }

    fun unsafe(name: String): Boolean =
        name.startsWith("/") || name.split('/').any { it == ".." || it.isEmpty() }

    private val wrappers = listOf("panthera", "panthera-data")

    private fun generationFolder(name: String) =
        PantheraEngine.GENERATIONS.any { it.equals(name, ignoreCase = true) }

    /** Check only the outer layout; the engine bytes still identify the version.
     * Keep the documented single-engine Speech/ layout at the archive root. */
    private fun supportedPrefix(prefix: String): Boolean {
        if (prefix.isEmpty()) return true
        val parts = prefix.removeSuffix("/").split('/')
        return when (parts.size) {
            1 -> generationFolder(parts[0])
            2 -> wrappers.any { it.equals(parts[0], ignoreCase = true) } && generationFolder(parts[1])
            else -> false
        }
    }

    private const val LAYOUT_HELP =
        "Put tiger, leopard, snowleopard or lion folders at the top of the zip, " +
        "or directly inside panthera or panthera-data. " +
        "Folder names may use any casing. A single engine's Speech and " +
        "SpeechDictionary.framework folders may also be at the top."

    /** Decide from the entry list what the zip holds. `read` fetches one
     * entry's bytes, for the plist and, failing that, the binary. */
    fun plan(entries: List<Entry>, read: (Entry) -> ByteArray?): Plan {
        val byName = LinkedHashMap<String, Entry>()
        for (e in entries) {
            val name = cleanName(e.name) ?: continue
            if (unsafe(name)) return Plan(emptyList(),
                "The zip holds a path that leaves its own folder (${e.name}), so it is not one this app will unpack.")
            byName[name] = e
        }
        if (entries.any {
                val top = it.name.replace('\\', '/').substringBefore('/')
                top.equals("outspoken", ignoreCase = true) ||
                    top.equals("outspoken-data", ignoreCase = true)
            }) return Plan(emptyList(),
                "Whoops, did you mean Outspoken TTS for Android? " +
                "This zip has Outspoken folders. Choose a zip with Panthera engine data instead.")
        val prefixes = byName.keys.filter { it == MACINTALK || it.endsWith("/$MACINTALK") }
            .map { it.removeSuffix(MACINTALK) }
        if (prefixes.isEmpty()) {
            val flattened = byName.keys.any { it == "MacinTalk" || it.endsWith("/MacinTalk") }
            return Plan(emptyList(), if (flattened)
                "The zip holds MacinTalk without its bundle around it, so nothing in it says which " +
                "generation it is. Zip the folder the desktop add-on extracted: it holds Speech and " +
                "SpeechDictionary.framework."
            else
                "No engine in this zip. " + LAYOUT_HELP)
        }
        val unsupported = prefixes.firstOrNull { !supportedPrefix(it) }
        if (unsupported != null) return Plan(emptyList(),
            "No supported generation folder at $unsupported. " + LAYOUT_HELP)
        val found = ArrayList<Found>()
        for (prefix in prefixes) {
            var version: String? = null
            for (plist in listOf(INFO_PLIST, VERSION_PLIST)) {
                val e = byName[prefix + plist] ?: continue
                if (e.size > PLIST_CAP) continue
                version = read(e)?.let { plistVersion(String(it, Charsets.UTF_8)) }
                if (version != null) break
            }
            if (version == null) byName[prefix + MACINTALK]?.let { e ->
                if (e.size <= ENGINE_CAP) version = read(e)?.let { binaryVersion(it) }
            }
            val under = byName.entries.filter { it.key.startsWith(prefix) }
            val voices = under.map { it.key.removePrefix(prefix) }
                .filter { it.startsWith(VOICES) }
                .mapNotNull { it.removePrefix(VOICES).substringBefore('/').takeIf { v -> v.endsWith(".SpeechVoice") } }
                .toSet().size
            found.add(Found(prefix, version, version?.let { genFor(it) }, voices,
                byName.containsKey(prefix + DICTIONARY),
                under.sumOf { it.value.size.coerceAtLeast(0) }, under.size))
        }
        for (f in found) {
            val where = if (f.prefix.isEmpty()) "at the top of the zip" else "under ${f.prefix}"
            if (f.version == null) return Plan(found,
                "The engine $where has neither an Info.plist nor a build path naming its version, " +
                "so this app cannot tell which generation it is.")
            if (f.gen == null) return Plan(found, "The engine $where: " + refusalFor(f.version))
            if (!f.dictionary) return Plan(found,
                "The engine $where has no SpeechDictionary.framework beside it, and cannot speak without one. " +
                "Zip the whole folder the desktop add-on extracted.")
            if (f.voices == 0) return Plan(found,
                "The engine $where has no voices: nothing under Speech/Voices. Zip the whole folder.")
        }
        val twice = found.groupBy { it.gen }.filter { it.value.size > 1 }.keys.firstOrNull()
        if (twice != null) return Plan(found,
            "The zip holds ${PantheraEngine.genLabel(twice)} twice, in different folders, " +
            "and this app cannot choose between them.")
        return Plan(found, null)
    }

    // ---- the central directory, for a file that can be seeked --------------

    private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
    private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL

    private fun FileChannel.readFully(position: Long, length: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        var at = position
        while (buffer.hasRemaining()) {
            val n = read(buffer, at)
            if (n < 0) throw EOFException("zip ends early")
            at += n
        }
        buffer.flip()
        return buffer
    }

    /** The entries, from the central directory at the end of the file.
     * Zip64 is honoured where a zipper used it; a comment up to the format's
     * limit is searched past. Throws when this is not a zip. */
    fun centralDirectory(channel: FileChannel): List<Entry> {
        val size = channel.size()
        val tailLength = minOf(size, 22L + 0xffff).toInt()
        val tail = channel.readFully(size - tailLength, tailLength)
        var eocd = -1
        var i = tailLength - 22
        while (i >= 0) { if (tail.u32(i) == 0x06054b50L) { eocd = i; break }; i-- }
        if (eocd < 0) throw IOException("not a zip file")
        var count = tail.u16(eocd + 10).toLong()
        var cdSize = tail.u32(eocd + 12)
        var cdOffset = tail.u32(eocd + 16)
        if (count == 0xffffL || cdSize == 0xffffffffL || cdOffset == 0xffffffffL) {
            // Zip64: the locator sits just before the record and points at the
            // 64-bit record, whose counts are the ones to believe.
            val locatorAt = size - tailLength + eocd - 20
            if (locatorAt >= 0) {
                val locator = channel.readFully(locatorAt, 20)
                if (locator.u32(0) == 0x07064b50L) {
                    val record = channel.readFully(locator.getLong(8), 56)
                    if (record.u32(0) == 0x06064b50L) {
                        count = record.getLong(32)
                        cdSize = record.getLong(40)
                        cdOffset = record.getLong(48)
                    }
                }
            }
        }
        if (cdSize > 256L shl 20 || cdOffset + cdSize > size) throw IOException("zip directory out of range")
        val cd = channel.readFully(cdOffset, cdSize.toInt())
        val entries = ArrayList<Entry>(count.coerceAtMost(1 shl 20).toInt())
        var at = 0
        while (at + 46 <= cd.limit() && entries.size < count) {
            if (cd.u32(at) != 0x02014b50L) throw IOException("zip directory damaged")
            val flags = cd.u16(at + 8)
            val method = cd.u16(at + 10)
            var compressed = cd.u32(at + 20)
            var uncompressed = cd.u32(at + 24)
            val nameLength = cd.u16(at + 28)
            val extraLength = cd.u16(at + 30)
            val commentLength = cd.u16(at + 32)
            var offset = cd.u32(at + 42)
            val nameBytes = ByteArray(nameLength).also { cd.position(at + 46); cd.get(it) }
            val name = String(nameBytes, if (flags and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1)
            // The zip64 extra field carries whichever of the three overflowed,
            // in this order, and only those.
            var extraAt = at + 46 + nameLength
            val extraEnd = extraAt + extraLength
            while (extraAt + 4 <= extraEnd) {
                val id = cd.u16(extraAt); val length = cd.u16(extraAt + 2)
                if (id == 1) {
                    var f = extraAt + 4
                    if (uncompressed == 0xffffffffL && f + 8 <= extraAt + 4 + length) { uncompressed = cd.getLong(f); f += 8 }
                    if (compressed == 0xffffffffL && f + 8 <= extraAt + 4 + length) { compressed = cd.getLong(f); f += 8 }
                    if (offset == 0xffffffffL && f + 8 <= extraAt + 4 + length) { offset = cd.getLong(f) }
                }
                extraAt += 4 + length
            }
            entries.add(Entry(name, uncompressed, compressed, method, offset))
            at += 46 + nameLength + extraLength + commentLength
        }
        return entries
    }

    /** One entry's bytes, read in place: stored or deflated, nothing else. */
    fun readEntry(channel: FileChannel, entry: Entry, cap: Long = ENGINE_CAP): ByteArray? {
        val header = channel.readFully(entry.offset, 30)
        if (header.u32(0) != 0x04034b50L) return null
        val dataAt = entry.offset + 30 + header.u16(26) + header.u16(28)
        val stream: InputStream = when (entry.method) {
            0 -> ChannelInputStream(channel, dataAt, entry.compressed, pad = false)
            8 -> InflaterInputStream(ChannelInputStream(channel, dataAt, entry.compressed, pad = true),
                Inflater(true), 1 shl 16)
            else -> return null
        }
        // At most the largest cap, whatever the entry declares: a damaged or
        // lying size would otherwise inflate into the heap (#55).
        return stream.use { readCapped(it, entry.size, cap).bytes }
    }

    /** What [readCapped] read: the bytes, or null when there were more than
     * the cap; and how many bytes it took from the stream either way. */
    class Capped(val bytes: ByteArray?, val read: Long)

    /** At most `cap` bytes of `input` (#55).  The buffer is the size the entry
     * declares, so an honest entry costs exactly its size, read in place --
     * no doubling buffer and no copy: at 60 MB the check holds one array, not
     * three.  A size that lies, or is unknown, grows the buffer only up to
     * the cap; one byte past it and the entry is refused. */
    fun readCapped(input: InputStream, declared: Long, cap: Long): Capped {
        var buf = ByteArray(if (declared in 1..cap) declared.toInt() else minOf(cap, 1L shl 16).toInt())
        var len = 0
        while (true) {
            if (len == buf.size) {
                // Full: is there more?  An honest entry ends here, in its one array.
                val next = input.read()
                if (next < 0) return Capped(buf, len.toLong())
                if (buf.size.toLong() >= cap) return Capped(null, len + 1L)
                buf = buf.copyOf(minOf(buf.size.toLong() * 2, cap).toInt())
                buf[len++] = next.toByte()
                continue
            }
            val n = input.read(buf, len, buf.size - len)
            if (n < 0) break
            len += n
        }
        return Capped(if (len == buf.size) buf else buf.copyOf(len), len.toLong())
    }

    /** `length` bytes of the file from `start` -- and, for deflated data, one
     * zero byte more: raw deflate through zlib wants a byte past the end of
     * its input to finish on, and the JDK's own ZipFile feeds it exactly this. */
    private class ChannelInputStream(private val channel: FileChannel, start: Long,
                                     private val length: Long, pad: Boolean) : InputStream() {
        private var at = start
        private var left = length
        private var padded = !pad
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left <= 0) {
                if (padded) return -1
                padded = true; b[off] = 0
                return 1
            }
            val n = channel.read(ByteBuffer.wrap(b, off, minOf(len.toLong(), left).toInt()), at)
            if (n < 0) return -1
            at += n; left -= n
            return n
        }
    }

    private fun inspectSeekable(channel: FileChannel, cancelled: () -> Boolean): Plan = try {
        val entries = centralDirectory(channel)
        if (cancelled()) throw Cancelled()
        plan(entries) { if (cancelled()) throw Cancelled(); readEntry(channel, it, capFor(it.name)) }
    } catch (e: Cancelled) {
        throw e
    } catch (e: IOException) {
        Plan(emptyList(), "This is not a zip file this app can read (${e.message}).")
    }

    // ---- front to back, for a source that cannot be seeked -----------------

    private fun inspectStreamed(source: Source, cancelled: () -> Boolean): Plan = try {
        val entries = ArrayList<Entry>()
        val kept = HashMap<String, ByteArray>()
        var keptBytes = 0L
        ZipInputStream(BufferedInputStream(source.open(), 1 shl 16), NAMES).use { zip ->
            while (true) {
                if (cancelled()) throw Cancelled()
                val e = zip.nextEntry ?: break
                val name = cleanName(e.name)
                val wanted = name != null && (name.endsWith("/$INFO_PLIST") || name == INFO_PLIST ||
                    name.endsWith("/$VERSION_PLIST") || name == VERSION_PLIST ||
                    name.endsWith("/$MACINTALK") || name == MACINTALK)
                var size = 0L
                if (wanted) {
                    // In pieces, kept only up to the cap: the size is known
                    // only by reading, and reading a huge entry whole took the
                    // app down before the cap was ever compared (#55).
                    val cap = if (name!!.endsWith("Info.plist") || name.endsWith("version.plist"))
                        PLIST_CAP else ENGINE_CAP
                    // And a budget for all of them together: each entry under
                    // its cap, three engines' worth was still enough to run
                    // the heap out (#55).  Real binaries are a few MB.
                    val got = readCapped(zip, e.size, minOf(cap, KEPT_BUDGET - keptBytes))
                    size = got.read
                    if (got.bytes != null) { kept[name] = got.bytes; keptBytes += got.bytes.size }
                    else {                                 // too big to keep: count the rest
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            if (cancelled()) throw Cancelled()
                            val n = zip.read(buffer); if (n < 0) break; size += n
                        }
                    }
                } else {
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) throw Cancelled()
                        val n = zip.read(buffer); if (n < 0) break; size += n
                    }
                }
                entries.add(Entry(e.name, size, e.compressedSize, e.method, -1))
                zip.closeEntry()
            }
        }
        if (entries.isEmpty()) throw IOException("no entries")
        plan(entries) { kept[cleanName(it.name)] }
    } catch (e: Cancelled) {
        throw e
    } catch (e: IOException) {
        // Android's own ZipInputStream refuses a `..` path before this code
        // sees it; the refusal reads the same either way.
        val path = Regex("Invalid zip entry path: (.*)").find(e.message ?: "")?.groupValues?.get(1)
        if (path != null) Plan(emptyList(),
            "The zip holds a path that leaves its own folder ($path), so it is not one this app will unpack.")
        else Plan(emptyList(), "This is not a zip file this app can read (${e.message}).")
    }

    // ---- the import itself --------------------------------------------------

    class Cancelled : IOException("cancelled")

    /** Unpack every engine in `plan` under `root`, one folder per generation,
     * replacing what is there only once the whole zip has been written.
     * `progress(done, total)` is called as bytes of the zip go by; `total` is
     * -1 when the source would not say its size. `cancelled()` is polled
     * between writes. Returns the generations now in place.
     *
     * `swap(generation, run)` is handed each generation's swap as a function
     * to run, once, with the old folder still whole (panthera-speech#41).
     * That generation's worker has the old engine and its voice banks mapped,
     * in a process of its own, and nothing told it: after an import of
     * another build the old binary went on speaking with the new voice files
     * until the worker happened to be retired for some other reason.  The first fix
     * announced the swap, and the settings screen retired the worker -- but
     * the next utterance starts another, and one started between the retiring
     * and the rename mapped the old folder all the same.  So the caller is
     * given the swap itself, and runs it with the worker stopped and none
     * able to start (PantheraWorkers.whileStopped).  Removal does the same. */
    fun extract(source: Source, plan: Plan, root: File,
                progress: (Long, Long) -> Unit, cancelled: () -> Boolean,
                swap: (String, () -> Unit) -> Unit = { _, run -> run() }): List<String> {
        check(plan.refusal == null && plan.found.isNotEmpty()) { "nothing to import" }
        // The longest prefix wins, so a zip with an engine at its top and
        // another under lion/ sends lion/'s files to lion.
        val targets = plan.found.sortedByDescending { it.prefix.length }
            .map { it to File(root, it.gen + IMPORTING) }
        root.mkdirs()
        for ((_, dir) in targets) if (dir.exists()) dir.deleteRecursively()
        val counting = CountingInputStream(source.open())
        try {
            ZipInputStream(BufferedInputStream(counting, 1 shl 16), NAMES).use { zip ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val e = zip.nextEntry ?: break
                    val name = cleanName(e.name)
                    val target = name?.let { n -> targets.firstOrNull { n.startsWith(it.first.prefix) } }
                    if (name == null || target == null || unsafe(name)) { zip.closeEntry(); continue }
                    val out = File(target.second, name.removePrefix(target.first.prefix))
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { o ->
                        while (true) {
                            if (cancelled()) throw Cancelled()
                            val n = zip.read(buffer)
                            if (n < 0) break
                            o.write(buffer, 0, n)
                            progress(counting.count, source.size)
                        }
                    }
                    zip.closeEntry()
                }
            }
            // Everything is on disk. Now, and only now, the swap, in the
            // order the plan named them.
            val done = ArrayList<String>()
            // All of them complete before any is replaced: a zip of two
            // generations, the second cut short, must not replace the first.
            for (found in plan.found)
                if (!File(targets.first { it.first === found }.second, MACINTALK).isFile)
                    throw IOException("the import of ${found.gen} is incomplete")
            for (found in plan.found) {
                val dir = targets.first { it.first === found }.second
                val gen = found.gen!!
                val live = File(root, gen)
                // A caller that is handed the swap and does not run it would
                // otherwise be told the import had worked.
                var swapped = false
                swap(gen) {
                    if (live.exists()) live.deleteRecursively()
                    if (!dir.renameTo(live)) throw IOException("could not move $gen into place")
                    swapped = true
                }
                if (!swapped) throw IOException("the import of $gen was not put in place")
                done.add(gen)
            }
            progress(source.size, source.size)
            return done
        } catch (e: Throwable) {
            for ((_, dir) in targets) dir.deleteRecursively()
            throw e
        } finally {
            try { counting.close() } catch (e: IOException) { /* already failing, or done */ }
        }
    }

    private class CountingInputStream(private val inner: InputStream) : InputStream() {
        @Volatile var count = 0L
        override fun read(): Int = inner.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            inner.read(b, off, len).also { if (it > 0) count += it }
        override fun close() = inner.close()
    }

    /** How a size reads to a person: "1.2 GB", "37 MB". */
    fun sizeText(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1L shl 20 -> "${bytes shr 20} MB"
        else -> "${(bytes shr 10).coerceAtLeast(1)} KB"
    }
}
