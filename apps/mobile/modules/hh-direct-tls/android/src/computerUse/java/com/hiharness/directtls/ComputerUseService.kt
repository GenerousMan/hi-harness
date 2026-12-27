package com.hiharness.directtls

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.util.Log
import io.droidmcp.accessibility.DroidMcpAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

private const val TAG = "HhComputerUse"
private val REQUEST_ID = Regex("[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}")

internal fun deviceSocketUrl(origin: String): String {
  val uri = URI(origin)
  require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
    uri.rawQuery == null && uri.rawFragment == null && uri.rawPath in setOf("", "/"))
  return "wss://${uri.rawAuthority}/v1/devices/executor"
}

internal fun JSONObject.string(key: String, limit: Int): String =
  (get(key) as String).also { require(it.isNotBlank() && it.length <= limit) }

/** Android owns the service binding. A task never outlives its socket or moves to a new one. */
class ComputerUseService : DroidMcpAccessibilityService() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var connection: Connection? = null
  private var login: ExecutorLogin? = null
  private var unsubscribe: (() -> Unit)? = null
  private var retry: Job? = null
  private var retryDelay = 1000L
  private val screenState = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.action == Intent.ACTION_SCREEN_OFF) stop() else connect()
    }
  }

  override fun onCreate() {
    super.onCreate()
    registerReceiver(screenState, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
      addAction(Intent.ACTION_USER_PRESENT)
    }, RECEIVER_NOT_EXPORTED)
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    unsubscribe = DeviceExecutorBinding.subscribe {
      stop()
      login = it
      retryDelay = 1000L
      connect()
    }
  }

  override fun onInterrupt() = stop()

  private fun release() {
    unsubscribe?.invoke()
    unsubscribe = null
    login = null
    stop()
  }

  override fun onUnbind(intent: Intent?): Boolean {
    release()
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    release()
    unregisterReceiver(screenState)
    scope.cancel()
    super.onDestroy()
  }

  internal fun unlocked() =
    getSystemService(PowerManager::class.java).isInteractive &&
      !getSystemService(KeyguardManager::class.java).isKeyguardLocked

  private fun connect() {
    val current = login ?: return
    if (connection != null || !unlocked()) return
    try {
      val next = Connection(current)
      connection = next
      next.open()
    } catch (e: Exception) {
      Log.w(TAG, "Could not connect executor: ${e.javaClass.simpleName}")
      stop()
    }
  }

  private fun stop() {
    retry?.cancel()
    retry = null
    val old = connection
    connection = null
    old?.close()
  }

  // Reconnect with a fresh executor and no pending input or observation.
  private fun reconnect() {
    stop()
    retry = scope.launch {
      delay(retryDelay)
      retryDelay = (retryDelay * 2).coerceAtMost(60_000L)
      connect()
    }
  }

  private inner class Connection(config: ExecutorLogin) : WebSocketListener() {
    private val executor = ComputerUseExecutor(this@ComputerUseService)
    private val request = Request.Builder().url(deviceSocketUrl(config.origin)).build()
    private val auth = JSONObject().put("type", "auth").put("version", 1)
      .put("token", config.token).put("agentId", config.agentId)
      .put("adapter", "hi-cua").put("platform", "android")
      .put("name", Build.MODEL.take(64).ifBlank { "Android" })
    private val client = config.client.newBuilder()
      .readTimeout(0, TimeUnit.SECONDS).pingInterval(25, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var ready = false
    private var deadline: Job? = null
    private var running: Job? = null
    private var activeId: String? = null

    fun open() {
      socket = client.newWebSocket(request, this)
      deadline = scope.launch {
        delay(20_000)
        if (connection === this@Connection && !ready) reconnect()
      }
    }

    fun close() {
      deadline?.cancel()
      running?.cancel()
      socket?.cancel()
    }

    private fun dispatch(block: () -> Unit) {
      scope.launch {
        if (connection !== this@Connection) return@launch
        try {
          check(unlocked())
          block()
        } catch (e: Exception) {
          Log.w(TAG, "Stopped session: ${e.javaClass.simpleName}")
          stop()
        }
      }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) = dispatch {
      check(webSocket.send(auth.toString()))
      auth.remove("token")
    }

    override fun onMessage(webSocket: WebSocket, text: String) = dispatch {
      require(text.length <= 16384)
      val frame = JSONObject(text)
      require(frame.get("version") == 1)
      if (!ready) {
        require(frame.length() == 2 && frame.get("type") == "ready")
        deadline?.cancel()
        ready = true
        retryDelay = 1000L
      } else if (frame.has("cancel")) {
        if (frame.get("cancel") == activeId) reconnect()
      } else {
        val id = frame.string("id", 36)
        require(REQUEST_ID.matches(id) && frame.length() == 3 && running == null)
        val action = frame.getJSONObject("action")
        activeId = id
        running = scope.launch {
          try {
            check(connection === this@Connection && unlocked())
            val result = withTimeout(12_000) { executor.execute(action) }
            check(connection === this@Connection && unlocked())
            val reply = JSONObject().put("version", 1).put("id", id).put("result", result)
            check(webSocket.send(reply.toString()))
          } catch (e: CancellationException) {
            if (connection === this@Connection) reconnect()
            throw e
          } catch (e: Exception) {
            Log.w(TAG, "Stopped request: ${e.javaClass.simpleName}")
            if (connection === this@Connection) reconnect()
          } finally {
            activeId = null
            running = null
          }
        }
      }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = dispatch { stop() }
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = dispatch {
      if (ready && code in setOf(1001, 1011, 1012, 1013)) reconnect() else stop()
    }
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dispatch { stop() }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dispatch {
      Log.w(TAG, "Session connection failed: ${t.javaClass.simpleName}")
      // A closed socket after the token was sent but before ready may be a rejected grant.
      if (ready || (auth.has("token") && (response == null || response.code >= 500))) reconnect()
      else stop()
    }
  }
}
