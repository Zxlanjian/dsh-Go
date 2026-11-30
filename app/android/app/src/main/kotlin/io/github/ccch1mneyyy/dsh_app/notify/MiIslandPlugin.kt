package io.github.ccch1mneyyy.dsh_app.notify

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Flutter bridge for the 「小米通知岛」(HyperOS focus notification): MethodChannel
 * `dsh/mi_island` (`show` / `update` / `hide`; args `id`, `title`, `content`, `chip`,
 * `progress`, `ongoing`). The Dart side is `lib/notify/mi_island.dart` (`MiIsland`).
 *
 * Kept apart from `dsh/notify` (chat + the [LiveActivity] real-time activity), on its own
 * notification/channel, so the two island paths don't collide.
 *
 * Posts run on one background thread: [MiIslandNotifier] calls [XiaomiFocus.allowed], which
 * makes a binder call into SystemUI — not on the main thread.
 */
class MiIslandPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {

    private lateinit var appContext: Context
    private var methods: MethodChannel? = null
    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "dsh-mi-island") }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "dsh/mi_island").also { it.setMethodCallHandler(this) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods?.setMethodCallHandler(null)
        methods = null
        worker.shutdown()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id")
        if (id.isNullOrEmpty()) {
            result.error("bad_args", "id is required", null)
            return
        }
        val title = call.argument<String>("title") ?: ""
        val content = call.argument<String>("content") ?: ""
        val chip = call.argument<String>("chip") ?: ""
        val progress = call.argument<Number>("progress")?.toInt()
        val ongoing = call.argument<Boolean>("ongoing") != false
        when (call.method) {
            "show", "update" -> worker.execute {
                MiIslandNotifier.show(appContext, id, title, content, chip, progress, ongoing)
                main.post { result.success(null) }
            }
            "hide" -> worker.execute {
                MiIslandNotifier.hide(appContext, id)
                main.post { result.success(null) }
            }
            else -> result.notImplemented()
        }
    }
}
