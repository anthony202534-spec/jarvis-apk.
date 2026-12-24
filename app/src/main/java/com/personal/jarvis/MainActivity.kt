// Ruta: app/src/main/java/com/personal/jarvis/MainActivity.kt
package com.personal.jarvis

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.Locale

class MainActivity : Activity() {

    private enum class Estado(val texto: String) {
        ESPERA("En espera"), ESCUCHANDO("Escuchando"),
        CONFIRMANDO("Esperando confirmación"), HABLANDO("Hablando")
    }

    private val es = Locale.forLanguageTag("es-ES")
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvEstado: TextView
    private lateinit var tvTexto: TextView
    private lateinit var tts: TextToSpeech
    private var ttsListo = false
    private var recognizer: SpeechRecognizer? = null
    private var usarLocal = true
    private var sesion = 0                       // invalida respuestas viejas del micrófono
    private var utterance = 0
    private var alTerminar: (() -> Unit)? = null
    private var pendiente: (() -> Unit)? = null  // acción esperando un "sí"
    private var reintentos = 0
    private var ultimaFrase = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        crearInterfaz()
        iniciarTts()
    }

    override fun onStop() {
        super.onStop()
        callar() // nunca escuchar en segundo plano
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }

    // ---------- Interfaz ----------
    private fun crearInterfaz() {
        tvEstado = TextView(this).apply {
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        tvTexto = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setPadding(0, 32, 0, 32)
        }
        val btnMic = Button(this).apply {
            text = "🎤"
            textSize = 64f
            contentDescription = "Hablar"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(0, 110, 200))
            }
            setOnClickListener { pulsarMic() }
        }
        val btnCallar = Button(this).apply {
            text = "Callar"
            setOnClickListener { callar() }
        }
        val lado = (220 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(48, 48, 48, 48)
            addView(tvEstado)
            addView(tvTexto)
            addView(btnMic, LinearLayout.LayoutParams(lado, lado))
            addView(btnCallar, LinearLayout.LayoutParams(-2, -2).apply { topMargin = 64 })
        })
        estado(Estado.ESPERA)
    }

    private fun estado(e: Estado) {
        tvEstado.text = e.texto
    }

    // ---------- Voz: salida ----------
    private fun iniciarTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsListo = tts.setLanguage(es) >= TextToSpeech.LANG_AVAILABLE
                // Preferir una voz es-ES instalada que no use red
                runCatching {
                    tts.voices?.firstOrNull { v ->
                        v.locale.language == "es" && v.locale.country == "ES" &&
                            !v.isNetworkConnectionRequired &&
                            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features
                    }?.let { voz -> tts.setVoice(voz) }
                }
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = finHabla(id)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = finHabla(id)
        })
    }

    private fun decir(texto: String, despues: (() -> Unit)? = null) {
        tvTexto.text = texto
        alTerminar = despues
        estado(Estado.HABLANDO)
        val id = (++utterance).toString()
        if (!ttsListo || tts.speak(texto, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
            finHabla(id)
        }
    }

    private fun finHabla(id: String?) {
        handler.post {
            if (id == utterance.toString()) {
                val siguiente = alTerminar
                alTerminar = null
                estado(Estado.ESPERA)
                siguiente?.invoke()
            }
        }
    }

    private fun variar(frases: List<String>) =
        frases.filter { it != ultimaFrase }.random().also { ultimaFrase = it }

    private fun callar() {
        handler.removeCallbacksAndMessages(null)
        utterance++
        alTerminar = null
        pendiente = null
        soltarMicro()
        tts.stop()
        estado(Estado.ESPERA)
    }

    // ---------- Voz: entrada ----------
    private fun pulsarMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        handler.removeCallbacksAndMessages(null)
        utterance++
        alTerminar = null
        tts.stop()
        escuchar()
    }

    private fun soltarMicro() {
        sesion++
        recognizer?.destroy()
        recognizer = null
    }

    private fun escucharLuego() {
        handler.postDelayed({ escuchar() }, 300) // evita oír su propia voz
    }

    private fun escuchar() {
        soltarMicro()
        val actual = sesion
        val local = usarLocal && Build.VERSION.SDK_INT >= 33 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        if (!local && !SpeechRecognizer.isRecognitionAvailable(this)) {
            decir("Este teléfono no tiene reconocimiento de voz.")
            return
        }
        val r = if (local) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        else SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)

        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                if (actual != sesion) return
                val texto = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                soltarMicro()
                if (texto.isBlank()) noEntendido() else procesar(texto)
            }

            override fun onError(error: Int) {
                if (actual != sesion) return
                val faltaIdioma = error == 12 || error == 13
                if (local && faltaIdioma) {
                    r.triggerModelDownload(intent) // pide el paquete es-ES
                    usarLocal = false
                    handler.postDelayed({ escuchar() }, 500)
                    return
                }
                soltarMicro()
                if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                ) {
                    noEntendido()
                } else {
                    pendiente = null
                    decir(
                        when {
                            faltaIdioma -> "Falta el paquete de español sin conexión."
                            error == 1 || error == 2 -> "El reconocedor pide internet. Descarga el español sin conexión."
                            else -> "Falló el micrófono. Error $error."
                        }
                    )
                }
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        estado(if (pendiente == null) Estado.ESCUCHANDO else Estado.CONFIRMANDO)
        r.startListening(intent)
    }

    // ---------- Cerebro ----------
    private fun normalizar(s: String) = Normalizer.normalize(s.lowercase(es), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun procesar(texto: String) {
        tvTexto.text = "«$texto»"
        val t = normalizar(texto)
        pendiente?.let { confirmar(it, t); return }

        val aprendido = recordar(texto, t)
        val nota = Regex(
            "(?:an[oó]ta(?:me)?|ap[uú]nta(?:me)?|toma nota|crea una nota)(?: de)?(?: que)?[ :,]+(.+)",
            RegexOption.IGNORE_CASE
        ).find(texto)?.groupValues?.get(1)
        val app = Regex("\\b(?:abre|abrir|abreme|inicia) (?:(?:la app|la aplicacion|la|el) )?(.+)")
            .find(t)?.groupValues?.get(1)

        when {
            "linterna" in t && Regex("\\b(apag|desactiv|quita)").containsMatchIn(t) -> flashlight_off()
            "linterna" in t && Regex("\\b(encien|encend|prend|activ|pon)").containsMatchIn(t) -> flashlight_on()
            nota != null -> pedir("¿Quieres que guarde la nota: $nota?") {
                File(filesDir, "notas.txt").appendText("$nota\n")
                decir("Nota guardada.")
            }
            Regex("\\b(abre|abrir|lee|leeme|muestra|muestrame) (mis |las )?notas\\b").containsMatchIn(t) ->
                pedir("¿Quieres que abra tus notas?") { leerNotas() }
            app != null -> abrirApp(app)
            "como me llamo" in t -> {
                val n = memoria().optString("nombre")
                decir(if (n.isEmpty()) "Todavía no me lo has dicho." else "Te llamas $n.")
            }
            "que me gusta" in t -> {
                val g = memoria().optJSONArray("gustos")
                val lista = (0 until (g?.length() ?: 0)).joinToString(", ") { g!!.getString(it) }
                decir(if (lista.isEmpty()) "Aún no lo sé." else "Te gusta $lista.")
            }
            aprendido -> decir(variar(listOf("Vale.", "Qué bien saberlo.", "Entendido.")))
            else -> decir("Eso todavía no sé hacerlo.")
        }
    }

    // ---------- Confirmación ----------
    private fun pedir(pregunta: String, accion: () -> Unit) {
        pendiente = accion
        reintentos = 0
        decir(pregunta) { escucharLuego() }
    }

    private fun confirmar(accion: () -> Unit, t: String) {
        val palabras = t.split(" ")
        when {
            palabras.any { it in setOf("no", "cancela", "cancelar", "cancelalo", "dejalo") } -> {
                pendiente = null
                decir("Vale, lo dejo.")
            }
            palabras.any { it in setOf("si", "hazlo", "dale", "claro", "vale", "adelante", "confirmo") } -> {
                pendiente = null
                accion()
            }
            else -> noEntendido()
        }
    }

    private fun noEntendido() {
        if (pendiente == null) {
            tvTexto.text = "No te he oído."
            estado(Estado.ESPERA)
        } else if (reintentos++ == 0) {
            decir("¿Sí o no?") { escucharLuego() }
        } else {
            pendiente = null
            decir("Lo dejo cancelado.")
        }
    }

    // ---------- Acciones ----------
    private fun flashlight_on() =
        linterna(true, listOf("Linterna encendida.", "Hecho, ya tienes luz.", "Listo, te alumbro."))

    private fun flashlight_off() =
        linterna(false, listOf("Linterna apagada.", "Hecho, luz fuera.", "Listo, ya la apagué."))

    private fun linterna(encender: Boolean, frases: List<String>) {
        try {
            val cm = getSystemService(CameraManager::class.java)
            val id = cm.cameraIdList.first {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            cm.setTorchMode(id, encender)
            decir(variar(frases))
        } catch (e: Exception) {
            decir("Ahora no puedo usar la linterna.")
        }
    }

    private fun abrirApp(nombre: String) {
        val lanzables = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(lanzables, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
        val app = apps.firstOrNull { normalizar(it.first) == nombre }
            ?: apps.firstOrNull { nombre in normalizar(it.first) }
        if (app == null) {
            decir("No encuentro la aplicación $nombre.")
            return
        }
        pedir("¿Quieres que abra ${app.first}?") {
            decir("Abriendo ${app.first}.") {
                packageManager.getLaunchIntentForPackage(app.second)?.let { startActivity(it) }
            }
        }
    }

    private fun leerNotas() {
        val notas = File(filesDir, "notas.txt").takeIf { it.exists() }?.readText()?.trim()
        decir(if (notas.isNullOrEmpty()) "No tienes notas." else "Tus notas: ${notas.replace("\n", ". ")}")
    }

    // ---------- Memoria ----------
    private fun memoria(): JSONObject =
        runCatching { JSONObject(File(filesDir, "memoria.json").readText()) }.getOrDefault(JSONObject())

    private fun recordar(texto: String, t: String): Boolean {
        // Las preguntas no son hechos
        if (Regex("^(jarvis )?(como|que|sabes|recuerdas|te acuerdas)\\b").containsMatchIn(t)) return false
        val m = memoria()

        fun hecho(patron: String) =
            Regex(patron, RegexOption.IGNORE_CASE).find(texto)?.groupValues?.get(1)?.trim()

        fun lista(clave: String): JSONArray =
            m.optJSONArray(clave) ?: JSONArray().also { m.put(clave, it) }

        fun quitar(clave: String, valor: String) {
            val l = lista(clave)
            for (i in l.length() - 1 downTo 0) {
                if (normalizar(l.getString(i)) == normalizar(valor)) l.remove(i)
            }
        }

        fun agregar(clave: String, valor: String) {
            quitar(clave, valor) // sin duplicados
            lista(clave).put(valor)
        }

        val corte = "(?=[.,!?]| pero | y me |$)"
        val nombre = hecho("\\bme llamo (.+?)(?= y |[.,!?]|$)")
        val ciudad = hecho("\\bvivo en (.+?)$corte")
        val noGusta = hecho("\\bno me gustan? (.+?)$corte")
        val gusta = hecho("(?<!no )\\bme gustan? (.+?)$corte")

        nombre?.let { m.put("nombre", it) }
        ciudad?.let { m.put("ciudad", it) }
        noGusta?.let { quitar("gustos", it); agregar("no_gustos", it) }
        gusta?.let { quitar("no_gustos", it); agregar("gustos", it) }

        val hallado = listOfNotNull(nombre, ciudad, noGusta, gusta).isNotEmpty()
        if (hallado) File(filesDir, "memoria.json").writeText(m.toString(2))
        return hallado
    }
}
