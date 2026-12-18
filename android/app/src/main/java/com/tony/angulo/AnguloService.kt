package com.tony.angulo

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.*
import android.os.*
import kotlin.math.*

/* Servicio en primer plano: sigue funcionando con Waze delante o con la pantalla apagada.
   - Micrófono: espera un silbido (Detector.java).
   - Sensor de rotación: mide el giro del coche desde el momento del silbido.
   - Avisa a 25° y 45°; suena al empezar y al terminar.
   - Ciclo: sin límite de tiempo hasta pasar los 25°; desde ese aviso, 15 s más y se apaga solo.
   - Se enciende con un silbido o un carraspeo («ejem-ejem») (también con el botón «Ángulo» de los ajustes rápidos).
   - Si en 90 s no se pasa de 25°, el ciclo termina igual. */
class AnguloService : Service(), SensorEventListener {
    companion object {
        const val CANAL = "angulo"
        const val ACT_RESET = "com.tony.angulo.RESET"
        const val ACT_STOP = "com.tony.angulo.STOP"
        const val AFTER25_MS = 15_000L   // tras el aviso de 25°, el ciclo dura 15 s más
        const val NO25_MS = 90_000L      // si en 90 s no se pasa de 25°, el ciclo termina igual
        // últimos 30 s de micrófono, para guardarlos y analizar por qué no se activó
        val ring = ShortArray(48000 * 30); @Volatile var ringPos = 0; @Volatile var ringFull = false
        @Volatile var running = false
        @Volatile var active = false
        @Volatile var angle = 0.0
        @Volatile var until = 0L
        @Volatile var hearing = 0L
        @Volatile var micOk = false
        @Volatile var sensorOk = false
        @Volatile var vol = -1
        @Volatile var pista = "di «OK vamos»"
        @Volatile var vozEstado = ""
        var instance: AnguloService? = null
        fun estadoJson(): String {
            val left = if (active && until > 0) max(0L, (until - SystemClock.elapsedRealtime() + 999) / 1000) else -1
            val hear = SystemClock.elapsedRealtime() - hearing < 300
            return """{"running":$running,"active":$active,"angle":${"%.2f".format(java.util.Locale.US, angle.coerceIn(-45.0, 45.0))},"left":$left,"hear":$hear,"mic":$micOk,"sensor":$sensorOk,"vol":$vol,"pista":"${pista}","voz":"${vozEstado.replace("\"", "'")}"}"""
        }
    }

    private lateinit var sm: SensorManager
    private var wake: PowerManager.WakeLock? = null
    private var audioThread: Thread? = null
    @Volatile private var stopAudio = false
    private val main = Handler(Looper.getMainLooper())
    lateinit var beeper: Beeper
    private val frase by lazy { FraseOk(this) { onWhistle() } }
    private lateinit var vib: Vibrator

    // giro
    private var axis = 0 // 0 = sin elegir, 1 = Y, 2 = Z
    private var lastYaw: Double? = null
    private var unwrapped = 0.0
    private var refYaw: Double? = null
    private val armed = booleanArrayOf(true, true)
    private val rot = FloatArray(9)
    private var detector: Detector? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        vib = if (Build.VERSION.SDK_INT >= 31) (getSystemService(VibratorManager::class.java)).defaultVibrator
              else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
        beeper = Beeper(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL, "Ángulo de Maniobra", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACT_RESET -> { if (running) activate(); return START_STICKY }
        }
        if (running) return START_STICKY
        val n = noti()
        if (Build.VERSION.SDK_INT >= 29) {
            var type = 0
            if (Build.VERSION.SDK_INT >= 30) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(1, n, type)
        } else startForeground(1, n)
        running = true
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "angulo:servicio").apply { acquire() }
        val s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        sensorOk = s != null
        if (s != null) sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        startAudio()
        beeper.ready()   // un «tin» al arrancar: si no se oye, el volumen multimedia está bajo
        tick()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false; active = false
        stopAudio = true
        frase.cerrar()
        try { volRx?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        sm.unregisterListener(this)
        main.removeCallbacksAndMessages(null)
        try { wake?.release() } catch (_: Exception) {}
        beeper.release()
        instance = null
        super.onDestroy()
    }

    // ---------- notificación ----------
    private fun noti(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val reset = PendingIntent.getService(this, 1, Intent(this, AnguloService::class.java).setAction(ACT_RESET), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, AnguloService::class.java).setAction(ACT_STOP), PendingIntent.FLAG_IMMUTABLE)
        val txt = when {
            active && until > 0 -> "Midiendo ${min(45, abs(angle).roundToInt())}° · se apaga en ${max(0L, (until - SystemClock.elapsedRealtime() + 999) / 1000)} s"
            active -> "Midiendo ${min(45, abs(angle).roundToInt())}° · se apaga sola 15 s después de los 25°"
            !micOk -> "Sin micrófono · usa «Poner a 0°»"
            vozEstado.startsWith("descargando") -> "Preparando «OK vamos» (${vozEstado.removePrefix("descargando ")})"
            else -> "Escuchando · $pista"
        }
        return Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Ángulo de Maniobra")
            .setContentText(txt)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Poner a 0°", reset).build())
            .addAction(Notification.Action.Builder(null, "Detener", stop).build())
            .build()
    }
    private var lastNoti = ""
    private fun refreshNoti() {
        val n = noti()
        val key = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (key == lastNoti) return
        lastNoti = key
        getSystemService(NotificationManager::class.java).notify(1, n)
    }

    private fun tick() {
        if (!running) return
        if (active && until > 0 && SystemClock.elapsedRealtime() > until) deactivate()
        if (active && until == 0L && SystemClock.elapsedRealtime() - activeAt > NO25_MS) deactivate()   // no llegó a 25°: no se queda encendida
        vol = try { val am = getSystemService(AudioManager::class.java); am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) } catch (_: Exception) { -1 }
        pista = Activacion.pista(this)
        if (Activacion.voz(this)) { frase.preparar(); vozEstado = frase.estado } else vozEstado = ""
        refreshNoti()
        main.postDelayed({ tick() }, 500)
    }

    // ---------- medir ----------
    private var activeAt = 0L
    private var quietUntil = 0L
    // un silbido enciende; otro silbido (pasados 3 s, para no cortar el mismo silbido) apaga
    private fun onWhistle() {
        main.post {
            val now = SystemClock.elapsedRealtime()
            // mientras mide, silbar o carraspear no la apaga (puedes seguir silbando); solo se apaga sola al acabar el ciclo
            if (!active && now > quietUntil) activate()
        }
    }
    fun activate() {
        main.post {
            zero(); active = true; activeAt = SystemClock.elapsedRealtime(); until = 0L
            vibrate(longArrayOf(0, 80, 60, 80))
            beeper.start()
            refreshNoti(); AnguloTile.refresh(this)
        }
    }
    fun deactivate() {
        if (!active) return
        active = false   // fin de ciclo en silencio (solo una vibración corta)
        vibrate(longArrayOf(0, 200))
        quietUntil = SystemClock.elapsedRealtime() + 3000
        refreshNoti(); AnguloTile.refresh(this)
    }
    /** botón rápido o gesto de volumen: si está midiendo, para; si no, empieza un ciclo */
    fun toggle() { main.post { if (active) deactivate() else if (SystemClock.elapsedRealtime() > quietUntil - 2500) activate() } }

    private fun zero() { axis = 0; lastYaw = null; refYaw = null; unwrapped = 0.0; angle = 0.0; armed[0] = true; armed[1] = true }

    private fun vibrate(p: LongArray) {
        try { if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createWaveform(p, -1)) } catch (_: Exception) {}
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        // columnas Y (eje largo) y Z (perpendicular a la pantalla) en coordenadas del mundo
        val y = doubleArrayOf(rot[1].toDouble(), rot[4].toDouble(), rot[7].toDouble())
        val z = doubleArrayOf(rot[2].toDouble(), rot[5].toDouble(), rot[8].toDouble())
        if (axis == 0) axis = if (abs(y[2]) < abs(z[2])) 1 else 2
        val v = if (axis == 1) y else z
        if (hypot(v[0], v[1]) < 0.2) return
        val yaw = Math.toDegrees(atan2(v[1], v[0]))
        lastYaw?.let { var d = yaw - it; if (d > 180) d -= 360; if (d < -180) d += 360; unwrapped += d }
        lastYaw = yaw
        if (refYaw == null) refYaw = unwrapped
        angle = -(unwrapped - refYaw!!)
        if (!active) return
        val a = abs(angle)
        val lv = intArrayOf(25, 45)
        for (i in 0..1) {
            if (armed[i] && a >= lv[i]) { armed[i] = false; beeper.alert(lv[i]); if (i == 0 && until == 0L) until = SystemClock.elapsedRealtime() + AFTER25_MS; vibrate(if (i == 0) longArrayOf(0, 120) else longArrayOf(0, 120, 80, 120)) }
            else if (!armed[i] && a < lv[i] - 3) armed[i] = true
        }
    }

    // ---------- volumen: bajar y subir (o subir y bajar) en menos de 1,5 s = activar / parar ----------
    private var volRx: android.content.BroadcastReceiver? = null
    private var volDir = 0; private var volT = 0L; private var volLast = 0L; private var volFixing = false
    private fun startVolume() {
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (volFixing) return
                val now = SystemClock.elapsedRealtime()
                val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                val pv = i.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
                if (v < 0 || pv < 0 || v == pv) return
                val d = if (v > pv) 1 else -1
                if (now - volLast < 120 && d == volDir) return   // la misma pulsación avisa por varios canales
                volLast = now
                if (volDir != 0 && d == -volDir && now - volT < 1500) {
                    volDir = 0; volT = 0
                    toggle()
                } else { volDir = d; volT = now }
            }
        }
        val f = android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_EXPORTED) else registerReceiver(rx, f)
            volRx = rx
        } catch (_: Exception) {}
    }

    // ---------- guardar los últimos 30 s del micrófono (WAV en Descargas) ----------
    fun guardarAudio(): String {
        val n = if (ringFull) ring.size else ringPos
        if (n < 48000) return "Aún no hay audio suficiente"
        val pcm = ShortArray(n); val p0 = if (ringFull) ringPos else 0
        for (i in 0 until n) pcm[i] = ring[(p0 + i) % ring.size]
        val bb = java.nio.ByteBuffer.allocate(44 + n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
          .putInt(48000).putInt(96000).putShort(2).putShort(16).put("data".toByteArray()).putInt(n * 2)
        for (v in pcm) bb.putShort(v)
        val name = "angulo-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".wav"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name); put(android.provider.MediaStore.Downloads.MIME_TYPE, "audio/wav")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return "No se pudo guardar"
                contentResolver.openOutputStream(uri)?.use { it.write(bb.array()) }
            } else {
                val d = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                java.io.File(d, name).writeBytes(bb.array())
            }
            "Guardado en Descargas: $name"
        } catch (e: Exception) { "No se pudo guardar: ${e.message}" }
    }

    // ---------- micrófono ----------
    private fun startAudio() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { micOk = false; return }
        stopAudio = false
        audioThread = Thread {
            val sr = 48000
            val det = Detector(sr) { if (Activacion.silbido(this)) onWhistle() }
            det.throatListener = Detector.ThroatListener { if (Activacion.carraspeo(this)) onWhistle() }   // carraspear («ejem-ejem»), si está elegido
            detector = det
            val buf = ShortArray(960); val f = FloatArray(960)
            while (!stopAudio) {
                val min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                // VOICE_RECOGNITION: sin control automático de volumen ni supresión de ruido (mejor para el silbido)
                @Suppress("MissingPermission")
                val r = try { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, 8192)) }
                        catch (e: Exception) { null }
                if (r == null || r.state != AudioRecord.STATE_INITIALIZED) { micOk = false; r?.release(); Thread.sleep(2000); continue }
                micOk = true
                try { r.startRecording() } catch (_: Exception) { r.release(); Thread.sleep(2000); continue }
                var lastSound = SystemClock.elapsedRealtime()
                var vozOn = true; var silbOn = false; var carrOn = false; var prefsT = 0L
                while (!stopAudio) {
                    val n = r.read(buf, 0, buf.size)
                    val now = SystemClock.elapsedRealtime()
                    if (now - prefsT > 1000) { prefsT = now; vozOn = Activacion.voz(this); silbOn = Activacion.silbido(this); carrOn = Activacion.carraspeo(this) }
                    if (n <= 0) { if (now - lastSound > 3000) break; Thread.sleep(20); continue }
                    var any = false
                    for (i in 0 until n) { f[i] = buf[i] / 32768f; if (buf[i].toInt() != 0) any = true }
                    // guardar en el anillo de 30 s
                    var p = ringPos
                    for (i in 0 until n) { ring[p] = buf[i]; p++; if (p == ring.size) { p = 0; ringFull = true } }
                    ringPos = p
                    if (any) lastSound = now else if (now - lastSound > 3000) break   // 3 s de ceros: otra app nos quitó el micro
                    det.pause(now < beeper.busyUntil)
                    det.feed(f, n)
                    if (vozOn && now >= beeper.busyUntil) frase.feed48k(buf, n)   // «OK vamos»
                    if ((det.lastOk && silbOn) || (det.lastThroat && carrOn) || (vozOn && now - frase.oyendo < 300)) hearing = now
                }
                try { r.stop() } catch (_: Exception) {}
                r.release()
                if (!stopAudio) { micOk = false; Thread.sleep(1500) }   // reintenta
            }
        }.apply { isDaemon = true; start() }
    }
}

/* Sonidos: se oyen por encima de Waze o la música (bajan un momento su volumen). */
class Beeper(ctx: Context) {
    private val sr = 44100
    private val am = ctx.getSystemService(AudioManager::class.java)
    // mismo canal que las indicaciones de Waze: sigue el volumen multimedia (el de «sonidos del sistema» suele estar a cero en Xiaomi)
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
    private val worker = HandlerThread("pitidos").apply { start() }
    private val h = Handler(worker.looper)

    private fun tones(vararg t: DoubleArray): ShortArray {   // t = [frecuencia, inicio s, duración s, volumen]
        val len = (t.maxOf { it[1] + it[2] } * sr).toInt() + sr / 20
        val out = FloatArray(len)
        for (x in t) {
            val s0 = (x[1] * sr).toInt(); val n = (x[2] * sr).toInt()
            for (i in 0 until n) {
                val tt = i.toDouble() / sr
                val env = min(1.0, tt / 0.015) * exp(-4.0 * tt / x[2])
                out[s0 + i] += (x[3] * env * sin(2 * PI * x[0] * tt)).toFloat()
            }
        }
        return ShortArray(len) { (max(-1f, min(1f, out[it])) * 32000).toInt().toShort() }
    }
    /* Avisos estilo «mensaje recibido»: «pops» cortos y suaves (tono que sube rápido y se apaga en ~0,1 s).
       p = [frecuencia inicial, inicio s, volumen] */
    private fun pops(vararg p: DoubleArray): ShortArray {
        val len = ((p.maxOf { it[1] } + 0.25) * sr).toInt()
        val out = FloatArray(len)
        for (x in p) {
            val s0 = (x[1] * sr).toInt(); val n = (0.16 * sr).toInt(); var ph = 0.0
            for (i in 0 until n) {
                val tt = i.toDouble() / sr
                val f = x[0] * (1.0 + 0.9 * (1 - exp(-tt / 0.012)))      // «blup»: sube casi una octava muy rápido
                ph += 2 * PI * f / sr
                val env = min(1.0, tt / 0.004) * exp(-tt / 0.045)
                out[s0 + i] += (x[2] * env * (sin(ph) + 0.18 * sin(2 * ph))).toFloat()
            }
        }
        return ShortArray(len) { (max(-1f, min(1f, out[it])) * 32000).toInt().toShort() }
    }
    // Sonidos elegidos por Tony (res/raw/sonidoN.pcm: 16 bits, 44,1 kHz, mono). 0 = «pops» sintéticos.
    companion object {
        val NOMBRES = arrayOf("Pops", "Notificación suave", "Mensaje", "Bip", "Notificación 10", "Notificación 18", "Notificación 7", "Intro", "Pop")
        private val RAW = intArrayOf(0, R.raw.sonido1, R.raw.sonido2, R.raw.sonido3, R.raw.sonido4, R.raw.sonido5, R.raw.sonido6, R.raw.sonido7, R.raw.sonido8)
        fun elegido(c: Context) = c.getSharedPreferences("ajustes", Context.MODE_PRIVATE).getInt("sonido", 1).coerceIn(0, NOMBRES.size - 1)
        fun guardar(c: Context, i: Int) = c.getSharedPreferences("ajustes", Context.MODE_PRIVATE).edit().putInt("sonido", i).apply()
    }
    private val appCtx = ctx.applicationContext
    private fun cargar(i: Int): ShortArray? = try {
        val b = appCtx.resources.openRawResource(RAW[i]).use { it.readBytes() }
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        ShortArray(bb.remaining()).also { bb.get(it) }
    } catch (_: Exception) { null }
    private fun scaled(x: ShortArray, g: Double) = ShortArray(x.size) { (x[it] * g).toInt().toShort() }
    private fun twice(x: ShortArray, gapS: Double): ShortArray {
        val off = (gapS * sr).toInt(); val out = FloatArray(off + x.size)
        for (i in x.indices) { out[i] += x[i].toFloat(); out[off + i] += x[i].toFloat() }
        return ShortArray(out.size) { max(-32000f, min(32000f, out[it])).toInt().toShort() }
    }
    private val sEnd = pops(doubleArrayOf(520.0, 0.0, 0.4))
    @Volatile private var sStart = ShortArray(0); @Volatile private var s25 = ShortArray(0); @Volatile private var s45 = ShortArray(0)
    var sonido = -1; private set
    fun usar(i: Int) {
        if (i == sonido) return
        val x = if (i > 0) cargar(i) else null
        if (x == null) {   // «pops»: 1 al empezar, 2 a 25°, 3 a 45°
            sStart = pops(doubleArrayOf(620.0, 0.0, 0.6))
            s25 = pops(doubleArrayOf(620.0, 0.0, 0.7), doubleArrayOf(780.0, 0.17, 0.7))
            s45 = pops(doubleArrayOf(780.0, 0.0, 0.7), doubleArrayOf(780.0, 0.14, 0.7), doubleArrayOf(980.0, 0.28, 0.7))
        } else {           // el sonido: más bajo al empezar, 1 vez a 25°, 2 veces a 45°
            val dur = x.size.toDouble() / sr
            sStart = scaled(x, 0.45); s25 = x; s45 = twice(x, max(0.25, min(0.7, dur * 0.8)))
        }
        sonido = i
    }
    init { usar(elegido(ctx)) }
    fun probar() = play(s25)

    @Volatile var busyUntil = 0L
    private fun play(pcm: ShortArray): Boolean {
        busyUntil = max(busyUntil, SystemClock.elapsedRealtime()) + pcm.size * 1000L / sr + 600
        return h.post { playNow(pcm) }
    }
    private fun playNow(pcm: ShortArray) {
        try {
            am.requestAudioFocus(focus)
            val tr = AudioTrack.Builder().setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
            tr.write(pcm, 0, pcm.size); tr.play()
            Thread.sleep(pcm.size * 1000L / sr + 80)
            tr.release()
            am.abandonAudioFocusRequest(focus)
        } catch (_: Exception) {}
    }
    private val sReady = pops(doubleArrayOf(560.0, 0.0, 0.35))
    fun ready() = play(sReady)
    fun start() = play(sStart)
    fun end() = play(sEnd)
    fun alert(l: Int) = play(if (l == 25) s25 else s45)
    fun release() { worker.quitSafely() }
}
