package com.sybi.mosi

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Adorno de temporada: figuras que caen de arriba abajo sobre la pantalla de
 * inicio y de reposo. Que figura y que colores lo dice [Temporada], y quien
 * elige la temporada es el panel, por cabina.
 *
 * Hermana de [ShineSweepView] y con la misma disciplina, por los mismos motivos:
 * puramente decorativa, nunca intercepta toques, y se arranca y se para desde
 * onResume/onPause de la pantalla.
 *
 * Tres decisiones que conviene no deshacer:
 *
 *  - **Pocas particulas.** Veinte y pico, no cientos. Estas cabinas son tablets
 *    con Android 7.1 y durante la jornada hacen teleconsulta por WebRTC y hablan
 *    con cuatro puertos serie. Un adorno no puede competir por CPU con el video.
 *
 *  - **Cero reservas de memoria dentro de [onDraw].** Los arreglos y el [Path]
 *    del corazon se crean una vez. Reservar en cada fotograma a 60 fps dispara
 *    al recolector y la pantalla empieza a dar tirones.
 *
 *  - **Se para sola al desengancharse de la ventana.** Si no, una pantalla que
 *    pasa a segundo plano dejaria el animador girando y la cabina gastando bateria
 *    y CPU por algo que nadie esta viendo.
 *
 * Uso: anadirla como ultimo hijo del layout (asi queda por encima) y llamar
 * [aplicar] cuando cambie la temporada, [iniciar] en onResume y [detener] en
 * onPause.
 */
class TemporadaView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Tope duro. Aunque una temporada pida mas, de aqui no pasa. */
    private val maximo = 32

    /** Ida y vuelta completa del tinte, en segundos. Lento a proposito. */
    private val periodoTinte = 18f

    // Estado de cada particula, en arreglos paralelos para no reservar objetos.
    private val x = FloatArray(maximo)
    private val y = FloatArray(maximo)          // 0..1 del alto, para no depender del tamano
    private val tam = FloatArray(maximo)
    private val velocidad = FloatArray(maximo)  // fraccion de pantalla por segundo
    private val deriva = FloatArray(maximo)     // vaiven horizontal
    private val fase = FloatArray(maximo)
    private val giro = FloatArray(maximo)
    private val color = IntArray(maximo)

    private var activas = 0
    private var temporada = Temporada.NINGUNA.visual()

    /* ===== PIROTECNIA (2026-12-28) ==========================================
     *
     * Vive en sus PROPIOS arreglos y no reusa los de la caida, porque no tiene
     * nada que ver: una pareja de cohetes no es una particula que cae, es una
     * maquina de dos estados (SUBE, ESTALLA) que al cambiar de estado crea
     * veinte chispas.
     *
     * El encuentro se decide AL NACER y los cohetes se interpolan hacia el.
     * Hacerlos subir de verdad y DETECTAR el choque es fragil: un fallo de
     * deteccion -- y con pasos de tiempo variables los hay -- deja dos cohetes
     * saliendose de la pantalla sin estallar nunca. Asi el encuentro es seguro
     * por construccion.
     */
    private val maxCohetes = 3
    private val chispasPorCohete = 36

    private val cohVivo = BooleanArray(maxCohetes)
    private val cohOx = FloatArray(maxCohetes)      // por donde sale, abajo
    private val cohEx = FloatArray(maxCohetes)      // donde estalla
    private val cohEy = FloatArray(maxCohetes)
    private val cohT = FloatArray(maxCohetes)       // 0..1 de la subida; negativo = aun no sale
    private val cohDur = FloatArray(maxCohetes)
    private val cohEstalla = BooleanArray(maxCohetes)
    private val cohCol = IntArray(maxCohetes)

    private val chAng = FloatArray(maxCohetes * chispasPorCohete)
    private val chVel = FloatArray(maxCohetes * chispasPorCohete)   // radio maximo, en fraccion del ALTO
    private val chT = FloatArray(maxCohetes * chispasPorCohete)
    private val chVida = FloatArray(maxCohetes * chispasPorCohete)
    private val chTam = FloatArray(maxCohetes * chispasPorCohete)
    private val chCol = IntArray(maxCohetes * chispasPorCohete)

    /** Lo que falta para la proxima tanda, en segundos. */
    private var esperaTanda = 0f

    /**
     * Avisa del color de tinte que toca al fondo, OPACO. 0 significa "esta
     * temporada no tinta nada: haz lo de siempre".
     *
     * Aqui no se pinta el fondo: esta vista no sabe que imagen hay debajo ni
     * cuanto tinte aguanta. Solo dice el color; la fuerza la pone quien lo
     * recibe.
     */
    var alTintar: ((Int) -> Unit)? = null

    private var faseTinte = 0f
    private var ultimoTinte = Int.MIN_VALUE

    private val pincel = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corazon = Path()
    // Reutilizables para figuras con curvas o recortes; nunca se reservan en onDraw.
    private val formaTmp = Path()
    private val formaBite = Path()
    private var animador: ValueAnimator? = null
    private var ultimoNanos = 0L
    private val azar = Random(System.nanoTime())

    init {
        // Decorativa: que no se coma un toque destinado a un boton de abajo.
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
        construirCorazon()
    }

    /**
     * Cambia la temporada. Si es la misma no rehace nada: el latido pasa casi
     * 3,000 veces al dia y casi siempre dice lo mismo.
     */
    fun aplicar(nueva: TemporadaVisual) {
        if (nueva.firma == temporada.firma) return
        temporada = nueva
        activas = when {
            nueva.cuantas <= 0 || nueva.colores.isEmpty() -> 0
            nueva.motor == Temporada.Motor.PIROTECNIA -> minOf(nueva.cuantas, maxCohetes)
            else -> minOf(nueva.cuantas, maximo)
        }
        if (nueva.motor == Temporada.Motor.PIROTECNIA) {
            for (i in 0 until maxCohetes) { cohVivo[i] = false; cohEstalla[i] = false }
            // La primera tanda sale enseguida; las siguientes guardan su espera.
            esperaTanda = 0.4f
        } else {
            for (i in 0 until activas) sembrar(i, desdeArriba = false)
        }
        visibility = if (activas == 0) GONE else VISIBLE
        if (activas == 0) detener() else if (isAttachedToWindow) iniciar()
        // Sin esto el tinte nuevo no se veria hasta el siguiente fotograma del
        // animador, y si la temporada es NINGUNA no habria animador que lo
        // devolviera a su sitio.
        faseTinte = 0f
        ultimoTinte = Int.MIN_VALUE
        emitirTinte()
        invalidate()
    }

    /** Arranca la animacion. Llamarlo dos veces no crea dos animadores. */
    fun iniciar() {
        if (activas == 0 || animador != null) return
        ultimoNanos = 0L
        animador = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { avanzar() }
            start()
        }
    }

    fun detener() {
        animador?.cancel()
        animador = null
    }

    override fun onDetachedFromWindow() {
        // Lo primero, antes de que super se lleve la vista: un animador vivo sobre
        // una vista desenganchada es CPU quemada sin que nadie lo vea.
        detener()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) iniciar() else detener()
    }

    /**
     * Avanza el tiempo. Se mide el transcurrido de verdad en lugar de suponer un
     * paso fijo: si la cabina se atasca un momento -- y se atasca, porque comparte
     * el equipo con el video -- un paso fijo haria que las figuras se arrastraran
     * a camara lenta en vez de seguir cayendo a su ritmo.
     */
    private fun avanzar() {
        val ahora = System.nanoTime()
        if (ultimoNanos == 0L) { ultimoNanos = ahora; return }
        var dt = (ahora - ultimoNanos) / 1_000_000_000f
        ultimoNanos = ahora
        // Tras una pausa larga el salto seria enorme y las figuras darian un
        // brinco; se recorta a un paso razonable.
        if (dt > 0.1f) dt = 0.1f

        when (temporada.motor) {
            Temporada.Motor.PIROTECNIA -> avanzarPirotecnia(dt)

            Temporada.Motor.DERIVA -> for (i in 0 until activas) {
                // La hoja cruza de lado; el vaiven va en vertical, que es lo que
                // la hace parecer llevada por el aire y no arrastrada por el suelo.
                x[i] += velocidad[i] * dt
                fase[i] += dt
                giro[i] += dt * 55f
                if (x[i] > 1.12f) sembrar(i, desdeArriba = true)
            }

            Temporada.Motor.CAIDA -> for (i in 0 until activas) {
                y[i] += velocidad[i] * dt
                fase[i] += dt
                giro[i] += dt * 40f
                if (y[i] > 1.1f) sembrar(i, desdeArriba = true)
            }
        }
        faseTinte += dt
        if (faseTinte >= periodoTinte) faseTinte -= periodoTinte
        emitirTinte()

        postInvalidateOnAnimation()
    }

    /**
     * Mezcla los dos colores de la temporada con una curva de coseno: entra y
     * sale sin tirones, y no hay un instante en que el color "salte" al
     * reiniciarse el ciclo.
     *
     * Solo avisa cuando el color cambia de verdad. Un tinte lento repite el
     * mismo entero muchos fotogramas seguidos, y repintar el fondo entero para
     * dejarlo igual no es gratis en una tablet de 2017.
     */
    private fun emitirTinte() {
        val t = temporada
        val color = if (t.tinteA == 0 && t.tinteB == 0) {
            0
        } else {
            val f = (1f - cos(faseTinte / periodoTinte * 2f * Math.PI.toFloat())) / 2f
            Color.rgb(
                mezclar(Color.red(t.tinteA), Color.red(t.tinteB), f),
                mezclar(Color.green(t.tinteA), Color.green(t.tinteB), f),
                mezclar(Color.blue(t.tinteA), Color.blue(t.tinteB), f)
            )
        }
        if (color == ultimoTinte) return
        ultimoTinte = color
        alTintar?.invoke(color)
    }

    private fun mezclar(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).toInt()

    /**
     * Repite el aviso del tinte aunque el color no haya cambiado.
     *
     * Hace falta al volver a primer plano: puede que entretanto hayan cambiado
     * el fondo de la cabina en Ajustes, y quien pinta el tinte decide la fuerza
     * segun ese fondo. Sin repetir el aviso se quedaria la de antes.
     */
    fun reemitirTinte() {
        ultimoTinte = Int.MIN_VALUE
        emitirTinte()
    }

    /** Coloca una particula. Al arrancar se reparten por toda la pantalla; luego nacen arriba. */
    private fun sembrar(i: Int, desdeArriba: Boolean) {
        val t = temporada
        if (t.colores.isEmpty()) return
        if (t.motor == Temporada.Motor.DERIVA) {
            // Entra por la izquierda y se reparte por todo el alto. 'desdeArriba'
            // aqui significa "vuelve a entrar", que en deriva es por el lado.
            x[i] = if (desdeArriba) -0.10f - azar.nextFloat() * 0.14f else azar.nextFloat()
            y[i] = azar.nextFloat()
        } else {
            x[i] = azar.nextFloat()
            y[i] = if (desdeArriba) -0.08f - azar.nextFloat() * 0.12f else azar.nextFloat()
        }
        tam[i] = 0.4f + azar.nextFloat() * 0.6f
        val segundos = t.caidaMin + azar.nextFloat() * (t.caidaMax - t.caidaMin)
        velocidad[i] = 1f / segundos
        deriva[i] = 0.004f + azar.nextFloat() * 0.014f
        fase[i] = azar.nextFloat() * 6.28f
        giro[i] = azar.nextFloat() * 360f
        color[i] = t.colores[azar.nextInt(t.colores.size)]
    }

    override fun onDraw(canvas: Canvas) {
        if (activas == 0) return
        val an = width.toFloat()
        val al = height.toFloat()
        if (an <= 0f || al <= 0f) return

        // El tamano se saca del ancho para que una figura se vea igual de grande
        // en una pantalla de 7 pulgadas y en una de 10.
        val base = an * 0.012f

        if (temporada.motor == Temporada.Motor.PIROTECNIA) {
            dibujarPirotecnia(canvas, an, al, base)
            return
        }

        val enDeriva = temporada.motor == Temporada.Motor.DERIVA

        for (i in 0 until activas) {
            // En deriva el vaiven va en VERTICAL y el recorrido en horizontal;
            // en caida, al reves. El descarte de lo que no se ve sigue la misma
            // regla, sobre el eje que toque.
            val cx: Float
            val cy: Float
            if (enDeriva) {
                cx = x[i] * an
                if (cx < -base * 6f || cx > an + base * 6f) continue
                cy = y[i] * al + sin(fase[i].toDouble()).toFloat() * deriva[i] * al * 2.5f
            } else {
                cy = y[i] * al
                if (cy < -base * 4f || cy > al + base * 4f) continue
                // El vaiven va en el dibujo y no en la posicion guardada: asi una
                // figura nunca se escapa por el lado de la pantalla.
                cx = x[i] * an + sin(fase[i].toDouble()).toFloat() * deriva[i] * an
            }
            val r = base * tam[i]

            pincel.color = color[i]
            // Semitransparente siempre: el adorno no debe tapar lo que se lee.
            pincel.alpha = (120 + (tam[i] * 90f).toInt()).coerceAtMost(220)

            when (temporada.figura) {
                Temporada.Figura.COPO -> dibujarCopo(canvas, cx, cy, r)
                Temporada.Figura.PETALO -> dibujarPetalo(canvas, cx, cy, r, giro[i])
                Temporada.Figura.CONFETI -> dibujarConfeti(canvas, cx, cy, r, giro[i])
                Temporada.Figura.CORAZON -> dibujarCorazon(canvas, cx, cy, r, giro[i])
                Temporada.Figura.DESTELLO -> dibujarDestello(canvas, cx, cy, r, fase[i])
                // La hoja va mas grande que el resto: un copo es una estrella de
                // lineas y se lee pequeno, pero una hoja es una silueta llena y a
                // ese tamano se veria como una mota de polvo. Comprobado a ojo
                // sobre el render antes de escribir esto.
                Temporada.Figura.HOJA -> dibujarHoja(canvas, cx, cy, r * 3.2f, giro[i])
                Temporada.Figura.HOJA_SECA -> dibujarHojaSeca(canvas, cx, cy, r * 3.2f, giro[i])
                Temporada.Figura.FLOR -> dibujarFlor(canvas, cx, cy, r, giro[i])
                Temporada.Figura.SOL -> dibujarSol(canvas, cx, cy, r, fase[i])
                Temporada.Figura.CAMPANA -> dibujarCampana(canvas, cx, cy, r * 1.3f, giro[i])
                Temporada.Figura.MUERDAGO -> dibujarMuerdago(canvas, cx, cy, r * 1.4f, giro[i])
                Temporada.Figura.ESTRELLA -> dibujarEstrella(canvas, cx, cy, r * 1.2f, giro[i])
                Temporada.Figura.LUNA -> dibujarLuna(canvas, cx, cy, r * 1.1f)
                Temporada.Figura.GOTA -> dibujarGota(canvas, cx, cy, r * 1.1f)
                Temporada.Figura.CALAVERA -> dibujarCalavera(canvas, cx, cy, r * 1.5f, giro[i])
                Temporada.Figura.CALABAZA -> dibujarCalabaza(canvas, cx, cy, r * 1.6f, giro[i])
                Temporada.Figura.TREBOL -> dibujarTrebol(canvas, cx, cy, r * 1.3f, giro[i])
                Temporada.Figura.MARIPOSA -> dibujarMariposa(canvas, cx, cy, r * 2.2f, giro[i])
                Temporada.Figura.REGALO -> dibujarRegalo(canvas, cx, cy, r * 1.4f, giro[i])
                Temporada.Figura.BASTON -> dibujarBaston(canvas, cx, cy, r * 2.0f, giro[i])
            }
        }
    }

    private fun dibujarCopo(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.22f).coerceAtLeast(1f)
        // Tres rectas cruzadas: seis puntas, que es lo que lee el ojo como copo
        // sin pagar un dibujo caro por particula.
        var k = 0
        while (k < 3) {
            val ang = Math.toRadians((k * 60).toDouble())
            val dx = cos(ang).toFloat() * r
            val dy = sin(ang).toFloat() * r
            canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, pincel)
            k++
        }
        pincel.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, r * 0.18f, pincel)
    }

    private fun dibujarPetalo(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        pincel.style = Paint.Style.FILL
        canvas.save()
        canvas.rotate(grados, cx, cy)
        canvas.drawOval(cx - r, cy - r * 0.55f, cx + r, cy + r * 0.55f, pincel)
        canvas.restore()
    }

    private fun dibujarConfeti(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        pincel.style = Paint.Style.FILL
        canvas.save()
        canvas.rotate(grados, cx, cy)
        canvas.drawRect(cx - r * 0.8f, cy - r * 0.35f, cx + r * 0.8f, cy + r * 0.35f, pincel)
        canvas.restore()
    }

    private fun dibujarCorazon(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        pincel.style = Paint.Style.FILL
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados * 0.25f)
        canvas.scale(r, r)
        canvas.drawPath(corazon, pincel)
        canvas.restore()
    }

    private fun dibujarDestello(canvas: Canvas, cx: Float, cy: Float, r: Float, fase: Float) {
        // El destello parpadea: es lo que lo distingue de un confeti redondo.
        val brillo = 0.55f + 0.45f * sin(fase.toDouble() * 2.0).toFloat()
        val alphaPrevio = pincel.alpha
        pincel.alpha = (alphaPrevio * brillo).toInt().coerceIn(30, 255)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.3f).coerceAtLeast(1f)
        canvas.drawLine(cx - r, cy, cx + r, cy, pincel)
        canvas.drawLine(cx, cy - r, cx, cy + r, pincel)
        pincel.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, r * 0.25f, pincel)
        pincel.alpha = alphaPrevio
    }

    /**
     * La hoja: un ovalo con punta y un nervio marcado.
     *
     * Se dibuja con el Path del petalo mas una linea, en vez de un Path propio:
     * a los tamanos a los que cruza -- unos 20 px -- un contorno mas elaborado no
     * se distingue, y cada Path nuevo es memoria que esta vista evita a proposito.
     */
    private fun dibujarHoja(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.rotate(grados, cx, cy)
        pincel.style = Paint.Style.FILL
        canvas.drawOval(cx - r, cy - r * 0.48f, cx + r, cy + r * 0.48f, pincel)
        // El nervio: lo que la distingue de un petalo.
        val alphaPrevio = pincel.alpha
        pincel.alpha = (alphaPrevio * 0.45f).toInt().coerceIn(20, 255)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.13f).coerceAtLeast(1f)
        canvas.drawLine(cx - r * 0.85f, cy, cx + r * 0.85f, cy, pincel)
        pincel.alpha = alphaPrevio
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /* ===== FIGURAS PORTADAS DEL BANCO (1:1 con el motor de temporadas) =======
     * Geometria calcada del banco de pruebas para que lo que el admin ve al
     * disenar sea lo que la cabina pinta. No cambiar una sin cambiar la otra. */

    /** El muerdago: dos hojas en V y un racimo de bayas. Port fiel del banco. */
    private fun dibujarMuerdago(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados)
        pincel.style = Paint.Style.FILL
        canvas.save(); canvas.rotate(Math.toDegrees(-0.5).toFloat())
        canvas.drawOval(-r * 0.4f - r * 0.7f, -r * 0.3f, -r * 0.4f + r * 0.7f, r * 0.3f, pincel)
        canvas.restore()
        canvas.save(); canvas.rotate(Math.toDegrees(0.5).toFloat())
        canvas.drawOval(r * 0.4f - r * 0.7f, -r * 0.3f, r * 0.4f + r * 0.7f, r * 0.3f, pincel)
        canvas.restore()
        val a0 = pincel.alpha
        pincel.alpha = (a0 + 38).coerceAtMost(255)
        for (dx in floatArrayOf(-r * 0.18f, r * 0.18f, 0f)) canvas.drawCircle(dx, r * 0.35f, r * 0.16f, pincel)
        pincel.alpha = a0
        canvas.restore()
    }

    /** Hoja seca: silueta con punta y leve curva (la hoja del banco, seca=true). */
    private fun dibujarHojaSeca(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados)
        pincel.style = Paint.Style.FILL
        formaTmp.reset()
        formaTmp.moveTo(-r, 0f)
        formaTmp.quadTo(-r * 0.2f, -r * 0.6f, r, 0f)
        formaTmp.quadTo(-r * 0.2f, r * 0.5f, -r, 0f)
        formaTmp.close()
        canvas.drawPath(formaTmp, pincel)
        val a0 = pincel.alpha
        pincel.alpha = (a0 * 0.45f).toInt().coerceIn(20, 255)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.13f).coerceAtLeast(1f)
        canvas.drawLine(-r * 0.85f, 0f, r * 0.85f, 0f, pincel)
        pincel.alpha = a0
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /** Flor de cinco petalos con corazon. */
    private fun dibujarFlor(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        pincel.style = Paint.Style.FILL
        val g = Math.toRadians(grados.toDouble())
        for (k in 0 until 5) {
            val a = g + k * (Math.PI * 2.0 / 5.0)
            val px = cx + cos(a).toFloat() * r * 0.7f
            val py = cy + sin(a).toFloat() * r * 0.7f
            canvas.save()
            canvas.translate(px, py)
            canvas.rotate(Math.toDegrees(a).toFloat())
            canvas.drawOval(-r * 0.6f, -r * 0.34f, r * 0.6f, r * 0.34f, pincel)
            canvas.restore()
        }
        val a0 = pincel.alpha
        pincel.alpha = (a0 + 50).coerceAtMost(255)
        canvas.drawCircle(cx, cy, r * 0.34f, pincel)
        pincel.alpha = a0
    }

    /** Sol: ocho rayos que giran con la fase y un disco central. */
    private fun dibujarSol(canvas: Canvas, cx: Float, cy: Float, r: Float, fase: Float) {
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.16f).coerceAtLeast(1f)
        pincel.strokeCap = Paint.Cap.ROUND
        for (k in 0 until 8) {
            val a = fase.toDouble() * 0.6 + k * (Math.PI / 4.0)
            canvas.drawLine(
                cx + cos(a).toFloat() * r * 0.9f, cy + sin(a).toFloat() * r * 0.9f,
                cx + cos(a).toFloat() * r * 1.4f, cy + sin(a).toFloat() * r * 1.4f, pincel
            )
        }
        pincel.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, r * 0.7f, pincel)
    }

    /** Campana con badajo y argolla. */
    private fun dibujarCampana(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados)
        pincel.style = Paint.Style.FILL
        formaTmp.reset()
        formaTmp.moveTo(-r * 0.75f, r * 0.6f)
        formaTmp.quadTo(-r * 0.75f, -r * 0.7f, 0f, -r * 0.8f)
        formaTmp.quadTo(r * 0.75f, -r * 0.7f, r * 0.75f, r * 0.6f)
        formaTmp.close()
        canvas.drawPath(formaTmp, pincel)
        canvas.drawRect(-r * 0.9f, r * 0.6f, r * 0.9f, r * 0.78f, pincel)
        canvas.drawCircle(0f, r * 0.95f, r * 0.2f, pincel)
        canvas.drawCircle(0f, -r * 0.85f, r * 0.14f, pincel)
        canvas.restore()
    }

    /** Estrella de cinco puntas. */
    private fun dibujarEstrella(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados)
        pincel.style = Paint.Style.FILL
        formaTmp.reset()
        for (k in 0 until 10) {
            val rad = if (k % 2 == 0) r else r * 0.45f
            val a = k * (Math.PI / 5.0) - Math.PI / 2.0
            val px = (cos(a) * rad).toFloat()
            val py = (sin(a) * rad).toFloat()
            if (k == 0) formaTmp.moveTo(px, py) else formaTmp.lineTo(px, py)
        }
        formaTmp.close()
        canvas.drawPath(formaTmp, pincel)
        canvas.restore()
    }

    /** Luna en cuarto: un disco al que se le recorta otro desplazado. */
    private fun dibujarLuna(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        pincel.style = Paint.Style.FILL
        formaTmp.reset()
        formaTmp.addCircle(0f, 0f, r, Path.Direction.CW)
        formaBite.reset()
        formaBite.addCircle(r * 0.45f, -r * 0.2f, r * 0.85f, Path.Direction.CW)
        formaTmp.op(formaBite, Path.Op.DIFFERENCE)
        canvas.save()
        canvas.translate(cx, cy)
        canvas.drawPath(formaTmp, pincel)
        canvas.restore()
    }

    /** Gota de agua. */
    private fun dibujarGota(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        pincel.style = Paint.Style.FILL
        formaTmp.reset()
        formaTmp.moveTo(cx, cy - r * 1.2f)
        formaTmp.quadTo(cx + r, cy, cx, cy + r)
        formaTmp.quadTo(cx - r, cy, cx, cy - r * 1.2f)
        formaTmp.close()
        canvas.drawPath(formaTmp, pincel)
    }

    /* ===== FIGURAS NUEVAS (31-dic-2026) ======================================
     * Disenadas aqui; su gemela JS se agrega al banco para conservar el 1:1. */

    /** Calavera estilo catrina: craneo con ojos y nariz recortados y dientes. */
    private fun dibujarCalavera(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados * 0.15f)
        pincel.style = Paint.Style.FILL
        formaTmp.reset()
        formaTmp.addCircle(0f, -r * 0.1f, r, Path.Direction.CW)
        formaTmp.addRoundRect(-r * 0.6f, r * 0.5f, r * 0.6f, r * 1.05f, r * 0.3f, r * 0.3f, Path.Direction.CW)
        formaBite.reset()
        formaBite.addCircle(-r * 0.42f, -r * 0.15f, r * 0.3f, Path.Direction.CW)
        formaBite.addCircle(r * 0.42f, -r * 0.15f, r * 0.3f, Path.Direction.CW)
        formaBite.moveTo(0f, r * 0.1f)
        formaBite.lineTo(-r * 0.16f, r * 0.42f)
        formaBite.lineTo(r * 0.16f, r * 0.42f)
        formaBite.close()
        formaTmp.op(formaBite, Path.Op.DIFFERENCE)
        canvas.drawPath(formaTmp, pincel)
        val a0 = pincel.alpha
        pincel.alpha = (a0 * 0.4f).toInt().coerceIn(20, 255)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.08f).coerceAtLeast(1f)
        var tx = -r * 0.3f
        while (tx <= r * 0.31f) {
            canvas.drawLine(tx, r * 0.55f, tx, r * 1.0f, pincel)
            tx += r * 0.3f
        }
        pincel.alpha = a0
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /** Calabaza: cuerpo ancho, rabito y gajos. */
    private fun dibujarCalabaza(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados * 0.1f)
        pincel.style = Paint.Style.FILL
        canvas.drawOval(-r, -r * 0.82f, r, r * 0.82f, pincel)
        canvas.drawRect(-r * 0.1f, -r * 1.05f, r * 0.1f, -r * 0.72f, pincel)
        val a0 = pincel.alpha
        pincel.alpha = (a0 * 0.4f).toInt().coerceIn(20, 255)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.1f).coerceAtLeast(1f)
        canvas.drawLine(0f, -r * 0.72f, 0f, r * 0.72f, pincel)
        for (s in intArrayOf(-1, 1)) {
            formaTmp.reset()
            formaTmp.moveTo(s * r * 0.52f, -r * 0.5f)
            formaTmp.quadTo(s * r * 0.78f, 0f, s * r * 0.52f, r * 0.5f)
            canvas.drawPath(formaTmp, pincel)
        }
        pincel.alpha = a0
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /** Trebol: tres lobulos y un tallo. */
    private fun dibujarTrebol(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados)
        pincel.style = Paint.Style.FILL
        val lob = r * 0.5f
        canvas.drawCircle(0f, -r * 0.45f, lob, pincel)
        canvas.drawCircle(-r * 0.5f, r * 0.1f, lob, pincel)
        canvas.drawCircle(r * 0.5f, r * 0.1f, lob, pincel)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.14f).coerceAtLeast(1f)
        canvas.drawLine(0f, r * 0.2f, 0f, r * 0.95f, pincel)
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /** Mariposa: cuatro alas y un cuerpo. */
    private fun dibujarMariposa(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados)
        pincel.style = Paint.Style.FILL
        for (s in intArrayOf(-1, 1)) {
            val x0 = if (s < 0) -r * 0.95f else r * 0.05f
            val x1 = if (s < 0) -r * 0.05f else r * 0.95f
            canvas.drawOval(x0, -r * 0.7f, x1, r * 0.05f, pincel)
            val lx0 = if (s < 0) -r * 0.8f else r * 0.08f
            val lx1 = if (s < 0) -r * 0.08f else r * 0.8f
            canvas.drawOval(lx0, r * 0.02f, lx1, r * 0.65f, pincel)
        }
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.14f).coerceAtLeast(1f)
        pincel.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(0f, -r * 0.6f, 0f, r * 0.6f, pincel)
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /** Regalo: caja, cintas y mono. */
    private fun dibujarRegalo(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados * 0.1f)
        pincel.style = Paint.Style.FILL
        canvas.drawRect(-r * 0.8f, -r * 0.55f, r * 0.8f, r * 0.8f, pincel)
        val a0 = pincel.alpha
        pincel.alpha = (a0 * 0.5f).toInt().coerceIn(20, 255)
        canvas.drawRect(-r * 0.12f, -r * 0.55f, r * 0.12f, r * 0.8f, pincel)
        canvas.drawRect(-r * 0.8f, -r * 0.08f, r * 0.8f, r * 0.14f, pincel)
        pincel.alpha = a0
        canvas.drawCircle(-r * 0.22f, -r * 0.72f, r * 0.22f, pincel)
        canvas.drawCircle(r * 0.22f, -r * 0.72f, r * 0.22f, pincel)
        canvas.restore()
    }

    /** Baston de caramelo: un trazo grueso en forma de cayado. */
    private fun dibujarBaston(canvas: Canvas, cx: Float, cy: Float, r: Float, grados: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(grados * 0.1f)
        pincel.style = Paint.Style.STROKE
        pincel.strokeWidth = (r * 0.3f).coerceAtLeast(1.5f)
        pincel.strokeCap = Paint.Cap.ROUND
        formaTmp.reset()
        formaTmp.moveTo(r * 0.35f, r)
        formaTmp.lineTo(r * 0.35f, -r * 0.35f)
        formaTmp.quadTo(r * 0.35f, -r, -r * 0.35f, -r)
        formaTmp.quadTo(-r * 0.7f, -r, -r * 0.7f, -r * 0.55f)
        canvas.drawPath(formaTmp, pincel)
        pincel.style = Paint.Style.FILL
        canvas.restore()
    }

    /* ===== PIROTECNIA ======================================================= */

    /**
     * Lanza un cohete desde abajo. [banda] de [deCuantos] reparte el ancho de la
     * pantalla entre los de la misma tanda: sin eso los tres estallan apinados y
     * se leen como un solo revoltijo, no como tres fuegos. Visto en el render.
     */
    private fun lanzarCohete(i: Int, banda: Int, deCuantos: Int, retardo: Float) {
        val t = temporada
        if (t.colores.isEmpty()) return
        val ancho = 0.76f / deCuantos.coerceAtLeast(1)
        cohEx[i] = 0.12f + ancho * banda + azar.nextFloat() * ancho
        cohOx[i] = cohEx[i] - (azar.nextFloat() - 0.5f) * 0.18f   // sube casi recto
        // Alturas alternas. Si todos estallan a la misma, parecen una fila.
        cohEy[i] = if (banda % 2 == 0) 0.12f + azar.nextFloat() * 0.12f
                   else 0.28f + azar.nextFloat() * 0.16f
        cohDur[i] = t.caidaMin + azar.nextFloat() * (t.caidaMax - t.caidaMin)
        cohT[i] = -retardo
        cohVivo[i] = true
        cohEstalla[i] = false
        cohCol[i] = t.colores[azar.nextInt(t.colores.size)]
    }

    /** Enciende las chispas de un cohete que acaba de llegar a su altura. */
    private fun estallar(i: Int) {
        val t = temporada
        if (t.colores.isEmpty()) return
        cohEstalla[i] = true
        val desde = i * chispasPorCohete
        for (k in 0 until chispasPorCohete) {
            val j = desde + k
            // Angulo repartido PERO con ruido, y sobre todo velocidades muy
            // distintas: un reparto limpio se ve como un anillo de puntos, no
            // como una explosion.
            chAng[j] = (k.toFloat() / chispasPorCohete) * 6.2832f + (azar.nextFloat() - 0.5f) * 0.45f
            chVel[j] = 0.04f + azar.nextFloat() * 0.20f
            chT[j] = 0f
            chVida[j] = 1.0f + azar.nextFloat()
            // Mas pequenas que antes y muchas mas: lo que se pidio.
            chTam[j] = 0.30f + azar.nextFloat() * 0.42f
            chCol[j] = t.colores[azar.nextInt(t.colores.size)]
        }
    }

    private fun avanzarPirotecnia(dt: Float) {
        // Tandas: dos o tres cohetes juntos, y despues pantalla en calma. El
        // silencio entre tandas es parte del efecto; sin el no se distingue una
        // tanda de la siguiente.
        esperaTanda -= dt
        if (esperaTanda <= 0f) {
            val cuantos = (2 + azar.nextInt(2)).coerceAtMost(activas)
            var banda = 0
            for (i in 0 until activas) {
                if (banda >= cuantos) break
                if (cohVivo[i]) continue
                lanzarCohete(i, banda, cuantos, azar.nextFloat() * 0.45f)
                banda++
            }
            esperaTanda = 5f + azar.nextFloat() * 5f
        }

        for (i in 0 until activas) {
            if (!cohVivo[i]) continue
            if (!cohEstalla[i]) {
                cohT[i] += dt / cohDur[i]
                if (cohT[i] >= 1f) estallar(i)
                continue
            }
            var viva = false
            val desde = i * chispasPorCohete
            for (k in 0 until chispasPorCohete) {
                val j = desde + k
                if (chT[j] >= 1f) continue
                chT[j] += dt / chVida[j]
                if (chT[j] < 1f) viva = true
            }
            // Se apago la ultima chispa: el cohete queda libre para la proxima tanda.
            if (!viva) cohVivo[i] = false
        }
    }

    private fun dibujarPirotecnia(canvas: Canvas, an: Float, al: Float, base: Float) {
        for (i in 0 until activas) {
            if (!cohVivo[i]) continue

            if (!cohEstalla[i]) {
                if (cohT[i] < 0f) continue          // aun no le toca salir
                // Frena al subir: el cohete se agota justo donde estalla.
                val e = 1f - (1f - cohT[i]) * (1f - cohT[i])
                val cx = (cohOx[i] + (cohEx[i] - cohOx[i]) * e) * an
                val cy = (1.06f + (cohEy[i] - 1.06f) * e) * al
                // La estela apunta a donde viene, no a donde va.
                val dx = (cohEx[i] - cohOx[i]) * an
                val dy = (cohEy[i] - 1.06f) * al
                val n = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
                val largo = al * 0.15f * (0.35f + 0.65f * (1f - cohT[i]))
                pincel.style = Paint.Style.STROKE
                pincel.strokeWidth = (base * 0.8f).coerceAtLeast(2f)
                pincel.color = cohCol[i]
                pincel.alpha = 215
                canvas.drawLine(cx - dx / n * largo, cy - dy / n * largo, cx, cy, pincel)
                pincel.style = Paint.Style.FILL
                continue
            }

            val desde = i * chispasPorCohete
            pincel.style = Paint.Style.FILL
            for (k in 0 until chispasPorCohete) {
                val j = desde + k
                if (chT[j] >= 1f) continue
                // Sale rapido y se frena; y cae, porque una chispa pesa.
                val avance = 1f - (1f - chT[j]) * (1f - chT[j])
                // El radio va en PIXELES y no en fraccion de cada eje: si no, la
                // explosion sale ovalada en una pantalla que no es cuadrada.
                val radio = chVel[j] * al * avance
                val cx = cohEx[i] * an + cos(chAng[j].toDouble()).toFloat() * radio
                val cy = cohEy[i] * al + sin(chAng[j].toDouble()).toFloat() * radio +
                        0.18f * al * chT[j] * chT[j]
                if (cy > al * 1.15f) continue
                pincel.color = chCol[j]
                // Se apaga al final en vez de desaparecer de golpe.
                pincel.alpha = (215f * (1f - chT[j] * chT[j])).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, base * chTam[j] * (1f - 0.4f * chT[j]), pincel)
            }
        }
    }

    /** El corazon se arma una vez a tamano 1 y se escala al dibujar. */
    private fun construirCorazon() {
        corazon.reset()
        corazon.moveTo(0f, 0.45f)
        corazon.cubicTo(-1.1f, -0.3f, -0.55f, -1.0f, 0f, -0.35f)
        corazon.cubicTo(0.55f, -1.0f, 1.1f, -0.3f, 0f, 0.45f)
        corazon.close()
    }
}
