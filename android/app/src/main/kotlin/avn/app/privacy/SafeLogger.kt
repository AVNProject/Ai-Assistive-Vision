package avn.app.privacy

import avn.app.vision.CocoLabels
import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * WS28-02 (AVN-271): the no-content policy for every log line. A log field may carry an id, a
 * label, a count, a flag, an enum or a short code-like token -- never text a person wrote, said,
 * saw or received (android/CLAUDE.md rule 7; architecture.md "Privacy").
 *
 * Four layers:
 * 1. **Field names.** A name must look like code (`frame_ts`); anything else, such as a phone number
 *    used as a map key, is `[redacted]` together with its value.
 * 2. **Key deny-list.** A field named like content (`text`, `transcript`, `body`, ...) is always
 *    `[redacted]`, whatever its value.
 * 3. **Number allow-list.** A number passes only in a field that is declared to hold one
 *    ([NUMERIC_FIELDS], [TIMESTAMP_FIELDS], or a duration: `ms` and `*_ms`) and only up to the size
 *    that kind needs. So a phone number, a PIN or a coordinate under a generic key is `[redacted]`.
 *    **New numeric log field: add its name to [NUMERIC_FIELDS].** Text that is only a number
 *    follows the same rule.
 * 4. **Value filter.** Booleans, null and enums pass. A string passes only if it is a
 *    single token (no whitespace, at most [MAX_TOKEN_CHARS] characters from a code-like set) or a
 *    known multi-word detector label ("traffic light"). So sentences, OCR lines and transcripts
 *    always become `[redacted]`. A single token is still redacted when it looks like personal
 *    data or a secret: an e-mail address, a phone number (7+ digits, with or without `-`, `.`,
 *    `+`, `(`, `)` separators; ISO dates and versions still pass), or a long mixed
 *    letter-and-digit string (API keys, tokens). The ids this app builds itself are longer than
 *    that, so their exact shapes pass in the id fields ([ID_FIELDS]).
 *
 * **What it does not guarantee:** a single plain word still passes -- a name ("Ahmed"), one OCR
 * word ("PHARMACY") or a long letters-only key. The value filter cannot tell such a word from a
 * label or a reason code; only the key deny-list and callers that never pass content prevent it.
 * `SafeLoggerTest.singleWordsAreAKnownLimit` documents this; a per-key allow-list is the
 * planned follow-up.
 *
 * Pure Kotlin, no Android, so it is tested on the JVM.
 */
object SafeLogger {
    const val REDACTED = "[redacted]"
    const val MAX_TOKEN_CHARS = 64
    private val HIDDEN = JsonPrimitive(REDACTED)

    val CONTENT_KEYS = setOf(
        "text", "transcript", "image", "screenshot", "embedding", "question", "answer",
        "body", "message", "sender", "title", "summary", "description", "content", "utterance_text",
        "caption", "contact", "phone", "email", "address", "name", "api_key", "apikey",
        "password", "token", "secret"
    )

    /** Counts, sizes, scores and small codes. Six digits or more is not one of these. */
    val NUMERIC_FIELDS = setOf(
        "accuracy_m", "attempt", "blocks", "chars", "code", "confidence", "contacts", "count",
        "detections", "dropped", "error", "events", "input", "kept", "left", "modules", "partials",
        "score", "spoken_chars", "steps", "track", "tracks", "turns", "type", "types"
    )

    /** Milliseconds since 1970, or since boot. */
    val TIMESTAMP_FIELDS = setOf("frame_ts")

    /** `utterance` is the id of the event or answer that is spoken. */
    val ID_FIELDS = setOf("id", "request_id", "utterance")

    private const val MAX_COUNT = 100_000.0

    /** About eleven days. An Egyptian mobile number is larger. */
    private const val MAX_DURATION_MS = 1_000_000_000.0

    /** The years 2017 to 2096. Egyptian phone numbers have fewer digits, national ids have more. */
    private val EPOCH_MS = 1.5e12..4.0e12

    private val FIELD_NAME = Regex("^[a-z][a-z0-9_]{0,39}$")
    private val NUMBER = Regex("^[+-]?\\d+(\\.\\d+)?$")

    /**
     * `evt_<track>_<epoch ms>` from TrackEventBuilder, `cand_<epoch ms>` from the engine and
     * `req_<16 hex>` from BackendClient.
     */
    private val APP_ID = Regex("^(evt_\\d{1,6}_\\d{13}|cand_\\d{13}|req_[0-9a-f]{16})$")

    /** What [avn.app.core.logging.JsonLinesLogger.newTraceId] builds; it can be all digits. */
    private val TRACE_ID = Regex("^[0-9a-f]{8}$")

    /** Multi-word labels the detector can emit; every other multi-word string is treated as text. */
    private val KNOWN_LABELS: Set<String> = CocoLabels.names.map { it.lowercase() }.toSet()

    private val TOKEN = Regex("^[A-Za-z0-9_.:/#+-]{1,$MAX_TOKEN_CHARS}$")
    private val EMAIL = Regex("[^\\s@]+@[^\\s@]+")
    private val PHONE_LIKE = Regex("\\d{6,}")

    /** Only digits and phone separators: "0100-123-4567", "+20-100-123-4567", "010.0123.4567". */
    private val PHONE_SHAPED = Regex("^[\\d().+-]+$")
    private val ISO_DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private const val PHONE_MIN_DIGITS = 7
    private const val SECRET_MIN_CHARS = 20

    /** What may be written for a whole set of fields, names included. */
    fun sanitizeFields(fields: Map<*, *>): Map<String, JsonElement> = fields.entries.associate { (key, value) ->
        val name = key.toString()
        if (isFieldName(name)) name to sanitize(name, value) else REDACTED to HIDDEN
    }

    /** What may be written for [key] = [value]. */
    fun sanitize(key: String, value: Any?): JsonElement = when {
        key.lowercase() in CONTENT_KEYS -> HIDDEN
        value == null -> JsonNull
        value is Number -> if (isDeclaredNumber(key, value.toDouble())) JsonPrimitive(value) else HIDDEN
        value is Boolean -> JsonPrimitive(value)
        value is Enum<*> -> JsonPrimitive(value.name)
        // Collections keep their shape; every element and map key is checked the same way.
        value is Iterable<*> -> JsonArray(value.map { sanitize(key, it) })
        value is Map<*, *> -> JsonObject(sanitizeFields(value))
        else -> JsonPrimitive(sanitizeText(key, value.toString().trim()))
    }

    fun sanitizeTraceId(raw: String): String = if (TRACE_ID.matches(raw)) raw else sanitizeString(raw)

    fun sanitizeString(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return value
        if (value.lowercase() in KNOWN_LABELS) return value
        if (!TOKEN.matches(value)) return REDACTED
        if (EMAIL.containsMatchIn(value) || PHONE_LIKE.containsMatchIn(value) || looksLikePhone(value)) return REDACTED
        if (looksLikeSecret(value)) return REDACTED
        return value
    }

    /** True when nothing in [value] (including list elements and map keys/values) would be redacted. */
    fun isSafe(key: String, value: Any?): Boolean = !containsRedaction(sanitize(key, value))

    private fun containsRedaction(element: JsonElement): Boolean = when (element) {
        is JsonPrimitive -> element.isString && element.content == REDACTED
        is JsonArray -> element.any(::containsRedaction)
        is JsonObject -> element.keys.any { it == REDACTED } || element.values.any(::containsRedaction)
        else -> false
    }

    private fun sanitizeText(key: String, value: String): String = when {
        key in ID_FIELDS && APP_ID.matches(value) -> value
        NUMBER.matches(value) -> if (isDeclaredNumber(key, value.toDouble())) value else REDACTED
        else -> sanitizeString(value)
    }

    private fun isFieldName(name: String): Boolean = FIELD_NAME.matches(name) && sanitizeString(name) == name

    /** NaN and infinity are in no range, so they are redacted too: JSON cannot hold them. */
    private fun isDeclaredNumber(key: String, value: Double): Boolean {
        val size = abs(value)
        return when {
            key in NUMERIC_FIELDS -> size < MAX_COUNT
            key == "ms" || key.endsWith("_ms") -> size < MAX_DURATION_MS
            key in TIMESTAMP_FIELDS -> size < MAX_DURATION_MS || size in EPOCH_MS
            else -> false
        }
    }

    private fun looksLikePhone(value: String): Boolean =
        PHONE_SHAPED.matches(value) && !ISO_DATE.matches(value) && value.count { it.isDigit() } >= PHONE_MIN_DIGITS

    private fun looksLikeSecret(value: String): Boolean {
        val core = value.filter { it.isLetterOrDigit() }
        return core.length >= SECRET_MIN_CHARS && core.any { it.isDigit() } && core.any { it.isLetter() }
    }
}
