package com.tony.angulo

import android.content.Context

/* Qué activa la app: silbido, carraspeo o los dos (se elige en la app). */
object Activacion {
    private fun p(c: Context) = c.getSharedPreferences("ajustes", Context.MODE_PRIVATE)
    fun silbido(c: Context) = p(c).getBoolean("act2_silbido", true)
    fun carraspeo(c: Context) = p(c).getBoolean("act2_carraspeo", true)
    fun poner(c: Context, nombre: String, on: Boolean) { p(c).edit().putBoolean("act2_$nombre", on).apply() }
    fun json(c: Context) = """{"silbido":${silbido(c)},"carraspeo":${carraspeo(c)}}"""
    /** texto corto para la notificación y la pantalla */
    fun pista(c: Context): String {
        val l = mutableListOf<String>()
        if (silbido(c)) l += "silba"
        if (carraspeo(c)) l += "carraspea"
        return if (l.isEmpty()) "usa «Poner a 0°»" else l.joinToString(" o ")
    }
}
