package com.radiocoche.musica.playback

/**
 * Decide si la música del móvil (Bluetooth) suena de verdad y cuándo ha EMPEZADO a sonar.
 * Sin nada de Android, para poder probarlo fuera del coche. Todos los tiempos, en milisegundos.
 *
 * Dos pistas:
 *  - El tiempo de la canción (SEND_ID3_INFO, cada segundo mientras suena): si avanza, suena;
 *    si lleva [STILL_MS] sin avanzar, está en pausa.
 *  - El aviso 0x9F00 del microcontrolador (sonando / en pausa). Es rápido, pero a veces dice «sonando» sin que
 *    suene nada: solo se cree sin más si este móvil no manda el tiempo de la canción.
 *
 * Archivo idéntico en el Launcher y en Música (cambia solo el paquete).
 */
class BtLogic(startedAt: Long) {

    var title = ""
        private set
    var artist = ""
        private set
    var durationMs = 0L
        private set

    /** Suena ahora mismo (en el móvil; que se oiga o no en el coche depende de la fuente de la unidad). */
    var playing = false
        private set

    private var baseAt = startedAt       // conexión del móvil o arranque de la app
    private var lastPos = -1L
    private var posAt = 0L
    private var movedAt = -1L            // última vez que avanzó el tiempo
    private var moves = 0                // avances seguidos
    private var capable = false          // este móvil manda el tiempo de la canción
    private var msProven = false
    /** Hay un tiempo de canción con el que comparar: el «sonando» del microcontrolador no basta. */
    private val knowsTime: Boolean get() = capable || lastPos > 0
    private var mcu: Boolean? = null
    private var mcuAt = 0L
    private var mcuTitle = ""
    private var lastId3At = -1L

    // Una «sesión» va desde que empieza a sonar hasta que se para de verdad (cambiar de canción no la corta).
    private var session = false
    private var sessionTitle = ""
    private var startAt = -1L
    private var stoppedAt = -1L

    enum class Start { NONE, USER, AUTO }

    fun onId3(now: Long, t: String?, a: String?, progress: Int, duration: Int) {
        lastId3At = now
        val nt = clean(t)
        val na = clean(a)
        if (nt.isEmpty() && na.isEmpty() && progress <= 0) {
            // com.tw.bt borra la canción al desconectarse el móvil.
            clearSong()
            return
        }
        if (duration >= SECS_LIMIT) msProven = true
        // Viene en ms. Solo si la duración es muy corta y nunca se ha visto una normal, son segundos.
        // La unidad se decide por la duración, nunca por el avance (los primeros 36 s se leían mal).
        val k = if (!msProven && duration in 1 until SECS_LIMIT) 1000L else 1L
        val newSong = nt != title && nt.isNotEmpty()
        title = nt
        artist = na
        durationMs = duration.coerceAtLeast(0) * k
        val pos = progress.coerceAtLeast(0) * k
        if (!newSong && lastPos >= 0) {
            if (pos > lastPos) {
                // Un salto suelto en pausa (adelantar la canción) no cuenta como sonar: hacen falta dos avances seguidos.
                moves = if (movedAt >= 0 && now - movedAt <= STILL_MS) moves + 1 else 1
                movedAt = now
                if (moves >= 2) capable = true
            }
        }
        // Al cambiar de canción el tiempo vuelve a empezar: si sonaba, sigue sonando; si estaba en pausa, sigue en pausa.
        if (newSong && moves > 0) {
            if (now - movedAt <= STILL_MS) movedAt = now else moves = 0
        }
        lastPos = pos
        posAt = now
    }

    /** Aviso 0x9F00 del microcontrolador con fuente 8. Devuelve true si trae una canción nueva (hay que pedir los datos). */
    fun onMcu(now: Long, play: Boolean, t: String?): Boolean {
        if (mcu != play) {
            mcu = play
            mcuAt = now
            if (!play) moves = 0
        }
        val nt = clean(t)
        if (nt.isEmpty() || nt == mcuTitle) return false
        mcuTitle = nt
        if (nt == title) return false
        title = nt
        artist = ""
        durationMs = 0
        lastPos = -1
        return true
    }

    fun onConnected(now: Long) {
        reset()
        baseAt = now
    }

    fun onDisconnected() = reset()

    /** Posición para la barra: avanza sola entre aviso y aviso. */
    fun position(now: Long): Long {
        if (lastPos < 0) return 0
        val p = if (playing) lastPos + (now - posAt).coerceIn(0, 5000) else lastPos
        return if (durationMs > 0) p.coerceAtMost(durationMs) else p
    }

    /** El tiempo avanzó después de [since]. */
    fun movedSince(since: Long) = movedAt > since

    /** Última posición recibida, sin estimar (-1 = no se sabe). */
    val rawPosition: Long get() = lastPos
    val sendsTime: Boolean get() = capable

    /** La unidad dice que suena, pero hace rato que com.tw.bt no manda datos (se reinició): hay que volver a pedirlos. */
    fun stale(now: Long) = mcu == true && now - lastId3At > 6000

    /** Dos veces por segundo. Dice si acaba de empezar a sonar y si lo ha hecho el usuario o el móvil solo al conectarse. */
    fun tick(now: Long): Start {
        val moving = moves >= 1 && movedAt >= 0 && now - movedAt <= STILL_MS
        val mcuOn = mcu == true
        playing = when {
            mcu == false && mcuAt >= movedAt -> false
            moves >= 2 && moving -> true
            mcuOn && moving && movedAt >= mcuAt -> true
            // Recién dado al play: se enseña ya, pero si el tiempo no avanza en unos segundos, no sonaba.
            mcuOn && now - mcuAt <= GRACE_MS -> true
            mcuOn && !knowsTime -> true
            else -> false
        }
        if (!playing) {
            startAt = -1
            if (session) {
                if (stoppedAt < 0) stoppedAt = now
                // Un hueco entre canciones no es una pausa.
                if (now - stoppedAt >= if (mcu == false) 2500 else 10_000) endSession()
            }
            return Start.NONE
        }
        if (startAt < 0) startAt = now
        if (session) {
            // Pausa y play a mano en la misma canción: empieza otra vez aunque haya sido muy rápido.
            if (stoppedAt >= 0 && mcuOn && mcuAt >= stoppedAt && sessionTitle == title) endSession()
            else {
                stoppedAt = -1
                sessionTitle = title
                return Start.NONE
            }
        }
        val confirmed = if (knowsTime || moves > 0) {
            moves >= 2 || (mcuOn && movedAt > mcuAt)
        } else {
            now - startAt >= GRACE_MS
        }
        if (!confirmed) return Start.NONE
        session = true
        stoppedAt = -1
        sessionTitle = title
        return if (startAt - baseAt < SETTLE_MS) Start.AUTO else Start.USER
    }

    private fun endSession() {
        session = false
        stoppedAt = -1
    }

    private fun clearSong() {
        title = ""
        artist = ""
        durationMs = 0
        lastPos = -1
        moves = 0
        movedAt = -1
    }

    private fun reset() {
        clearSong()
        capable = false
        mcu = null
        mcuAt = 0
        mcuTitle = ""
        playing = false
        startAt = -1
        endSession()
    }

    private fun clean(s: String?): String {
        val v = s?.trim { it <= ' ' } ?: ""
        return if (v.equals("Not Provided", true) || v.equals("unknown", true)) "" else v
    }

    companion object {
        /** Sin avanzar este tiempo = en pausa. */
        const val STILL_MS = 3000L
        const val GRACE_MS = 4000L
        /** Lo que empieza a sonar en los primeros segundos tras conectarse el móvil no lo ha pedido el usuario. */
        const val SETTLE_MS = 10_000L
        private const val SECS_LIMIT = 36_000
    }
}
