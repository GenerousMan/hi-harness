package com.hiharness.computeruse

import android.os.Handler
import android.os.Looper
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

class HhComputerUseModule : Module() {
  private val main = Handler(Looper.getMainLooper())
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var executor: ComputerUseExecutor? = null
  private var task: Job? = null

  private fun reset() {
    task?.cancel()
    task = null
    executor = null
  }

  private val onChange: (Boolean) -> Unit = { available ->
    reset()
    sendEvent("onAvailability", mapOf("available" to available))
  }

  override fun definition() = ModuleDefinition {
    Name("HhComputerUse")
    Events("onAvailability")

    OnCreate { main.post { ComputerUseService.onChange = onChange } }
    OnDestroy {
      main.post {
        if (ComputerUseService.onChange === onChange) ComputerUseService.onChange = null
        scope.cancel()
      }
    }

    Function("isAvailable") { ComputerUseService.active != null }
    Function("reset") { main.post { reset() }; Unit }

    AsyncFunction("execute") { action: String, promise: Promise ->
      val service = ComputerUseService.active
      if (service == null || !service.unlocked() || task?.isActive == true) {
        promise.reject("unavailable", "Android executor unavailable", null)
        return@AsyncFunction
      }
      val current = executor ?: ComputerUseExecutor(service).also { executor = it }
      task = scope.launch {
        try {
          val result = withTimeout(12_000) { current.execute(JSONObject(action)) }
          check(service.unlocked())
          promise.resolve(result.toString())
        } catch (e: Exception) {
          if (executor === current) executor = null
          promise.reject("interrupted", "Android action interrupted", e)
        }
      }
    }.runOnQueue(Queues.MAIN)
  }
}
