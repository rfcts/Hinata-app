package com.hinata.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object HinataFishTts {
    private const val PREFS = "hinata"
    private const val KEY_VOICE_ID = "fish_voice_id"
    private const val KEY_ENDPOINT = "fish_tts_endpoint"
    private const val KEY_GREETING = "fish_greeting"
    private const val KEY_ENCRYPTED_API_KEY = "fish_api_key_encrypted"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEYSTORE_ALIAS = "hinata_fish_tts_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_LENGTH_BITS = 128

    const val DEFAULT_ENDPOINT = "https://api.fish.audio/v1/tts"
    const val DEFAULT_VOICE_ID = "85759ebb9f0141a3a64960b950d1b276"

    @Volatile private var player: MediaPlayer? = null
    @Volatile var onEvent: ((status: String, detail: String) -> Unit)? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun configure(context: Context, apiKey: String, voiceId: String, endpoint: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_VOICE_ID, voiceId.trim().ifBlank { DEFAULT_VOICE_ID })
            .putString(KEY_ENDPOINT, endpoint.trim().ifBlank { DEFAULT_ENDPOINT })
            .apply()
        if (apiKey.isNotBlank()) {
            val encrypted = encryptApiKey(apiKey.trim())
            if (encrypted != null) {
                prefs.edit().putString(KEY_ENCRYPTED_API_KEY, encrypted).apply()
            } else {
                emit("error", "Failed to encrypt Fish API key in Android Keystore")
            }
        }
    }

    fun getConfigJson(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject()
            .put("configured", hasApiKey(context))
            .put("voiceId", prefs.getString(KEY_VOICE_ID, DEFAULT_VOICE_ID) ?: DEFAULT_VOICE_ID)
            .put("endpoint", prefs.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT) ?: DEFAULT_ENDPOINT)
            .put("greeting", prefs.getString(KEY_GREETING, "") ?: "")
            .toString()
    }

    fun hasApiKey(context: Context): Boolean =
        !getApiKey(context).isNullOrBlank()

    fun clearApiKey(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ENCRYPTED_API_KEY).apply()
    }

    fun setGreeting(context: Context, greeting: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GREETING, greeting.trim()).apply()
    }

    fun speakGreeting(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val greeting = prefs.getString(KEY_GREETING, "") ?: ""
        if (greeting.isNotBlank()) speak(context, greeting)
    }

    fun speak(context: Context, text: String) {
        if (text.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val apiKey = getApiKey(context).orEmpty()
        val voiceId = prefs.getString(KEY_VOICE_ID, DEFAULT_VOICE_ID) ?: DEFAULT_VOICE_ID
        val endpoint = prefs.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT) ?: DEFAULT_ENDPOINT
        if (apiKey.isBlank()) {
            emit("error", "Fish TTS API key is not configured")
            return
        }

        val appContext = context.applicationContext
        executor.execute {
            var connection: HttpURLConnection? = null
            var audioFile: File? = null
            try {
                emit("loading", text.take(80))
                connection = URL(endpoint).openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Authorization", "Bearer $apiKey")
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000

                val body = JSONObject()
                    .put("text", text)
                    .put("reference_id", voiceId)
                    .put("format", "mp3")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val bytes = stream?.readBytes()
                if (status !in 200..299) {
                    val errText = bytes?.toString(Charsets.UTF_8)?.take(240).orEmpty()
                    emit("error", "HTTP $status: $errText")
                    return@execute
                }
                if (bytes == null || bytes.isEmpty()) {
                    emit("error", "Fish TTS returned empty audio")
                    return@execute
                }

                val file = File.createTempFile("hinata-fish-", ".mp3", appContext.cacheDir)
                audioFile = file
                file.writeBytes(bytes)
                mainHandler.post {
                    play(file)
                }
            } catch (e: Exception) {
                audioFile?.delete()
                emit("error", e.message ?: e.javaClass.simpleName)
            } finally {
                connection?.disconnect()
            }
        }
    }

    fun stop() {
        val current = player
        player = null
        try {
            current?.stop()
        } catch (_: Exception) {
        }
        try {
            current?.release()
        } catch (_: Exception) {
        }
        emit("stopped", "")
    }

    private fun emit(status: String, detail: String) {
        mainHandler.post {
            onEvent?.invoke(status, detail)
        }
    }

    private fun getSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val parameterSpec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(parameterSpec)
        return keyGenerator.generateKey()
    }

    private fun encryptApiKey(apiKey: String): String? {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())
            val encrypted = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
            val payload = cipher.iv + encrypted
            Base64.encodeToString(payload, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun getApiKey(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = prefs.getString(KEY_ENCRYPTED_API_KEY, "") ?: ""
        if (encoded.isBlank()) return null
        return try {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= 12) return null
            val iv = payload.copyOfRange(0, 12)
            val encrypted = payload.copyOfRange(12, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getSecretKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            )
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun play(file: File) {
        stop()
        try {
            val mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setOnCompletionListener {
                    it.release()
                    if (player === it) player = null
                    file.delete()
                    emit("completed", "")
                }
                setOnErrorListener { mp, what, extra ->
                    mp.release()
                    if (player === mp) player = null
                    file.delete()
                    emit("error", "MediaPlayer error $what/$extra")
                    true
                }
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
            player = mediaPlayer
            emit("speaking", "")
        } catch (e: Exception) {
            file.delete()
            emit("error", e.message ?: "Failed to play TTS audio")
        }
    }
}
