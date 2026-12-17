package com.radiocoche.musica.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.radiocoche.musica.ui.CarLights

/**
 * Música por Bluetooth. La reproduce la app de fábrica `com.tw.bt` (aunque esté cerrada);
 * aquí solo se muestran sus datos y se le mandan órdenes.
 *
 *  - Datos de la canción: se piden con [GET_ID3] y llegan con [SEND_ID3] cada segundo, hasta que com.tw.bt se reinicia.
 *  - Nombre del móvil: se pide con [GET_PAIR] y llega con [SEND_PAIR] (pairName).
 *  - Si suena o no lo decide [BtLogic] (el tiempo de la canción avanza + mensaje 0x9F00), igual que en el Launcher.
 *  - Órdenes: aviso [BTMSG] con extra int "msg": 1 play/pausa, 3 siguiente, 4 anterior, 5 play, 6 pausa.
 *
 * Que el Bluetooth pase a oírse al dar al play en el móvil lo decide solo el Launcher.
 */
class BtLink(private val ctx: Context) {

    var title by mutableStateOf("")
        private set
    var artist by mutableStateOf("")
        private set
    var phone by mutableStateOf("")
        private set
    var durationMs by mutableStateOf(0L)
        private set
    var positionMs by mutableStateOf(0L)
        private set

    /** El móvil está reproduciendo. */
    var playing by mutableStateOf(false)
        private set

    /** Se llama cuando la música Bluetooth empieza a sonar. */
    var onStartedPlaying: ((BtLogic.Start) -> Unit)? = null

    /** Android Auto conectado (avisos de Tlink5): la música del móvil va por ahí. */
    var projection = false
        private set

    private val logic = BtLogic(SystemClock.elapsedRealtime())
    private var registered = false
    private var lastAsk = 0L
    private var handler: android.os.Handler? = null
    private val latePlay = Runnable { command(5) }

    private fun now() = SystemClock.elapsedRealtime()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, i: Intent) {
            when (i.action) {
                SEND_ID3 -> logic.onId3(
                    now(), i.getStringExtra("musicTitle"), i.getStringExtra("musicArtist"),
                    i.getIntExtra("musicProgress", 0), i.getIntExtra("musicDuration", 0),
                )
                SEND_PAIR -> phone = i.getStringExtra("pairName")?.trim() ?: ""
                ZLINK -> when (i.getStringExtra("status")) {
                    "CONNECTED", "MAIN_AUDIO_START" -> projection = true
                    "DISCONNECT", "EXIT" -> projection = false
                }
                CONNECTED -> {
                    logic.onConnected(now())
                    lastAsk = now() - 58_500 // se pide dentro de 1,5 s
                }
                DISCONNECTED -> {
                    phone = ""
                    logic.onDisconnected()
                }
            }
        }
    }

    fun start() {
        if (registered) return
        val f = IntentFilter().apply { for (a in listOf(SEND_ID3, SEND_PAIR, CONNECTED, DISCONNECTED, ZLINK)) addAction(a) }
        ContextCompat.registerReceiver(ctx, receiver, f, ContextCompat.RECEIVER_EXPORTED)
        CarLights.onBt = { play, t -> if (logic.onMcu(now(), play, t)) query() }
        registered = true
        query()
    }

    fun stop() {
        if (!registered) return
        registered = false
        CarLights.onBt = null
        cancelPlay()
        runCatching { ctx.unregisterReceiver(receiver) }
    }

    fun query() {
        lastAsk = now()
        send(Intent(GET_ID3))
        send(Intent(GET_PAIR))
    }

    /** Dos veces por segundo: avanza la barra y avisa si empezó a sonar. */
    fun tick() {
        val t = now()
        val start = logic.tick(t)
        title = logic.title
        artist = logic.artist
        durationMs = logic.durationMs
        positionMs = logic.position(t)
        playing = logic.playing
        if (t - lastAsk > 60_000 || (logic.stale(t) && t - lastAsk > 10_000)) query()
        if (start != BtLogic.Start.NONE) onStartedPlaying?.invoke(start)
    }

    /**
     * Pasa el sonido de la unidad al Bluetooth (como hace la app de fábrica antes de cada orden)
     * y, medio segundo después, pide que suene si estaba en pausa.
     */
    fun takeOver(h: android.os.Handler) {
        handler = h
        CarLights.write(0x9E11, 192, 8)
        h.removeCallbacks(latePlay)
        h.postDelayed(latePlay, 600)
        runCatching { ctx.sendBroadcast(Intent(CHOSEN).setPackage("com.radiocoche.launcher")) }
        query()
    }

    private fun cancelPlay() {
        handler?.removeCallbacks(latePlay)
    }

    /** Pausa la música del móvil (al pasar a otra fuente). La orden no hace nada si ya estaba en pausa. */
    fun pauseForOther() {
        cancelPlay()
        command(6)
    }

    fun playPause() {
        if (!playing) CarLights.write(0x9E11, 192, 8)
        command(1)
    }
    fun next() = command(3)
    fun previous() = command(4)

    private fun command(msg: Int) {
        send(Intent(BTMSG).putExtra("msg", msg))
    }

    private fun send(i: Intent) {
        runCatching { ctx.sendBroadcast(i.setPackage("com.tw.bt")) }
    }

    companion object {
        const val BTMSG = "com.tw.launcher.btmsg"
        const val GET_ID3 = "com.unisound.intent.action.GET_ID3_INFO"
        const val SEND_ID3 = "com.unisound.intent.action.SEND_ID3_INFO"
        const val GET_PAIR = "com.unisound.intent.action.GET_PAIR_INFO"
        const val SEND_PAIR = "com.unisound.intent.action.SEND_PAIR_INFO"
        const val CONNECTED = "com.android.bt.connected"
        const val DISCONNECTED = "com.android.bt.disconnected"
        const val ZLINK = "com.zjinnova.zlink"
        /** Para el Launcher: se ha pulsado el botón Bluetooth. */
        const val CHOSEN = "com.radiocoche.musica.BLUETOOTH"
    }
}
