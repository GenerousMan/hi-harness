package com.hiharness.computeruse

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import io.droidmcp.accessibility.DroidMcpAccessibilityService

internal fun Context.unlocked() =
  getSystemService(PowerManager::class.java).isInteractive &&
    !getSystemService(KeyguardManager::class.java).isKeyguardLocked

class ComputerUseService : DroidMcpAccessibilityService() {
  companion object {
    internal var bound: ComputerUseService? = null
      private set
    internal var onInvalidate: (() -> Unit)? = null
  }

  var lastUiChange = 0L
    private set

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    lastUiChange = SystemClock.uptimeMillis()
  }

  private val screenState = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      onInvalidate?.invoke()
    }
  }

  private fun disconnect() {
    if (bound !== this) return
    bound = null
    onInvalidate?.invoke()
    unregisterReceiver(screenState)
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
    if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenState, filter, RECEIVER_NOT_EXPORTED)
    else registerReceiver(screenState, filter)
    bound = this
  }

  override fun onUnbind(intent: Intent?): Boolean {
    disconnect()
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    disconnect()
    super.onDestroy()
  }
}
