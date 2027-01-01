package sh.pug.android.internal.identity

import org.json.JSONObject
import sh.pug.android.Storage
import sh.pug.android.internal.IdGenerator
import sh.pug.android.internal.isUuid
import sh.pug.android.internal.json.JsonWriter
import sh.pug.android.internal.logging.SafeLogger
import sh.pug.android.internal.storage.StorageKeys

/** The server mints ids with these prefixes itself: Identify refuses them, and ingest drops events carrying one. */
internal val RESERVED_ID_PREFIXES: List<String> = listOf("cookieless-", "crawler-")

internal fun reservedPrefixOf(id: String): String? = RESERVED_ID_PREFIXES.firstOrNull { id.startsWith(it) }

/** The server's limit on `external_id` and on the `distinct_id` of an event. */
internal const val MAX_ID_LENGTH: Int = 255

/** Counts code points, as the server does, not UTF-16 units. */
internal fun isIdTooLong(id: String): Boolean = id.codePointCount(0, id.length) > MAX_ID_LENGTH

internal const val ANONYMOUS_ID_PREFIX: String = "anon-"

/**
 * Who is tracking: the session, the anonymous id and the external id from `identify`. State lives in
 * memory and is written through to storage. Ids are minted on first use rather than on load, so a
 * client whose consent is denied never writes one.
 */
internal class Identity(
    private val storage: Storage,
    private val keys: StorageKeys,
    private val logger: SafeLogger,
    private val ids: IdGenerator,
    private val idleTimeoutMs: Long,
    private val maxDurationMs: Long,
) {
    private class Session(val id: String, val startTime: Long, val lastActivityTime: Long)

    private var session: Session? = null
    private var currentAnonymousId: String? = null

    var externalId: String? = null
        private set

    init {
        session = restoreSession()
        restoreProfile()
    }

    val anonymousId: String
        get() = currentAnonymousId ?: newAnonymousId().also {
            currentAnonymousId = it
            storeProfile()
        }

    val distinctId: String get() = externalId ?: anonymousId

    /** Whether [anonymousId] is still the current one, without minting one if there is none. */
    fun isCurrentAnonymousId(anonymousId: String): Boolean = currentAnonymousId == anonymousId

    /** The session for an event at [nowMillis]: the current one, or a new one if it idled out or ran too long. */
    fun sessionId(nowMillis: Long): String {
        val running = runningSession(nowMillis)
        val next =
            if (running == null) {
                Session(ids.nextId(), nowMillis, nowMillis)
            } else {
                Session(running.id, running.startTime, nowMillis)
            }
        storeSession(next)
        return next.id
    }

    /** The session that runs at [nowMillis], for a passive event: it begins none and keeps none going. */
    fun runningSessionId(nowMillis: Long): String? = runningSession(nowMillis)?.id

    fun rotateSession(nowMillis: Long) {
        storeSession(Session(ids.nextId(), nowMillis, nowMillis))
    }

    fun link(externalId: String) {
        this.externalId = externalId
        if (currentAnonymousId == null) currentAnonymousId = newAnonymousId()
        storeProfile()
        storage.putString(keys.externalId, externalId)
    }

    fun reset(nowMillis: Long) {
        externalId = null
        currentAnonymousId = newAnonymousId()
        storeProfile()
        storage.remove(keys.externalId)
        rotateSession(nowMillis)
    }

    /** Forgets everything, on the device too; the next event mints a new identity. */
    fun clear() {
        session = null
        currentAnonymousId = null
        externalId = null
        storage.remove(keys.session)
        storage.remove(keys.profile)
        storage.remove(keys.externalId)
    }

    private fun runningSession(nowMillis: Long): Session? = session?.takeIf {
        nowMillis - it.lastActivityTime <= idleTimeoutMs && nowMillis - it.startTime <= maxDurationMs
    }

    private fun newAnonymousId(): String = ANONYMOUS_ID_PREFIX + ids.nextId()

    private fun restoreSession(): Session? {
        val json = readJson(keys.session) ?: return null
        val id = json.opt("sessionId") as? String
        val startTime = json.opt("startTime") as? Number
        val lastActivityTime = json.opt("lastActivityTime") as? Number
        if (id == null || !id.isUuid() || startTime == null || lastActivityTime == null) {
            logger.warn("The stored session is incomplete; the next event starts a new one")
            return null
        }
        return Session(id, startTime.toLong(), lastActivityTime.toLong())
    }

    private fun restoreProfile() {
        val profile = readJson(keys.profile)
        var anonymousId = profile?.opt("anonymousId") as? String
        if (anonymousId != null && !anonymousId.startsWith(ANONYMOUS_ID_PREFIX)) {
            logger.warn("The stored anonymous id lacks the \"$ANONYMOUS_ID_PREFIX\" prefix; a new one will be used")
            anonymousId = null
        }
        var externalId = (profile?.opt("externalId") as? String) ?: storage.getString(keys.externalId)
        // Written by an identify the server accepted before it had these rules. As the distinct id it
        // gets every event dropped.
        val reserved = externalId?.let(::reservedPrefixOf)
        val problem =
            when {
                reserved != null -> "uses the reserved \"$reserved\" prefix"
                externalId != null && isIdTooLong(externalId) -> "is over $MAX_ID_LENGTH characters long"
                else -> null
            }
        if (problem != null) {
            logger.warn(
                "The stored external id $problem and was discarded; " +
                    "the user is anonymous until identify() is called again",
            )
            externalId = null
        }
        currentAnonymousId = anonymousId
        this.externalId = externalId?.takeIf { it.isNotEmpty() }
        if (problem != null) {
            storage.remove(keys.externalId)
            storeProfile()
        }
    }

    private fun readJson(key: String): JSONObject? {
        val raw = storage.getString(key) ?: return null
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            logger.warn("Stored identity state could not be read and was ignored", e)
            null
        }
    }

    private fun storeSession(session: Session) {
        this.session = session
        val json =
            JsonWriter()
                .beginObject()
                .name("sessionId")
                .value(session.id)
                .name("startTime")
                .value(session.startTime)
                .name("lastActivityTime")
                .value(session.lastActivityTime)
                .endObject()
        storage.putString(keys.session, json.toString())
    }

    private fun storeProfile() {
        val anonymousId = currentAnonymousId
        if (anonymousId == null) {
            storage.remove(keys.profile)
            return
        }
        val json = JsonWriter().beginObject().name("anonymousId").value(anonymousId)
        externalId?.let { json.name("externalId").value(it) }
        storage.putString(keys.profile, json.endObject().toString())
    }
}
