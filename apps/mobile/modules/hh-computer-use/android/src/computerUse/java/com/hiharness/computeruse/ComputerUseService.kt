package com.hiharness.computeruse

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import io.droidmcp.accessibility.DroidMcpAccessibilityService

class ComputerUseService : DroidMcpAccessibilityService() {
  companion object {
    @Volatile internal var active: ComputerUseService? = null
      private set
    internal var onChange: ((Boolean) -> Unit)? = null
  }

  private val screenState = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      setAvailable(intent.action != Intent.ACTION_SCREEN_OFF && unlocked())
    }
  }

  internal fun unlocked() =
    getSystemService(PowerManager::class.java).isInteractive &&
      !getSystemService(KeyguardManager::class.java).isKeyguardLocked

  private fun setAvailable(available: Boolean) {
    if (available == (active === this)) return
    active = if (available) this else null
    onChange?.invoke(available)
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
      addAction(Intent.ACTION_SCREEN_ON)
      addAction(Intent.ACTION_USER_PRESENT)
    }
    if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenState, filter, RECEIVER_NOT_EXPORTED)
    else registerReceiver(screenState, filter)
    setAvailable(unlocked())
  }

  override fun onUnbind(intent: Intent?): Boolean {
    setAvailable(false)
    unregisterReceiver(screenState)
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    setAvailable(false)
    super.onDestroy()
  }
}
