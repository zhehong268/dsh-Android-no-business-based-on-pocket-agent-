package dev.pocketagent.ui

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.platform.PlatformPlugin

/** Binds the Flutter presentation to the Android host. No model or task operation lives here. */
internal class FlutterFrontend(
    private val activity: Activity,
    private val parent: FrameLayout,
    private val state: () -> Map<String, Any?>,
    private val call: (String, Any?) -> Any?,
) {
    private val engine = FlutterEngine(activity, null, false)
    private val view = FlutterView(activity)
    private val platform = PlatformPlugin(activity, engine.platformChannel)
    private val methods = MethodChannel(engine.dartExecutor.binaryMessenger, "dev.pocketagent/frontend")
    private val events = EventChannel(engine.dartExecutor.binaryMessenger, "dev.pocketagent/frontend/state")
    private var sink: EventChannel.EventSink? = null

    init {
        methods.setMethodCallHandler { message, result ->
            if (message.method == "state") {
                result.success(state())
            } else {
                val value = call(message.method, message.arguments)
                if (value === Unhandled) result.notImplemented() else result.success(value)
            }
        }
        events.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, eventSink: EventChannel.EventSink) {
                sink = eventSink
                update()
            }

            override fun onCancel(arguments: Any?) { sink = null }
        })
        parent.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.attachToFlutterEngine(engine)
        engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
    }

    fun update() { sink?.success(state()) }
    fun show(visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) update()
    }
    fun resume() = engine.lifecycleChannel.appIsResumed()
    fun pause() = engine.lifecycleChannel.appIsInactive()
    fun stop() = engine.lifecycleChannel.appIsPaused()
    fun back() = engine.navigationChannel.popRoute()
    fun openChat() = methods.invokeMethod("showChat", null)
    fun dispose() {
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
        platform.destroy()
        view.detachFromFlutterEngine()
        engine.destroy()
    }

    companion object {
        val Unhandled = Any()
    }
}
