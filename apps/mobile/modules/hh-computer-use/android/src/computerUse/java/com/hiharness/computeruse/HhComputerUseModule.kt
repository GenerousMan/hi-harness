package com.hiharness.computeruse

import android.os.Handler
import android.os.Looper
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.Exceptions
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

  private val onInvalidate = ::reset

  override fun definition() = ModuleDefinition {
    Name("HhComputerUse")

    OnCreate { main.post { ComputerUseService.onInvalidate = onInvalidate } }
    OnDestroy {
      main.post {
        if (ComputerUseService.onInvalidate === onInvalidate) ComputerUseService.onInvalidate = null
        scope.cancel()
      }
    }

    Function("reset") { main.post { reset() }; Unit }

    AsyncFunction("execute") { action: String, promise: Promise ->
      val request = JSONObject(action)
      val type = request.get("type") as String
      require(validAction(type, request.keys().asSequence().toSet()))
      if (type == "release") {
        reset()
        promise.resolve(ok().toString())
        return@AsyncFunction
      }
      val service = ComputerUseService.bound
      val context = appContext.reactContext ?: throw Exceptions.ReactContextLost()
      val unlocked = context.unlocked()
      if (type == "status") {
        promise.resolve(ok().put("accessibility", service != null).put("unlocked", unlocked).toString())
        return@AsyncFunction
      }
      if (service == null || !unlocked) {
        val reason = if (service == null) "accessibility_required" else "locked"
        promise.resolve(JSONObject().put("ok", false).put("error", reason).toString())
        return@AsyncFunction
      }
      if (task?.isActive == true) {
        promise.reject("unavailable", "Android executor busy", null)
        return@AsyncFunction
      }
      val current = executor ?: ComputerUseExecutor(service).also { executor = it }
      task = scope.launch {
        try {
          val result = withTimeout(12_000) { current.execute(type, request) }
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
