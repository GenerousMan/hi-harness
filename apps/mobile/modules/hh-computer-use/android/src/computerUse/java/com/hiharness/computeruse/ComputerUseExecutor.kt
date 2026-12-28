package com.hiharness.computeruse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.droidmcp.accessibility.QueryScreenTool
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
internal fun ok() = JSONObject().put("ok", true)

private fun JSONObject.string(key: String, limit: Int): String =
  (get(key) as String).also { require(it.isNotBlank() && it.length <= limit) }

internal fun coordinate(value: Any, size: Int): Int {
  val number = (value as Number).toDouble()
  require(number.isFinite() && number >= 0 && number < size)
  return number.toInt()
}

internal fun gestureDuration(value: Any, minimum: Long): Long {
  val ms = (value as Number).toDouble()
  require(ms in minimum.toDouble()..2000.0 && ms % 1 == 0.0)
  return ms.toLong()
}

internal fun validAction(type: String, keys: Set<String>): Boolean {
  val app = setOf("type", "appId")
  val window = app + "windowId"
  val required = when (type) {
    "apps", "status", "release" -> setOf("type")
    "open", "windows" -> app
    "observe" -> window
    "click", "double_click", "long_press" -> window + setOf("x", "y")
    "swipe", "drag" -> window + setOf("fromX", "fromY", "toX", "toY")
    "type" -> window + "text"
    "key" -> window + "key"
    else -> return false
  }
  return keys == required || (type == "long_press" || type == "drag") && keys == required + "durationMs"
}

private data class Target(val appId: String, val id: Int, val bounds: Rect, val display: Rect? = null)

internal class ComputerUseExecutor(private val service: ComputerUseService) {
  private val sdk = DroidMcp.builder()
    .addTool(QueryScreenTool(service))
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

  suspend fun execute(type: String, action: JSONObject): JSONObject = try {
    run(type, action)
  } catch (e: CancellationException) {
    throw e
  } catch (e: ActionFailure) {
    observed = null
    JSONObject().put("ok", false).put("error", e.code)
  } catch (e: Exception) {
    observed = null
    JSONObject().put("ok", false).put("error", "Invalid or unavailable Android action")
  }

  private suspend fun run(type: String, action: JSONObject): JSONObject {
    if (type in setOf("apps", "open", "windows", "observe")) observed = null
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
      fail(if (service.rootInActiveWindow?.packageName?.toString() == id)
        "Foreground window is covered or not full-screen" else "App did not receive focus")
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
      "click", "double_click", "long_press", "swipe", "drag" -> gesture(type, action, target)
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

  private suspend fun gesture(type: String, action: JSONObject, target: Target) {
    val bounds = target.bounds
    fun point(x: String, y: String) = Point(
      bounds.left + coordinate(action.get(x), bounds.width()),
      bounds.top + coordinate(action.get(y), bounds.height()),
    )
    val moving = type == "swipe" || type == "drag"
    val from = if (moving) point("fromX", "fromY") else point("x", "y")
    val to = if (moving) point("toX", "toY") else from
    if (moving && from == to) fail("Gesture needs two distinct points")
    fun strokePath(end: Point) = Path().apply {
      moveTo(from.x.toFloat(), from.y.toFloat())
      lineTo(end.x.toFloat(), end.y.toFloat())
    }
    val path = strokePath(to)
    verifyGesture(target, from, to)
    when (type) {
      "click", "double_click" -> {
        dispatch(StrokeDescription(path, 0, 50))
        if (type == "double_click") {
          delay(60)
          verifyGesture(target, from, to)
          dispatch(StrokeDescription(path, 0, 50))
        }
      }
      "long_press" -> dispatch(StrokeDescription(path, 0, gestureDuration(action.opt("durationMs") ?: 800, 500)))
      "swipe" -> dispatch(StrokeDescription(path, 0, 300))
      "drag" -> {
        val duration = gestureDuration(action.opt("durationMs") ?: 600, 100)
        val hold = StrokeDescription(strokePath(from), 0, 1, true)
        val move = hold.continueStroke(path, 0, duration, false)
        dispatch(hold)
        var submitted = false
        try {
          // A stationary continued stroke can report completion as soon as the finger goes down.
          delay(ViewConfiguration.getLongPressTimeout() + 100L)
          verifyGesture(target, from, to)
          dispatch(move) { submitted = true }
        } finally {
          if (!submitted) lift(hold)
        }
      }
    }
  }

  private suspend fun verifyGesture(target: Target, from: Point, to: Point) {
    verify(target.appId, target)
    // Global gestures must not cross a keyboard, popup or another app.
    val layers = service.windows
    val window = layers.singleOrNull { it.id == target.id } ?: fail("Window unavailable")
    val area = Rect(minOf(from.x, to.x), minOf(from.y, to.y),
      maxOf(from.x, to.x) + 1, maxOf(from.y, to.y) + 1)
    if (layers.any {
        it.layer > window.layer && Rect.intersects(area, Rect().apply { it.getBoundsInScreen(this) })
      }) fail("Gesture covered by another window")
  }

  // A continued stroke keeps its pointer down even after the completion callback.
  private fun lift(hold: StrokeDescription) {
    val end = hold.continueStroke(hold.path, 0, 1, false)
    service.dispatchGesture(GestureDescription.Builder().addStroke(end).build(), null, null)
  }

  private suspend fun dispatch(
    stroke: StrokeDescription,
    onSubmitted: () -> Unit = {},
  ) = suspendCancellableCoroutine<Unit> { cont ->
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    val callback = object : AccessibilityService.GestureResultCallback() {
      override fun onCompleted(gesture: GestureDescription) {
        cont.resume(Unit) { _, _, _ -> if (stroke.willContinue()) lift(stroke) }
      }
      override fun onCancelled(gesture: GestureDescription) {
        cont.resumeWithException(ActionFailure("Gesture cancelled"))
      }
    }
    if (service.dispatchGesture(gesture, callback, null)) onSubmitted()
    else cont.resumeWithException(ActionFailure("Gesture rejected"))
  }

  private fun foreground(id: String): Target? {
    if (!service.unlocked()) fail("locked")
    val root = service.rootInActiveWindow ?: return null
    if (root.packageName?.toString() != id) return null
    val layers = service.windows
    val window = layers.singleOrNull {
      it.id == root.windowId && it.id > 0 && it.isActive && it.isFocused &&
        it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY
    } ?: return null
    val bounds = Rect().apply { window.getBoundsInScreen(this) }
    if (bounds.isEmpty) return null
    if (Build.VERSION.SDK_INT >= 34) return Target(id, window.id, bounds)

    // Android 12–13 capture the display. Only expose unobstructed full-screen app content.
    val metrics = service.getSystemService(WindowManager::class.java).maximumWindowMetrics
    val display = metrics.bounds
    val content = Rect(display).apply {
      inset(metrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()))
    }
    // Some systems report edge gestures as windows instead of navigation insets.
    // Exclude those strips from both the capture and the input coordinate space.
    val edge = (32 * service.resources.displayMetrics.density).toInt()
    for (layer in layers) {
      if (layer.layer <= window.layer) continue
      val cover = Rect().apply { layer.getBoundsInScreen(this) }
      if (!Rect.intersects(content, cover)) continue
      if (layer.type != AccessibilityWindowInfo.TYPE_SYSTEM || layer.isFocused || layer.isActive)
        return null
      when {
        cover.height() >= display.height() / 2 && cover.right <= display.left + edge ->
          content.left = cover.right
        cover.height() >= display.height() / 2 && cover.left >= display.right - edge ->
          content.right = cover.left
        cover.width() >= display.width() / 2 && cover.top >= display.bottom - edge ->
          content.bottom = cover.top
        else -> return null
      }
    }
    if (content.isEmpty || !bounds.contains(content) || window.isInPictureInPictureMode) return null
    val visible = Region().apply { window.getRegionInScreen(this) }
    if (Region(content).op(visible, Region.Op.DIFFERENCE)) return null
    return Target(id, window.id, content, display)
  }

  private suspend fun verifyActive() {
    currentCoroutineContext().ensureActive()
    if (!service.unlocked()) fail("locked")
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

  private suspend fun screenshot(target: Target): JSONObject {
    val bitmap = suspendCancellableCoroutine<Bitmap> { cont ->
      val callback = object : AccessibilityService.TakeScreenshotCallback {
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
      }
      if (Build.VERSION.SDK_INT >= 34) service.takeScreenshotOfWindow(target.id, service.mainExecutor, callback)
      else service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, callback)
    }
    try {
      return withContext(Dispatchers.Default) {
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: fail("Cannot read window")
        try {
          val area = target.bounds
          val image = if (target.display != null) {
            if (target.display != Rect(0, 0, copy.width, copy.height)) fail("Display changed")
            Bitmap.createBitmap(copy, area.left, area.top, area.width(), area.height())
          } else Bitmap.createScaledBitmap(copy, area.width(), area.height(), true)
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
