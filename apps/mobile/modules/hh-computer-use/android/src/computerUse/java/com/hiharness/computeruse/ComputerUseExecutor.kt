package com.hiharness.computeruse

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.droidmcp.accessibility.QueryScreenTool
import io.droidmcp.accessibility.TapTool
import io.droidmcp.core.DroidMcp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private class ActionFailure(val code: String) : Exception(code)
private fun fail(code: String): Nothing = throw ActionFailure(code)
private fun ok() = JSONObject().put("ok", true)

private fun JSONObject.string(key: String, limit: Int): String =
  (get(key) as String).also { require(it.isNotBlank() && it.length <= limit) }

internal fun coordinate(value: Any, size: Int): Int {
  val number = (value as Number).toDouble()
  require(number.isFinite() && number >= 0 && number < size)
  return number.toInt()
}

internal fun validAction(type: String, keys: Set<String>): Boolean {
  val app = setOf("type", "appId")
  val window = app + "windowId"
  return keys == when (type) {
    "apps", "status", "release" -> setOf("type")
    "open", "windows" -> app
    "observe" -> window
    "click" -> window + setOf("x", "y")
    "type" -> window + "text"
    "key" -> window + "key"
    else -> return false
  }
}

private data class Target(val appId: String, val id: Int, val bounds: Rect)

internal class ComputerUseExecutor(private val service: ComputerUseService) {
  private val sdk = DroidMcp.builder()
    .addTool(QueryScreenTool(service))
    .addTool(TapTool(service))
    .build()
  private var observed: Target? = null

  private fun apps(): Map<String, String> {
    val manager = service.packageManager
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return manager.queryIntentActivities(launcher, 0).associate {
      val id = it.activityInfo.packageName
      id to it.loadLabel(manager).toString().lineSequence().first().trim().take(256).ifBlank { id }
    } - service.packageName
  }

  suspend fun execute(action: JSONObject): JSONObject = try {
    run(action)
  } catch (e: CancellationException) {
    throw e
  } catch (e: ActionFailure) {
    observed = null
    JSONObject().put("ok", false).put("error", e.code)
  } catch (e: Exception) {
    observed = null
    JSONObject().put("ok", false).put("error", "Invalid or unavailable Android action")
  }

  private suspend fun run(action: JSONObject): JSONObject {
    val type = action.string("type", 16)
    require(validAction(type, action.keys().asSequence().toSet()))
    if (type !in setOf("click", "key", "type", "status")) observed = null
    if (type == "status") return ok().put("accessibility", true).put("screenRecording", true)
    if (type == "release") return ok()
    if (type == "apps") {
      val entries = JSONArray()
      val active = service.rootInActiveWindow?.packageName?.toString()
      val launchers = withContext(Dispatchers.IO) { apps() }
      launchers.entries.sortedByDescending { it.key == active }.take(512).forEach { (id, name) ->
        entries.put(JSONObject().put("appId", id).put("name", name).put("foreground", id == active))
      }
      return ok().put("apps", entries)
    }
    val id = action.string("appId", 255)
    if (id == service.packageName) fail("App unavailable")
    if (type == "open") {
      verifyActive()
      val launch = service.packageManager.getLaunchIntentForPackage(id) ?: fail("App unavailable")
      if (launch.component?.packageName != id) fail("Invalid app target")
      service.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      repeat(40) {
        delay(100)
        if (foreground(id) != null) return ok()
      }
      fail("App did not receive focus")
    }
    val target = foreground(id)
    if (type == "windows") {
      val entries = JSONArray()
      if (target != null) entries.put(JSONObject().put("windowId", target.id)
        .put("width", target.bounds.width()).put("height", target.bounds.height()))
      return ok().put("windows", entries)
    }
    if (target == null || target.id != action.get("windowId")) fail("Window not focused")
    if (type != "observe" && observed != target) fail("Observe this window again")
    val bounds = target.bounds
    when (type) {
      "observe" -> {
        val tree = tree(id, bounds)
        verify(id, target)
        val image = screenshot(target)
        verify(id, target)
        observed = target
        return ok().put("tree", tree).put("image", image)
          .put("width", bounds.width()).put("height", bounds.height())
      }
      "click" -> {
        val x = bounds.left + coordinate(action.get("x"), bounds.width())
        val y = bounds.top + coordinate(action.get("y"), bounds.height())
        // A global gesture must not hit the keyboard, a popup or an overlay.
        val layers = service.windows
        val window = layers.singleOrNull { it.id == target.id } ?: fail("Window unavailable")
        if (layers.any {
            it.layer > window.layer && Rect().apply { it.getBoundsInScreen(this) }.contains(x, y)
          }) fail("Point covered by another window")
        verify(id, target)
        val tap = sdk.callTool("tap", mapOf("x" to x, "y" to y))
        if (!tap.isSuccess || !JSONObject(requireNotNull(tap.data)).optBoolean("success"))
          fail("Gesture not completed")
      }
      "type", "key" -> {
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: fail("Focus a text field first")
        if (node.packageName?.toString() != id || node.windowId != target.id || !node.isEditable ||
          !node.isEnabled || !node.isFocused || node.isPassword) fail("No safe text field focused")
        verify(id, target)
        val done = if (type == "type") {
          val text = action.get("text") as String
          require(text.length in 1..1000 && text.none { it.isISOControl() })
          node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
          })
        } else {
          if (action.string("key", 32).lowercase() !in setOf("enter", "return"))
            fail("Android only supports Enter in a focused field")
          node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        if (!done) fail("Focused field rejected input")
      }
      else -> fail("Unsupported Android action")
    }
    return ok()
  }

  private fun foreground(id: String): Target? {
    if (!service.unlocked()) fail("Device locked")
    val root = service.rootInActiveWindow ?: return null
    if (root.packageName?.toString() != id) return null
    val window = service.windows.singleOrNull {
      it.id == root.windowId && it.id > 0 && it.isActive && it.isFocused &&
        it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == 0
    } ?: return null
    val bounds = Rect().apply { window.getBoundsInScreen(this) }
    if (bounds.isEmpty) return null
    return Target(id, window.id, bounds)
  }

  private suspend fun verifyActive() {
    currentCoroutineContext().ensureActive()
    if (!service.unlocked()) fail("Device locked")
  }

  private suspend fun verify(id: String, target: Target) {
    verifyActive()
    if (foreground(id) != target) fail("Window changed")
  }

  private suspend fun tree(id: String, bounds: Rect): String {
    val result = withContext(Dispatchers.Default) { sdk.callTool("query_screen", emptyMap()) }
    if (!result.isSuccess) fail("Window not readable")
    val root = JSONObject(requireNotNull(result.data))
    if (root.getString("package_name") != id) fail("Window changed")
    val nodes = root.getJSONArray("nodes")
    val out = StringBuilder("Android window pixels [left,top,right,bottom]. Type replaces the focused field. Enter submits.\n")
    for (i in 0 until nodes.length()) {
      val node = nodes.getJSONObject(i)
      if (node.optBoolean("is_password")) fail("Protected input")
      if (node.optString("package") != id) continue
      val box = node.getJSONObject("bounds")
      val area = Rect(box.getInt("left"), box.getInt("top"), box.getInt("right"), box.getInt("bottom"))
      if (!area.intersect(bounds)) continue
      val labels = listOfNotNull(node.opt("text") as? String, node.opt("content_description") as? String)
        .distinct().joinToString(" ").take(512)
      val flags = listOf("clickable", "editable", "focused", "selected", "scrollable")
        .filter { node.optBoolean(it) }.joinToString(" ")
      if (labels.isBlank() && flags.isBlank()) continue
      area.offset(-bounds.left, -bounds.top)
      out.append("[${area.left},${area.top},${area.right},${area.bottom}] ")
        .append(node.optString("class").substringAfterLast('.')).append(' ')
        .append(flags).append(' ').append(JSONObject.quote(labels)).append('\n')
      if (out.length > 31900) break
    }
    return out.take(31900).toString() +
      if (out.length > 31900 || root.optBoolean("truncated")) "\n[truncated]" else ""
  }

  // The SDK's display-wide screenshot would include other apps, system UI and keyboards.
  private suspend fun screenshot(target: Target): JSONObject {
    val bitmap = suspendCancellableCoroutine<Bitmap> { cont ->
      service.takeScreenshotOfWindow(target.id, service.mainExecutor,
        object : AccessibilityService.TakeScreenshotCallback {
          override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
            result.hardwareBuffer.use { buffer ->
              if (!cont.isActive) return
              val image = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
              if (image == null) cont.resumeWithException(ActionFailure("Window capture failed"))
              else cont.resume(image) { _, abandoned, _ -> abandoned.recycle() }
            }
          }
          override fun onFailure(errorCode: Int) {
            if (cont.isActive) cont.resumeWithException(ActionFailure("Window capture failed ($errorCode)"))
          }
        })
    }
    try {
      return withContext(Dispatchers.Default) {
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: fail("Cannot read window")
        try {
          val image = Bitmap.createScaledBitmap(copy, target.bounds.width(), target.bounds.height(), true)
          try {
            val output = ByteArrayOutputStream()
            if (!image.compress(Bitmap.CompressFormat.JPEG, 85, output) || output.size() > 3 * 1024 * 1024)
              fail("Window image too large")
            JSONObject().put("mimeType", "image/jpeg")
              .put("data", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
          } finally {
            if (image !== copy) image.recycle()
          }
        } finally {
          copy.recycle()
        }
      }
    } finally {
      bitmap.recycle()
    }
  }
}
