package com.cbnu.nabi.data.local

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Small on-device LLM (LiteRT-LM) used only while the NABI server cannot be reached.
 *
 * The model is not inside the APK. The user downloads it once from 마이페이지 › 기기 내 AI
 * (Hugging Face, ~2.5 GB, Apache-2.0). Without it, chat falls back to the fixed sentences
 * the server's LLM server also uses. As on the server, the LLM only words the reply; the
 * rule engine ([Catalog.recommend]) has already picked the intervention, and the cat's
 * emotion/action come from the rule-based intent ([ChatRules.expression]).
 */
object LocalLlm {
    private const val TAG = "NabiLocalLlm"

    // Gemma 4 E2B-it (LiteRT-LM, Apache-2.0, no login needed). Qwen3 0.6B/1.7B were tried first:
    // their Korean was too broken for a sleep coach (wrong roles, odd or alarming sentences).
    const val MODEL_FILE = "gemma-4-E2B-it.litertlm"
    const val MODEL_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/$MODEL_FILE"
    const val MODEL_BYTES = 2_481_831_936L
    private const val PREFS = "nabi_local_llm"
    private const val K_DOWNLOAD_ID = "download_id"
    private const val GENERATE_TIMEOUT_S = 40L
    private const val IDLE_CLOSE_MS = 3 * 60_000L

    sealed class Status {
        data object NotDownloaded : Status()
        data class Downloading(val done: Long, val total: Long) : Status()
        data object Ready : Status()
        data object Failed : Status()
    }

    private fun dir(ctx: Context) = (ctx.getExternalFilesDir("models") ?: File(ctx.filesDir, "models")).apply { mkdirs() }
    private fun modelFile(ctx: Context) = File(dir(ctx), MODEL_FILE)
    private fun partFile(ctx: Context) = File(dir(ctx), "$MODEL_FILE.part")

    // ---------------- download ----------------

    @Synchronized
    fun status(ctx: Context): Status {
        val model = modelFile(ctx)
        if (model.exists() && model.length() == MODEL_BYTES) return Status.Ready
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = sp.getLong(K_DOWNLOAD_ID, -1L)
        if (id < 0) return Status.NotDownloaded
        val dm = ctx.getSystemService(DownloadManager::class.java)
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (c == null || !c.moveToFirst()) { sp.edit().remove(K_DOWNLOAD_ID).apply(); return Status.NotDownloaded }
            val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).takeIf { it > 0 } ?: MODEL_BYTES
            return when (st) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    sp.edit().remove(K_DOWNLOAD_ID).apply()
                    val part = partFile(ctx)
                    if (part.length() == MODEL_BYTES && part.renameTo(model)) Status.Ready
                    else { part.delete(); Status.Failed }
                }
                DownloadManager.STATUS_FAILED -> { sp.edit().remove(K_DOWNLOAD_ID).apply(); partFile(ctx).delete(); Status.Failed }
                else -> Status.Downloading(done, total)
            }
        }
    }

    /** Starts the system download (shows its own notification; continues if the app is closed). */
    @Synchronized
    fun startDownload(ctx: Context) {
        if (status(ctx) is Status.Downloading || status(ctx) == Status.Ready) return
        partFile(ctx).delete()
        val req = DownloadManager.Request(Uri.parse(MODEL_URL))
            .setTitle("NABI on-device AI")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, "models", "$MODEL_FILE.part")
            .setAllowedOverMetered(true)
        val id = ctx.getSystemService(DownloadManager::class.java).enqueue(req)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(K_DOWNLOAD_ID, id).apply()
    }

    @Synchronized
    fun delete(ctx: Context) {
        worker.execute { closeEngine() }
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.getLong(K_DOWNLOAD_ID, -1L).takeIf { it >= 0 }?.let { ctx.getSystemService(DownloadManager::class.java).remove(it) }
        sp.edit().remove(K_DOWNLOAD_ID).apply()
        modelFile(ctx).delete(); partFile(ctx).delete()
    }

    // ---------------- inference ----------------

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "nabi-llm").apply { isDaemon = true } }
    private val idle = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nabi-llm-idle").apply { isDaemon = true } }
    private var engine: Engine? = null
    private var closeTask: java.util.concurrent.ScheduledFuture<*>? = null

    /**
     * One reply, or null when the model is missing, fails to load (e.g. an unsupported CPU),
     * or takes too long. Blocking; call from a background thread.
     */
    fun generate(ctx: Context, system: String, history: List<Pair<Boolean, String>>, user: String): String? {
        if (status(ctx) != Status.Ready) return null
        val path = modelFile(ctx).absolutePath
        val cache = ctx.cacheDir.absolutePath
        val task = worker.submit<String?> {
            try {
                closeTask?.cancel(false)
                val e = engine ?: Engine(EngineConfig(modelPath = path, backend = Backend.CPU(), cacheDir = cache))
                    .also { it.initialize(); engine = it }
                val config = ConversationConfig(
                    systemInstruction = Contents.of(system),
                    initialMessages = history.map { (fromUser, text) -> if (fromUser) Message.user(text) else Message.model(text) },
                    samplerConfig = SamplerConfig(40, 0.95, 0.7, 0),
                )
                e.createConversation(config).use { conv -> text(conv.sendMessage(user)) }
            } catch (t: Throwable) {
                Log.w(TAG, "on-device generation failed: ${t.javaClass.simpleName}", t)
                closeEngine()
                null
            } finally {
                closeTask = idle.schedule({ worker.execute { closeEngine() } }, IDLE_CLOSE_MS, TimeUnit.MILLISECONDS)
            }
        }
        return try {
            task.get(GENERATE_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            // The native call cannot be interrupted; drop the engine so the next call starts clean.
            task.cancel(true); worker.execute { closeEngine() }; null
        } catch (_: Exception) {
            null
        }
    }

    private fun text(m: Message): String =
        m.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }

    private fun closeEngine() {
        runCatching { engine?.close() }
        engine = null
    }
}
