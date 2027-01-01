package com.phoneuse.mcpserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.phoneuse.R
import com.phoneuse.holo.JarvisHoloOverlayManager
import com.phoneuse.holo.VisualLessonEngine
import com.phoneuse.knowledge.ParallelKnowledgeMatrix
import com.phoneuse.livevoice.LivePhoneTools
import com.phoneuse.security.KeystoreSecretBox
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom

object McpServerState {
    data class Status(val running: Boolean = false, val port: Int = -1, val error: String = "")
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    internal fun update(running: Boolean, port: Int, error: String = "") {
        _status.value = Status(running, port, error)
    }
}

/**
 * Foreground service hosting Luimas's loopback-only MCP Server (`127.0.0.1:8789..8799`).
 * Exposes phone control (`LivePhoneTools`), keyless knowledge lookup (`ParallelKnowledgeMatrix`),
 * and offline Holo flashcards (`VisualLessonEngine` + `JarvisHoloOverlayManager`).
 *
 * Strictly separate from Luimas's outbound `com.phoneuse.mcp` Client and `com.phoneuse.bridge`.
 */
class McpService : Service() {
    private var server: McpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        startMcpServer()
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        McpServerState.update(running = false, port = -1)
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val channelId = "luimas_mcp_server"
        if (nm?.getNotificationChannel(channelId) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(channelId, "Local MCP Server", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("Luimas Local MCP Server")
            .setContentText("Listening on 127.0.0.1 (loopback only)")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startMcpServer() {
        val token = getOrCreateBearerToken(this)
        val backend = LuimasMcpBackend(applicationContext)
        for (port in McpServer.DEFAULT_PORT_START..McpServer.DEFAULT_PORT_END) {
            try {
                val s = McpServer(port = port, expectedToken = token, backend = backend)
                val bound = s.start()
                server = s
                McpServerState.update(running = true, port = bound)
                Log.i(TAG, "Loopback MCP server listening at http://127.0.0.1:$bound")
                return
            } catch (_: Exception) {
                // Port busy, try next in 8789..8799
            }
        }
        McpServerState.update(running = false, port = -1, error = "No free port in 8789..8799")
    }

    private class LuimasMcpBackend(private val appCtx: Context) : McpBackend {
        override fun listTools(): List<McpToolDefinition> = buildList {
            for (el in LivePhoneTools.declarationsJson()) {
                val obj = el.jsonObject
                add(
                    McpToolDefinition(
                        name = obj["name"]!!.jsonPrimitive.content,
                        description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        inputSchema = obj["parameters"] as? JsonObject ?: buildJsonObject { put("type", "OBJECT") },
                    ),
                )
            }
            add(
                McpToolDefinition(
                    name = "knowledge_lookup",
                    description = "Search keyless public sources (Wikipedia, Wikidata, DuckDuckGo, News RSS, HN, OpenLibrary, arXiv).",
                    inputSchema = buildJsonObject {
                        put("type", "OBJECT")
                        put("properties", buildJsonObject { put("topic", buildJsonObject { put("type", "STRING") }) })
                        put("required", buildJsonArray { add(JsonPrimitive("topic")) })
                    },
                ),
            )
            add(
                McpToolDefinition(
                    name = "show_lesson",
                    description = "Show an offline interactive Holo HUD flashcard lesson (alphabet, bengali_vowels, numbers, table, solar_system).",
                    inputSchema = buildJsonObject {
                        put("type", "OBJECT")
                        put(
                            "properties",
                            buildJsonObject {
                                put("lesson", buildJsonObject { put("type", "STRING") })
                                put("param", buildJsonObject { put("type", "INTEGER") })
                            },
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("lesson")) })
                    },
                ),
            )
            add(
                McpToolDefinition(
                    name = "dismiss_hud",
                    description = "Dismiss the floating Holo HUD overlay.",
                    inputSchema = buildJsonObject { put("type", "OBJECT") },
                ),
            )
        }

        override fun call(name: String, arguments: JsonObject): McpToolCallResult {
            return when (name) {
                "knowledge_lookup" -> {
                    val topic = arguments["topic"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val brief = runBlocking { ParallelKnowledgeMatrix.lookup(topic) }
                    val payload = buildJsonObject {
                        put("ok", brief.bullets.isNotEmpty() || brief.sources.isNotEmpty())
                        put("title", brief.title)
                        put("summary", brief.summary)
                        put("bullets", buildJsonArray { brief.bullets.forEach { add(JsonPrimitive(it)) } })
                        put("platforms", buildJsonArray { brief.platforms.forEach { add(JsonPrimitive(it)) } })
                    }
                    McpToolCallResult(payload)
                }

                "show_lesson" -> {
                    val lessonName = arguments["lesson"]?.jsonPrimitive?.contentOrNull ?: "alphabet"
                    val param = arguments["param"]?.jsonPrimitive?.intOrNull ?: 2
                    val lesson = VisualLessonEngine.buildByName(lessonName, param)
                    val shown = JarvisHoloOverlayManager.showLesson(lesson)
                    McpToolCallResult(
                        buildJsonObject {
                            put("ok", shown)
                            put("title", lesson.title)
                            put("cards", lesson.cards.size)
                        },
                        isError = !shown,
                    )
                }

                "dismiss_hud" -> {
                    JarvisHoloOverlayManager.dismiss()
                    McpToolCallResult(buildJsonObject { put("ok", true) })
                }

                else -> {
                    val result = runBlocking { LivePhoneTools.dispatch(appCtx, name, arguments) }
                    val ok = result["ok"]?.jsonPrimitive?.contentOrNull != "false"
                    McpToolCallResult(result, isError = !ok)
                }
            }
        }

        override fun listResources(): List<McpResourceDefinition> = listOf(
            McpResourceDefinition(
                uri = "luimas://status",
                name = "Luimas MCP Status",
                description = "Loopback server health, port, and available built-in lessons.",
            ),
        )

        override fun readResource(uri: String): String = when (uri) {
            "luimas://status" -> buildJsonObject {
                put("running", McpServerState.status.value.running)
                put("port", McpServerState.status.value.port)
                put("lessons", buildJsonArray { VisualLessonEngine.listBuiltIns().forEach { add(JsonPrimitive(it)) } })
            }.toString()
            else -> throw McpToolError("Unknown resource: $uri", "resource_not_found")
        }
    }

    companion object {
        private const val TAG = "LuimasMcpService"
        private const val NOTIF_ID = 4208
        private const val PREFS = "luimas_mcp_server_prefs"
        private const val KEY_TOKEN = "bearer_token_sealed"

        fun getOrCreateBearerToken(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val box = KeystoreSecretBox()
            val raw = prefs.getString(KEY_TOKEN, "").orEmpty()
            if (raw.isNotEmpty()) {
                box.open(raw)?.takeIf { it.isNotBlank() }?.let { return it }
            }
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val fresh = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString(KEY_TOKEN, box.seal(fresh)).apply()
            return fresh
        }

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, McpService::class.java)
            context.applicationContext.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, McpService::class.java)
            context.applicationContext.stopService(intent)
        }
    }
}
