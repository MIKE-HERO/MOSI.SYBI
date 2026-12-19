package com.sybi.mosi

import android.util.Log
import java.io.DataOutputStream
import java.util.concurrent.Executors

/**
 * Optimizador de recursos del sistema mediante privilegios root (su) para quioscos médicos (Rockchip RK3288, Android 7.1.2).
 *
 * Dedica todos los recursos de CPU, memoria y prioridad de procesos a la videollamada de telemedicina
 * ejecutada en Firefox Custom Tabs (org.mozilla.firefox).
 */
object TelemedicineOptimizer {
    private const val TAG = "TelemedicineOptimizer"

    /**
     * Aplica optimizaciones de alto rendimiento al iniciar la teleconsulta:
     * 1. Cambia el gobernador de CPU a 'performance' en todos los núcleos del RK3288.
     * 2. Eleva la prioridad (niceness) de la app MOSI de inmediato.
     * 3. Programa la priorización de Firefox 2 segundos después para dar tiempo a que sus procesos nazcan.
     *
     * NOTA: Se removió `drop_caches = 3` del arranque porque vaciar la caché justo cuando Firefox abre
     * saturaba la memoria flash eMMC con lecturas frías de librerías nativas (.so), congelando WebRTC.
     */
    fun optimizarParaTelemedicina() {
        Log.d(TAG, "🚀 [OPTIMIZADOR] Aplicando optimizaciones de sistema para telemedicina...")
        val immediateCommands = mutableListOf<String>()

        // 1. Fijar gobernador de CPU a 'performance' en todos los núcleos disponibles (RK3288 tiene 4 núcleos: cpu0 a cpu3)
        immediateCommands.add("echo performance > /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor")
        immediateCommands.add("echo performance > /sys/devices/system/cpu/cpu1/cpufreq/scaling_governor")
        immediateCommands.add("echo performance > /sys/devices/system/cpu/cpu2/cpufreq/scaling_governor")
        immediateCommands.add("echo performance > /sys/devices/system/cpu/cpu3/cpufreq/scaling_governor")
        // Alternativa comodín si la ruta varía
        immediateCommands.add("for g in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do echo performance > \$g; done")

        // 2. Priorizar proceso MOSI inmediatamente
        immediateCommands.add("for pid in \$(pgrep com.sybi.mosi); do renice -n -10 -p \$pid; done")

        ejecutarComandosRoot(immediateCommands)

        // 3. Priorizar Firefox 2 segundos después de lanzar CustomTabs, cuando el proceso ya fue creado por Android
        ejecutor.execute {
            try {
                Thread.sleep(2000L)
                val firefoxCommands = listOf(
                    "for pid in \$(pgrep org.mozilla.firefox); do renice -n -15 -p \$pid; done"
                )
                ejecutarComandosRootBloqueante(firefoxCommands)
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ Error en priorización diferida de Firefox: ${e.message}")
            }
        }
    }

    /**
     * Restaura el estado normal del sistema al finalizar la teleconsulta:
     * 1. Restaura el gobernador de CPU a 'interactive'.
     */
    fun restaurarEstadoNormal() {
        Log.d(TAG, "🔄 [OPTIMIZADOR] Restaurando estado normal del sistema...")
        val commands = mutableListOf<String>()

        // Restaurar gobernador de CPU a 'interactive'
        commands.add("echo interactive > /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor")
        commands.add("echo interactive > /sys/devices/system/cpu/cpu1/cpufreq/scaling_governor")
        commands.add("echo interactive > /sys/devices/system/cpu/cpu2/cpufreq/scaling_governor")
        commands.add("echo interactive > /sys/devices/system/cpu/cpu3/cpufreq/scaling_governor")
        commands.add("for g in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do echo interactive > \$g; done")

        ejecutarComandosRoot(commands)
    }

    /**
     * Un solo hilo para todos los comandos root, y NUNCA el principal.
     *
     * Estas llamadas abren un shell `su` y se quedan en `waitFor()`. Hacerlo desde el hilo de la
     * interfaz congela la pantalla todo lo que tarde el demonio de root en responder, que en un
     * RK3288 no es inmediato; al terminar la consulta se hacia ademas dos veces seguidas (una en
     * irAInicio y otra en onDestroy), justo en el instante de volver a la pantalla de inicio.
     *
     * Un unico hilo las serializa, asi que dos restauraciones seguidas no abren dos shells a la
     * vez y el orden entre optimizar y restaurar se mantiene.
     */
    private val ejecutor = Executors.newSingleThreadExecutor { tarea ->
        Thread(tarea, "TelemedicineOptimizer").apply { isDaemon = true }
    }

    private fun ejecutarComandosRoot(commands: List<String>) {
        ejecutor.execute { ejecutarComandosRootBloqueante(commands) }
    }

    private fun ejecutarComandosRootBloqueante(commands: List<String>) {
        try {
            val process = Runtime.getRuntime().exec("su")
            val outputStream = DataOutputStream(process.outputStream)
            for (cmd in commands) {
                outputStream.writeBytes("$cmd\n")
                outputStream.flush()
            }
            outputStream.writeBytes("exit\n")
            outputStream.flush()
            val exitCode = process.waitFor()
            Log.d(TAG, "✅ Comandos root ejecutados con exitCode: $exitCode")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ No se pudieron ejecutar comandos root (¿dispositivo sin root o permiso denegado?): ${e.message}")
        }
    }
}
