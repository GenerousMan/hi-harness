package com.hiharness.directtls

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient

internal class ExecutorLogin(
  val client: OkHttpClient,
  val origin: String,
  val token: String,
  val agentId: String,
)

// The system can bind accessibility before or after the active login is established.
// Keep the login in memory only, with the same lifetime as its React Native module.
internal object DeviceExecutorBinding {
  private val main = Handler(Looper.getMainLooper())
  private var owner: Any? = null
  private var login: ExecutorLogin? = null
  private var listener: ((ExecutorLogin?) -> Unit)? = null

  fun update(key: Any, next: ExecutorLogin?) {
    main.post {
      if (next == null && owner !== key) return@post
      owner = if (next == null) null else key
      login = next
      listener?.invoke(next)
    }
  }

  fun subscribe(callback: (ExecutorLogin?) -> Unit): () -> Unit {
    listener?.invoke(null)
    listener = callback
    callback(login)
    return { if (listener === callback) listener = null }
  }
}
