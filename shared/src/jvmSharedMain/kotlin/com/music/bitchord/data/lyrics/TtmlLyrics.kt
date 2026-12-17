package com.music.bitchord.data.lyrics

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * Apple Music's word-timed lyric format.
 *
 * A document is `<p>` per sung line, each holding one `<span>` per syllable
 * with its own `begin`/`end`:
 *
 * ```xml
 * <p begin="27.395" end="28.960" ttm:agent="v1">
 *   <span begin="27.395" end="27.549">I</span>
 *   <span begin="27.549" end="27.740">been</span>
 * </p>
 * ```
 *
 * Syllables of one word are written as adjacent spans with no whitespace
 * between them ("e" + "nough"), so whitespace — not the span boundary — is
 * what separates words. That is the whole trick to reading this format.
 *
 * Parsed with DOM rather than a pull parser so this stays plain JVM code and
 * can be unit tested off-device.
 */
object TtmlLyrics {

    /**
     * Roles that are not this line at all: translations and romanisations are
     * alternate renderings of the same words and would double the line up.
     */
    private val SKIPPED_ROLES = setOf("x-translation", "x-roman")

    /**
     * The answering vocal. It is this line, sung by a second voice over the
     * lead and often past the *next* line's stamp, so it is collected apart
     * and carried as [LyricLine.background] — run into the lead's own words it
     * dragged the sweep along and the tail of the line was skipped.
     */
    private const val BACKGROUND_ROLE = "x-bg"

    fun parse(ttml: String): List<LyricLine> = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            // The document declares four namespaces and we address attributes
            // by their qualified names (ttm:agent), so leave prefixes intact.
            isNamespaceAware = false
            // Lyrics arrive from a third-party host; refuse to resolve
            // anything the document asks us to go and fetch.
            //
            // Every one of these is optional, and asking a parser for a feature
            // it does not have is an exception rather than a no — Android's
            // Expat-backed factory rejects the Apache name outright, which
            // aborted the whole parse and left every Apple source on the device
            // returning nothing at all. So each is attempted on its own, and
            // the hardening is whatever the parser in hand will agree to.
            harden("http://apache.org/xml/features/disallow-doctype-decl")
            harden("http://xml.org/sax/features/external-general-entities", false)
            harden("http://xml.org/sax/features/external-parameter-entities", false)
            harden(XMLConstants.FEATURE_SECURE_PROCESSING)
            runCatching { isExpandEntityReferences = false }
        }
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(ttml)))
        val styles = styleDefinitions(document)
        val paragraphs = document.getElementsByTagName("p")

        // The line and the voice that sang it, kept together: which side of the
        // panel a line belongs on can only be worked out once they all are.
        val sung = ArrayList<Pair<LyricLine, String?>>(paragraphs.length)
        for (i in 0 until paragraphs.length) {
            val paragraph = paragraphs.item(i) as? Element ?: continue
            val line = lineFrom(paragraph, styles) ?: continue
            sung += line to paragraph.qualified("ttm:agent").takeIf { it.isNotEmpty() }
        }
        sung.sortBy { it.first.timeMs }

        val sides = lineAlignments(sung.map { it.second }, agentTypes(document))
        sung.mapIndexed { index, (line, _) -> line.copy(alignment = sides[index]) }
            .withInstrumentalGaps()
    }.getOrDefault(emptyList())

    /** One optional parser feature, set if this parser has it. */
    private fun DocumentBuilderFactory.harden(feature: String, value: Boolean = true) {
        runCatching { setFeature(feature, value) }
    }

    /**
     * The `<ttm:agent>` declarations in the head, as id to type — `person`,
     * `group`, `other`. A document that names its voices without describing
     * them is common enough that [lineAlignments] guesses rather than gives up.
     */
    private fun agentTypes(document: org.w3c.dom.Document): Map<String, String> {
        val agents = document.getElementsByTagName("ttm:agent")
            .takeIf { it.length > 0 }
            ?: document.getElementsByTagName("agent")
        val types = HashMap<String, String>(agents.length)
        for (i in 0 until agents.length) {
            val agent = agents.item(i) as? Element ?: continue
            val id = agent.qualified("xml:id")
            val type = agent.getAttribute("type")
            if (id.isNotEmpty() && type.isNotEmpty()) types[id] = type
        }
        return types
    }

    /**
     * An attribute named with a prefix, read the same way on both DOM
     * implementations this runs on.
     *
     * The parser above is deliberately not namespace-aware, and the two
     * implementations disagree about what that makes an attribute called. The
     * JVM's keeps `ttm:agent` whole, so [Element.getAttribute] finds it.
     * Android's, built on Expat, files it under its local name — so the same
     * call returns `""` on a phone.
     *
     * That difference is invisible from a unit test, which runs on the JVM: the
     * duet layout passed every test and shipped with every line drawn down the
     * left, because on the device no paragraph appeared to name a voice at all.
     * The same applies to `ttm:role`, which is how the answering vocal is told
     * apart from the lead, and to `xml:id`.
     *
     * So: ask for the whole name, and if nothing comes back, look through the
     * attributes for one that ends in it.
     */
    private fun Element.qualified(name: String): String {
        getAttribute(name).takeIf { it.isNotEmpty() }?.let { return it }
        val local = name.substringAfter(':')
        val found = attributes ?: return ""
        for (i in 0 until found.length) {
            val attribute = found.item(i) ?: continue
            if (attribute.nodeName == name ||
                attribute.nodeName == local ||
                attribute.localName == local
            ) {
                return attribute.nodeValue.orEmpty()
            }
        }
        return ""
    }

    /**
     * A `<style>` definition from the head's `<styling>`: its colour (already
     * flattened to one ARGB — a `muse:gradient` definition keeps only its
     * first colour, as lines here carry a single colour) and the definition
     * it in turn references, if any.
     */
    private data class StyleDefinition(val colorArgb: Long?, val ref: String?)

    /**
     * The head's `<style xml:id=".." tts:color=".."/>` definitions, by id.
     * Colours may live here instead of on the spans themselves, with each
     * span or paragraph pointing at one via `style="id"` — the shape the
     * TTML colouring tool's style mode writes.
     */
    private fun styleDefinitions(document: org.w3c.dom.Document): Map<String, StyleDefinition> {
        val elements = document.getElementsByTagName("style")
        if (elements.length == 0) return emptyMap()
        val definitions = HashMap<String, StyleDefinition>(elements.length)
        for (i in 0 until elements.length) {
            val element = elements.item(i) as? Element ?: continue
            val id = element.qualified("xml:id")
            if (id.isEmpty()) continue
            definitions[id] = StyleDefinition(
                colorArgb = color(element.qualified("tts:color"))
                    ?: gradientFirstColor(element.qualified("muse:gradient")),
                ref = element.getAttribute("style").takeIf { it.isNotEmpty() },
            )
        }
        return definitions
    }

    /**
     * The colour a `style="id1 id2"` reference resolves to, following a
     * definition's own reference chain until one names a colour. Later ids
     * win over earlier ones, as in the LRCHub2 player; unknown ids and
     * reference cycles resolve to nothing rather than failing the parse.
     */
    private fun styleColor(ref: String, styles: Map<String, StyleDefinition>): Long? {
        var found: Long? = null
        for (id in ref.split(WHITESPACE)) {
            var currentId: String? = id
            val seen = HashSet<String>()
            while (currentId != null && seen.add(currentId)) {
                val definition = styles[currentId] ?: break
                if (definition.colorArgb != null) {
                    found = definition.colorArgb
                    break
                }
                currentId = definition.ref?.split(WHITESPACE)?.firstOrNull { it.isNotEmpty() }
            }
        }
        return found
    }

    /**
     * An element's own colour: a direct `tts:color` wins, then a direct
     * `muse:gradient` (first colour only), then its `style="id"` reference.
     * Inheritance from ancestors is the caller's fallback.
     */
    private fun ownColor(element: Element, styles: Map<String, StyleDefinition>): Long? =
        color(element.qualified("tts:color"))
            ?: gradientFirstColor(element.qualified("muse:gradient"))
            ?: element.getAttribute("style").takeIf { it.isNotEmpty() }
                ?.let { styleColor(it, styles) }

    /** `muse:gradient="#A,#B,angle"` flattened to its first colour. */
    private fun gradientFirstColor(value: String): Long? =
        value.takeIf { it.isNotEmpty() }?.let { color(it.substringBefore(',')) }

    private fun lineFrom(paragraph: Element, styles: Map<String, StyleDefinition>): LyricLine? {
        val pieces = mutableListOf<Piece>()
        val backingPieces = mutableListOf<Piece>()
        val paragraphColor = ownColor(paragraph, styles)
        collect(paragraph, pieces, backingPieces, paragraphColor, styles)
        val words = mergeIntoWords(pieces)
        val backing = mergeIntoWords(backingPieces).takeIf { it.isNotEmpty() }?.let {
            LyricLine(
                timeMs = it.first().startMs,
                text = it.joinToString(" ") { word -> word.text },
                words = it,
            )
        }

        if (words.isEmpty()) {
            // Line-synced TTML: a <p> with a stamp and bare text, no spans.
            // textContent is the whole paragraph, backing vocal included, so
            // there is nothing here to hang underneath — the bracket in the
            // text is all the separation the document gave.
            val text = paragraph.textContent?.trim().orEmpty()
            val begin = time(paragraph.getAttribute("begin")) ?: return null
            if (text.isEmpty()) return null
            // The paragraph's own end is the only thing that says when the
            // singing stops, so carry it — a break can't be found without it.
            val end = time(paragraph.getAttribute("end"))?.takeIf { it > begin }
            return LyricLine(timeMs = begin, text = text, sungUntilMs = end, colorArgb = paragraphColor)
        }

        // Prefer the paragraph's own stamp: Apple sets it a hair before the
        // first syllable on lines that open with a soft consonant, and that
        // lead-in is when the line should appear.
        val begin = time(paragraph.getAttribute("begin")) ?: words.first().startMs
        return LyricLine(
            timeMs = minOf(begin, words.first().startMs),
            text = words.joinToString(" ") { it.text },
            words = words,
            background = backing,
            colorArgb = paragraphColor,
        )
    }

    /**
     * Flattens a paragraph into timed spans and the whitespace between them.
     * Nested spans (Apple wraps background vocals, and occasionally whole
     * phrases, in an outer timed span) recurse to their leaves, so only the
     * innermost timings — the ones actually per-syllable — survive.
     *
     * Spans marked [BACKGROUND_ROLE] and everything under them go to
     * [backing] instead of [out], which is what keeps the two voices apart.
     */
    private fun collect(
        node: Node,
        out: MutableList<Piece>,
        backing: MutableList<Piece>,
        inheritedColor: Long? = null,
        styles: Map<String, StyleDefinition> = emptyMap(),
    ) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            when (val child = children.item(i)) {
                is Element -> {
                    val role = child.qualified("ttm:role")
                    if (role in SKIPPED_ROLES) continue
                    // Inside a backing span every leaf is backing, so the sink
                    // switches for the whole of that subtree — whether the
                    // span holds its own syllables or is a single timed leaf.
                    val sink = if (role == BACKGROUND_ROLE) backing else out
                    // Colour inherits: a colour on an outer span (or the
                    // paragraph) covers everything under it that does not
                    // name its own, directly or by style reference.
                    val childColor = ownColor(child, styles) ?: inheritedColor
                    val begin = time(child.getAttribute("begin"))
                    val end = time(child.getAttribute("end"))
                    if (begin != null && end != null && !hasTimedChild(child)) {
                        sink += Piece.Timed(child.textContent.orEmpty(), begin, end, childColor)
                    } else {
                        collect(child, sink, backing, childColor, styles)
                    }
                }
                else -> if (child.nodeType == Node.TEXT_NODE) {
                    val text = child.textContent.orEmpty()
                    if (text.isNotEmpty()) out += Piece.Text(text)
                }
            }
        }
    }

    private fun hasTimedChild(element: Element): Boolean {
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.getAttribute("begin").isNotEmpty() || hasTimedChild(child)) return true
        }
        return false
    }

    /**
     * Glues syllables back into words. A word ends at the first whitespace
     * after it — whether that whitespace is a text node between two spans or
     * part of a span's own text — and its span runs from the first syllable's
     * start to the last one's end. Each span's own timing is kept on the word
     * as a [LyricSyllable], which is what the sweep follows.
     */
    private fun mergeIntoWords(pieces: List<Piece>): List<LyricWord> {
        val words = mutableListOf<LyricWord>()
        val current = StringBuilder()
        val syllables = mutableListOf<LyricSyllable>()
        var start = 0L
        var end = 0L
        var wordColor: Long? = null
        // Untimed text is punctuation hanging off a span, or a line that was
        // never word-timed at all. Either way it can't carry a word of its
        // own — a word needs a span to get its timing from.
        var timed = false

        fun flush() {
            val text = current.toString().trim()
            current.setLength(0)
            if (text.isNotEmpty() && timed) {
                words += LyricWord(
                    start, end, text,
                    LyricSyllable.normalized(syllables, text.length),
                    colorArgb = wordColor,
                )
            }
            syllables.clear()
            timed = false
            wordColor = null
        }

        pieces.forEach { piece ->
            when (piece) {
                is Piece.Text -> when {
                    piece.text.isBlank() -> flush()
                    // Trailing punctuation belongs to the word it follows;
                    // anything before the first span has no timing to join.
                    timed -> current.append(piece.text)
                    else -> Unit
                }
                is Piece.Timed -> {
                    if (piece.text.isBlank()) return@forEach
                    // Leading whitespace closes off whatever came before it.
                    if (piece.text.first().isWhitespace()) flush()
                    if (current.isEmpty()) start = piece.start
                    if (wordColor == null) wordColor = piece.colorArgb
                    val from = current.length
                    current.append(piece.text.trim())
                    syllables += LyricSyllable(
                        piece.start, piece.end, from, current.length,
                        colorArgb = piece.colorArgb,
                    )
                    end = piece.end
                    timed = true
                    if (piece.text.last().isWhitespace()) flush()
                }
            }
        }
        flush()
        return words
    }

    /**
     * TTML clock values: `27.395`, `1:05.20`, `1:02:03.4`, or a plain number
     * with a `s`/`ms` unit. Returned in milliseconds.
     */
    fun time(value: String?): Long? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.endsWith("ms")) return raw.dropLast(2).toDoubleOrNull()?.toLong()
        val stripped = raw.removeSuffix("s")
        val parts = stripped.split(':')
        val seconds = when (parts.size) {
            1 -> parts[0].toDoubleOrNull()
            2 -> parts[0].toDoubleOrNull()?.let { m -> parts[1].toDoubleOrNull()?.let { m * 60 + it } }
            3 -> parts[0].toDoubleOrNull()?.let { h ->
                parts[1].toDoubleOrNull()?.let { m ->
                    parts[2].toDoubleOrNull()?.let { h * 3600 + m * 60 + it }
                }
            }
            else -> null
        } ?: return null
        return (seconds * 1000).toLong()
    }

    /**
     * A `tts:color` value as ARGB: `#RGB`, `#RGBA`, `#RRGGBB`, `#RRGGBBAA`,
     * `rgb()`/`rgba()`, or one of the basic colour names. Anything else is
     * no colour at all rather than a guess.
     */
    fun color(value: String?): Long? {
        val raw = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        NAMED_COLORS[raw]?.let { return it }
        if (raw.startsWith("#")) {
            val hex = raw.drop(1)
            if (hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            fun pair(at: Int) = hex.substring(at, at + 2).toLong(16)
            fun single(at: Int) = hex[at].digitToInt(16).let { (it * 16 + it).toLong() }
            return when (hex.length) {
                3 -> 0xFF000000L or (single(0) shl 16) or (single(1) shl 8) or single(2)
                4 -> (single(3) shl 24) or (single(0) shl 16) or (single(1) shl 8) or single(2)
                6 -> 0xFF000000L or hex.toLong(16)
                8 -> (pair(6) shl 24) or (pair(0) shl 16) or (pair(2) shl 8) or pair(4)
                else -> null
            }
        }
        val rgb = RGB.matchEntire(raw) ?: return null
        val r = rgb.groupValues[1].toLongOrNull()?.coerceIn(0, 255) ?: return null
        val g = rgb.groupValues[2].toLongOrNull()?.coerceIn(0, 255) ?: return null
        val b = rgb.groupValues[3].toLongOrNull()?.coerceIn(0, 255) ?: return null
        val a = rgb.groupValues[4].toDoubleOrNull()
            ?.let { (it.coerceIn(0.0, 1.0) * 255).toLong() } ?: 255L
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private val WHITESPACE = Regex("\\s+")

    private val RGB = Regex(
        """rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*([0-9.]+)\s*)?\)""",
    )

    private val NAMED_COLORS = mapOf(
        "black" to 0xFF000000L, "white" to 0xFFFFFFFFL, "red" to 0xFFFF0000L,
        "green" to 0xFF008000L, "blue" to 0xFF0000FFL, "yellow" to 0xFFFFFF00L,
        "cyan" to 0xFF00FFFFL, "magenta" to 0xFFFF00FFL, "orange" to 0xFFFFA500L,
        "pink" to 0xFFFFC0CBL, "purple" to 0xFF800080L, "gray" to 0xFF808080L,
        "grey" to 0xFF808080L, "lime" to 0xFF00FF00L, "teal" to 0xFF008080L,
        "navy" to 0xFF000080L, "maroon" to 0xFF800000L, "olive" to 0xFF808000L,
        "aqua" to 0xFF00FFFFL, "fuchsia" to 0xFFFF00FFL, "silver" to 0xFFC0C0C0L,
    )

    private sealed interface Piece {
        data class Text(val text: String) : Piece
        data class Timed(
            val text: String,
            val start: Long,
            val end: Long,
            val colorArgb: Long? = null,
        ) : Piece
    }
}
