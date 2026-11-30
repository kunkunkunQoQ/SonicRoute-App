package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.LocaleList
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.sonicroute.app.R
import java.io.File
import java.util.Locale

internal class ReceiverActionsInterop(private val instrument: Instrumentation) {
    private val labels = mapOf(
        "zh-CN" to listOf("查看重连步骤", "关闭接收", "开启接收"),
        "zh-TW" to listOf("如何重新連線", "停止接收", "開啟接收"),
        "en" to listOf("How to reconnect", "Stop receiver", "Start receiver"),
        "ja" to listOf("再接続の手順", "受信を停止", "受信を開始"),
        "ko" to listOf("다시 연결하는 방법", "수신 중지", "수신 시작"),
        "de" to listOf("Anleitung zum erneuten Verbinden", "Empfänger stoppen", "Empfänger starten"),
        "fr" to listOf("Comment se reconnecter", "Arrêter le récepteur", "Démarrer le récepteur"),
        "es" to listOf("Cómo volver a conectar", "Detener receptor", "Iniciar receptor"),
        "ru" to listOf("Как переподключиться", "Остановить приёмник", "Запустить приёмник")
    )

    fun run() {
        val receipt = Bundle()
        var code = Activity.RESULT_CANCELED
        try {
            val folder = File(instrument.targetContext.cacheDir, "receiver-actions-ui")
            check(folder.isDirectory || folder.mkdir())
            for ((tag, expected) in labels) {
                val results = instrument.onMain { listOf(280, 392).map { render(tag, expected, it, folder) } }
                receipt.putString(tag, results.joinToString("; "))
            }
            code = Activity.RESULT_OK
        } catch (ex: Exception) {
            val cause = ex.cause ?: ex
            receipt.putString("failure", "${cause.message} at ${cause.stackTrace.firstOrNull()}")
        }
        instrument.finish(code, receipt)
    }

    private fun render(tag: String, labels: List<String>, widthDp: Int, folder: File): String {
        val context = instrument.targetContext
        val config = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(Locale.forLanguageTag(tag)))
        }
        val themed = ContextThemeWrapper(context.createConfigurationContext(config), R.style.Theme_SonicRoute)
        val panel = LayoutInflater.from(themed).inflate(R.layout.route_pc_page, null)
        val card = panel.findViewById<ViewGroup>(R.id.pc_connection_summary)
        val strip = card.findViewById<ViewGroup>(R.id.pc_connection_actions)
        val help = strip.findViewById<Button>(R.id.pc_reconnect_help)
        val receiver = strip.findViewById<Button>(R.id.pc_receiver_option)
        val status = card.findViewById<TextView>(R.id.lan_status)
        check(panel.findViewById<View>(R.id.pc_management).findViewById<View>(R.id.pc_receiver_option) == null)
        check(strip.indexOfChild(receiver) == strip.indexOfChild(help) + 1)
        val width = (widthDp * themed.resources.displayMetrics.density).toInt() -
            2 * themed.resources.getDimensionPixelSize(R.dimen.screen_padding)
        fun layout() {
            card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            card.layout(0, 0, width, card.measuredHeight)
        }
        fun checkLabel(view: TextView, expected: String) {
            val text = requireNotNull(view.layout)
            check(view.text.toString() == expected && text.getLineEnd(text.lineCount - 1) == expected.length)
            check((0 until text.lineCount).all { text.getEllipsisCount(it) == 0 && text.getLineWidth(it) <= text.width + 1 })
            check(text.height <= view.height - view.compoundPaddingTop - view.compoundPaddingBottom + 1)
            check(view.left >= 0 && view.right <= strip.width && view.bottom <= strip.height)
        }
        status.setText(R.string.pc_ready)
        help.visibility = View.VISIBLE
        receiver.setText(R.string.action_lan_stop)
        layout()
        checkLabel(help, labels[0])
        checkLabel(receiver, labels[1])
        val inline = help.top == receiver.top
        check(if (inline) receiver.left > help.right else receiver.top > help.bottom)
        val image = Bitmap.createBitmap(width, card.height, Bitmap.Config.ARGB_8888)
        try {
            card.draw(Canvas(image))
            File(folder, "$tag-$widthDp.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
        status.setText(R.string.pc_closed)
        help.visibility = View.GONE
        receiver.setText(R.string.action_lan_start)
        layout()
        checkLabel(receiver, labels[2])
        return "${widthDp}dp " + if (inline) "inline" else "wrapped"
    }
}
