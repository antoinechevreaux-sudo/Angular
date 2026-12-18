package com.tony.angulo

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/* Qué activa la app. Por defecto, solo la frase «OK vamos»; silbido y carraspeo se pueden añadir. */
object Activacion {
    private fun p(c: Context) = c.getSharedPreferences("ajustes", Context.MODE_PRIVATE)
    fun voz(c: Context) = p(c).getBoolean("act_voz", true)
    fun silbido(c: Context) = p(c).getBoolean("act_silbido", false)
    fun carraspeo(c: Context) = p(c).getBoolean("act_carraspeo", false)
    fun poner(c: Context, nombre: String, on: Boolean) { p(c).edit().putBoolean("act_$nombre", on).apply() }
    fun json(c: Context) = """{"voz":${voz(c)},"silbido":${silbido(c)},"carraspeo":${carraspeo(c)}}"""
    /** texto corto para la notificación y la pantalla: «di «OK vamos» o silba» */
    fun pista(c: Context): String {
        val l = mutableListOf<String>()
        if (voz(c)) l += "di «OK vamos»"
        if (silbido(c)) l += "silba"
        if (carraspeo(c)) l += "carraspea"
        return if (l.isEmpty()) "usa «Poner a 0°»" else l.joinToString(", ").replace(Regex(", ([^,]+)$"), " o $1")
    }
}

/* Reconocedor de «OK vamos» sin internet (Vosk, modelo pequeño de español, ~40 MB).
   La primera vez descarga el modelo; después funciona sin conexión y sin pitidos.
   Recibe el mismo audio del micrófono que el detector de silbido (48 kHz) y lo baja a 16 kHz. */
class FraseOk(private val ctx: Context, private val onFrase: () -> Unit) {
    companion object {
        const val URL_MODELO = "https://alphacephei.com/vosk/models/vosk-model-small-es-0.42.zip"
        // variantes con las que el modelo puede oír «OK»; «vamos» suelto no activa
        val GRAMATICA = """["ok vamos", "okey vamos", "okay vamos", "o que vamos", "o key vamos", "vamos", "ok", "okey", "[unk]"]"""
        private val ANTES = setOf("ok", "okey", "okay", "oquei", "key", "que", "quey")
        fun coincide(texto: String): Boolean {
            val w = texto.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
            for (i in 1 until w.size) if (w[i] == "vamos" && w[i - 1] in ANTES) return true
            return false
        }
    }
    @Volatile var estado = "sin preparar"
        private set
    @Volatile private var rec: Recognizer? = null
    @Volatile var oyendo = 0L   // última vez que oyó algo con palabras
        private set
    private var model: Model? = null
    private val buf16 = ShortArray(400)
    private var lastPartial = 0L
    private var cooldownUntil = 0L

    fun preparar() {
        if (estado == "lista" || estado.startsWith("descargando") || estado == "cargando") return
        Thread {
            try {
                val dir = File(ctx.filesDir, "voz-es")
                if (!File(dir, "listo").exists()) { descargar(dir) }
                estado = "cargando"
                val m = Model(dir.absolutePath)
                model = m
                rec = Recognizer(m, 16000f, GRAMATICA)
                estado = "lista"
            } catch (e: Throwable) {
                estado = "error: " + (e.message ?: e.javaClass.simpleName)
            }
        }.apply { isDaemon = true; start() }
    }

    private fun descargar(dir: File) {
        estado = "descargando 0%"
        dir.deleteRecursively(); dir.mkdirs()
        val zip = File(ctx.cacheDir, "voz-es.zip")
        val c = URL(URL_MODELO).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 30000; c.instanceFollowRedirects = true
        val total = c.contentLengthLong
        c.inputStream.use { inp ->
            zip.outputStream().use { out ->
                val b = ByteArray(64 * 1024); var n: Int; var got = 0L; var lastPct = -1
                while (inp.read(b).also { n = it } > 0) {
                    out.write(b, 0, n); got += n
                    if (total > 0) { val pct = (got * 100 / total).toInt(); if (pct != lastPct) { lastPct = pct; estado = "descargando $pct%" } }
                }
            }
        }
        estado = "descomprimiendo"
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            var e = z.nextEntry
            while (e != null) {
                // quita la carpeta de arriba (vosk-model-small-es-0.42/…)
                val rel = e.name.substringAfter('/', "")
                if (rel.isNotEmpty()) {
                    val f = File(dir, rel)
                    if (!f.canonicalPath.startsWith(dir.canonicalPath)) throw SecurityException("zip no válido")
                    if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } }
                }
                e = z.nextEntry
            }
        }
        zip.delete()
        File(dir, "listo").writeText("ok")
    }

    /** audio a 48 kHz (mono, 16 bits) */
    fun feed48k(b: ShortArray, n: Int) {
        val r = rec ?: return
        var m = 0
        var i = 0
        while (i + 2 < n && m < buf16.size) { buf16[m++] = ((b[i] + b[i + 1] + b[i + 2]) / 3).toShort(); i += 3 }
        val now = SystemClock.elapsedRealtime()
        val fin = r.acceptWaveForm(buf16, m)
        if (fin) { revisar(r.result, now, true) }
        else if (now - lastPartial > 250) { lastPartial = now; revisar(r.partialResult, now, false) }
    }

    private fun revisar(json: String, now: Long, fin: Boolean) {
        val t = try { JSONObject(json).optString(if (fin) "text" else "partial") } catch (_: Exception) { "" }
        if (t.isNotBlank() && t != "[unk]") oyendo = now
        if (now < cooldownUntil) return
        if (coincide(t)) {
            cooldownUntil = now + 3000
            rec?.reset()
            onFrase()
        }
    }

    /** suelta el modelo (espera un poco por si el hilo del micrófono aún lo está usando) */
    fun cerrar() {
        val r = rec; val m = model; rec = null; model = null; estado = "sin preparar"
        Thread { Thread.sleep(500); try { r?.close() } catch (_: Throwable) {}; try { m?.close() } catch (_: Throwable) {} }.start()
    }
}
