package com.ssbmedia.twogether.reminders

import android.util.Log
import com.ssbmedia.twogether.ServiceLocator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encryption for the internet route. The key is NOT derived from the 6-digit pairing code, which is small
 * enough to brute-force. Each phone makes 32 random bytes and they swap them over Bluetooth during a normal
 * authenticated sync, so internet delivery starts working after the two phones have synced once in person.
 * The relay only ever sees a random-looking topic name, ciphertext, timing, and IP addresses.
 */
class ReminderCrypto private constructor(val topic: String, private val key: SecretKeySpec) {
    fun seal(plain: ByteArray): String {
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        c.updateAAD(topic.toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(iv + c.doFinal(plain))
    }

    /** Null for anything not sealed by one of these two phones. */
    fun open(sealed: String): ByteArray? = try {
        val bytes = Base64.getUrlDecoder().decode(sealed)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_BYTES))
        c.updateAAD(topic.toByteArray())
        c.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val IV_BYTES = 12

        /** Same result on both phones, whichever order the two keys are given in. Null until both are known. */
        fun from(keyA: String, keyB: String): ReminderCrypto? {
            if (keyA.isBlank() || keyB.isBlank()) return null
            val root = MessageDigest.getInstance("SHA-256")
                .digest(("twogether-link-v1:" + listOf(keyA, keyB).sorted().joinToString(":")).toByteArray())
            fun derive(label: String): ByteArray =
                Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(root, "HmacSHA256")) }.doFinal(label.toByteArray())
            val topic = "t" + derive("topic").take(20).joinToString("") { "%02x".format(it) }
            return ReminderCrypto(topic, SecretKeySpec(derive("encrypt"), "AES"))
        }
    }
}

/** Fits the reminder list into relay messages. */
object ReminderPacking {
    /** ntfy turns anything over 4096 bytes into a file attachment, which the other phone wouldn't read. */
    const val MAX_MESSAGE = 4_000

    fun pack(s: ReminderState, from: String, crypto: ReminderCrypto): List<String> = pack(s, s.items, from, crypto)

    /** Reminders merge one by one, so any split of the list works: halve it until each part fits. */
    private fun pack(s: ReminderState, items: List<Reminder>, from: String, crypto: ReminderCrypto): List<String> {
        val body = JSONObject().put("from", from).put("reminders", ReminderSync.toWire(s, includeLinkKey = false, items = items))
        val sealed = crypto.seal(gzip(body.toString()))
        if (sealed.length <= MAX_MESSAGE || items.size <= 1) return listOf(sealed)
        val half = items.size / 2
        return pack(s, items.take(half), from, crypto) + pack(s, items.drop(half), from, crypto)
    }

    /** Null for anything unreadable. */
    fun unpack(message: String, crypto: ReminderCrypto): JSONObject? {
        val packed = crypto.open(message) ?: return null
        return try {
            JSONObject(GZIPInputStream(packed.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    private fun gzip(text: String): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) } }.toByteArray()
}

/**
 * Optional internet route for reminders and nudges, so they arrive while the couple is apart. Off by
 * default; see ReminderState.internetEnabled. Runs inside ProximityForegroundService.
 *
 * Uses ntfy.sh, a free publish/subscribe relay: no account, no key in the app, and it holds a connection
 * open so messages arrive in seconds. (GitHub can't do this: it offers phones no push, only polling, and
 * writing to a repo would need an access token on every phone.) Each publish is this phone's full reminder
 * list (split over several messages if it's long), so a lost or repeated one is harmless. The relay keeps messages 12 hours; state is re-sent every
 * [REFRESH_MILLIS] so there is always one waiting for a phone that was offline.
 */
class ReminderLink(private val context: android.content.Context) {
    private val store get() = ServiceLocator.reminderStore

    private data class Config(val enabled: Boolean, val keyA: String, val keyB: String)

    suspend fun run() {
        var active: ReminderCrypto? = null
        combine(store.state, ServiceLocator.pairingStore.info.map { it.pairSecretHash }.distinctUntilChanged()) { s, hash ->
            // Settles the store onto the current pairing before any of its keys are used.
            val current = store.ensurePairing(hash)
            if (current.pairTag != s.pairTag || hash.isNullOrBlank()) Config(false, "", "")
            else Config(s.internetEnabled, s.myLinkKey, s.partnerLinkKey)
        }.distinctUntilChanged().collectLatest { config ->
            val crypto = ReminderCrypto.from(config.keyA, config.keyB)
            if (config.enabled && crypto != null) {
                active = crypto
                coroutineScope {
                    launch { subscribeLoop(crypto) }
                    launch { publishLoop(crypto) }
                }
            } else {
                // Just switched off: tell the partner, so their app stops promising instant delivery.
                val last = active
                active = null
                if (last != null && last.topic == crypto?.topic) withTimeoutOrNull(15_000L) { publish(last) }
            }
        }
    }

    private suspend fun publishLoop(crypto: ReminderCrypto) = coroutineScope {
        launch {
            while (isActive) {
                delay(30 * 60_000L)
                if (System.currentTimeMillis() - store.current().publishedAt > REFRESH_MILLIS) publish(crypto)
            }
        }
        store.state.map { digest(it, crypto) }.distinctUntilChanged().collectLatest { digest ->
            val s = store.current()
            if (digest == s.publishedDigest && System.currentTimeMillis() - s.publishedAt < REFRESH_MILLIS) return@collectLatest
            delay(1_000L) // Lets a burst of taps settle into one message.
            var wait = 5_000L
            while (!publish(crypto)) {
                delay(wait)
                wait = (wait * 2).coerceAtMost(MAX_BACKOFF_MILLIS)
            }
        }
    }

    private suspend fun publish(crypto: ReminderCrypto): Boolean = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val s = store.current()
            val startedAt = System.currentTimeMillis()
            val from = ServiceLocator.settingsStore.getOrCreateLocalDeviceId()
            var ok = true
            for (message in ReminderPacking.pack(s, from, crypto)) {
                conn = open("$RELAY/${crypto.topic}").apply {
                    requestMethod = "POST"
                    doOutput = true
                    readTimeout = 15_000
                    setRequestProperty("Firebase", "no") // Neither phone subscribes that way; keep it off Google.
                }
                conn.outputStream.use { it.write(message.toByteArray()) }
                val code = conn.responseCode
                conn.disconnect()
                if (code !in 200..299) {
                    Log.w(TAG, "Relay refused a message: HTTP $code")
                    ok = false
                    break
                }
            }
            if (ok) store.update { it.copy(publishedDigest = digest(s, crypto), publishedAt = startedAt) }
            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Couldn't reach the relay, will retry: ${e.javaClass.simpleName}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun subscribeLoop(crypto: ReminderCrypto) {
        var wait = MIN_BACKOFF_MILLIS
        while (true) {
            val connected = subscribeOnce(crypto)
            wait = if (connected) MIN_BACKOFF_MILLIS else (wait * 2).coerceAtMost(MAX_BACKOFF_MILLIS)
            delay(wait)
        }
    }

    /** Holds one streaming connection until it drops. Returns true if it was ever established. */
    private suspend fun subscribeOnce(crypto: ReminderCrypto): Boolean = withContext(Dispatchers.IO) {
        var connected = false
        val since = store.current().lastMessageId.ifBlank { "all" }
        val conn = open("$RELAY/${crypto.topic}/json?since=$since")
        // readLine() can't be cancelled, so cancellation closes the socket underneath it instead.
        val closer = launch { try { awaitCancellation() } finally { conn.disconnect() } }
        try {
            conn.readTimeout = 120_000 // The relay sends a keepalive about every 45 s; silence means it's dead.
            if (conn.responseCode != 200) {
                Log.w(TAG, "Relay refused the subscription: HTTP ${conn.responseCode}")
                return@withContext false
            }
            conn.inputStream.bufferedReader().use { reader ->
                while (isActive) {
                    val line = reader.readLine() ?: break
                    connected = true
                    handleLine(line, crypto)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Relay connection ended: ${e.javaClass.simpleName}")
        } finally {
            closer.cancel()
        }
        connected
    }

    private suspend fun handleLine(line: String, crypto: ReminderCrypto) {
        try {
            val event = JSONObject(line)
            if (event.optString("event") != "message") return
            val body = ReminderPacking.unpack(event.optString("message"), crypto)
            if (body != null && body.optString("from") != ServiceLocator.settingsStore.getOrCreateLocalDeviceId()) {
                body.optJSONObject("reminders")?.let { ReminderInbox.apply(context, it, clockOffset = 0L) }
            }
            val id = event.optString("id")
            if (id.matches(MESSAGE_ID)) store.update { it.copy(lastMessageId = id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring an unreadable relay message", e)
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "android") // The default one names the phone model.
    }

    private fun digest(s: ReminderState, crypto: ReminderCrypto): String =
        com.ssbmedia.twogether.util.Hashing.sha256Hex(crypto.topic + ReminderSync.toWire(s, includeLinkKey = false).toString())

    private companion object {
        const val TAG = "ReminderLink"
        const val RELAY = "https://ntfy.sh"
        const val MIN_BACKOFF_MILLIS = 3_000L
        const val MAX_BACKOFF_MILLIS = 60_000L
        const val REFRESH_MILLIS = 10 * 60 * 60_000L
        val MESSAGE_ID = Regex("[A-Za-z0-9]{1,32}")
    }
}
