package com.xnotes.live

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xnotes.core.model.Stroke
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * "Transmitir para o PC": manda a nota aberta, ao vivo, para o Leitor de Questões no computador.
 *
 * O tablet liga em 127.0.0.1:[PORT]. Com o cabo USB e `adb reverse tcp:8765 tcp:8765` rodando no PC
 * (o Leitor faz isso sozinho), esse endereço do tablet cai direto num programa do PC: nada passa pela
 * internet. Uma linha de JSON por mensagem:
 *
 *  - `doc`   título, nº de páginas, página atual e o estilo do documento (dpi, cor do papel, padrão).
 *  - `page`  uma página inteira, no mesmo formato do manifest do .xnote. Vai sempre que ela muda
 *            (traço terminado, borracha, desfazer, imagem colada…), então o PC nunca fica diferente.
 *  - `img`   os bytes de uma imagem colada, uma vez só por imagem (as páginas citam a chave dela).
 *  - `pdf`   o fundo de uma página de PDF já desenhado em PNG, uma vez só por página.
 *  - `view`  a página que está na tela agora.
 *  - `wet` / `wetend`  o traço ainda sob a caneta, ponto a ponto, para aparecer enquanto se escreve.
 *
 * Tudo que lê o documento roda na thread principal (onde o documento é editado); a rede roda numa
 * thread só dela, com uma fila no meio. Se o PC não está lá, nada é enfileirado e nada pesa.
 */
object LiveLink {
    const val PORT = 8765
    private const val HOST = "127.0.0.1"
    private const val TICK_MS = 120L
    private const val SWEEP_MS = 1500L

    /** O que o editor aberto oferece; implementado em [com.xnotes.ui.Editor]. */
    interface Source {
        fun liveVersion(): Int
        fun liveTitle(): String
        fun livePageCount(): Int
        fun liveCurrentPage(): Int
        fun livePageJson(index: Int, imageKey: (File) -> String): String?
        fun liveImages(index: Int): List<File>
        fun liveDocJson(): String
        fun livePdfPage(index: Int): Int?
        fun livePdfFile(): File?
        fun liveStrokeJson(stroke: Stroke): String
    }

    var enabled by mutableStateOf(false)
        private set
    var status by mutableStateOf("desligado")
        private set

    private val main = Handler(Looper.getMainLooper())
    private var source: WeakReference<Source>? = null
    @Volatile private var connected = false
    private var needFull = false
    private val queue = LinkedBlockingQueue<Any>()
    private var worker: Thread? = null

    // estado do que já foi enviado (só na thread principal)
    private val sentPages = HashMap<Int, String>()
    private val sentImages = HashSet<String>()
    private val sentPdf = HashSet<Int>()
    private var sentVersion = -1
    private var sentCount = -1
    private var sentTitle: String? = null
    private var sentCur = -1
    private var sentDoc: String? = null
    private var lastSweep = 0L
    private var pendingSweep = false
    private var pdfFileForRender: File? = null

    private var wetStroke: Stroke? = null
    private var wetId = 0
    private var wetSent = 0

    fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        if (on) {
            status = "procurando o PC…"
            startWorker()
            main.post(tick)
        } else {
            status = "desligado"
            main.removeCallbacks(tick)
            worker?.interrupt()
            worker = null
            connected = false
            queue.clear()
        }
    }

    /** O editor que está à frente agora (o último que se desenhou). */
    fun attach(s: Source) {
        if (source?.get() === s) return
        source = WeakReference(s)
        needFull = true
    }

    // ---------------- thread principal: ver o que mudou e enfileirar ----------------

    private val tick = object : Runnable {
        override fun run() {
            if (!enabled) return
            try {
                pump()
            } catch (e: Throwable) {
                android.util.Log.w("LiveLink", "falha ao montar a mensagem", e)
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun send(msg: Any) {
        if (connected) queue.offer(msg)
    }

    private fun pump() {
        val src = source?.get() ?: return
        if (!connected) return
        val now = System.currentTimeMillis()
        if (needFull) {
            needFull = false
            sentPages.clear(); sentImages.clear(); sentPdf.clear()
            sentVersion = -1; sentCount = -1; sentTitle = null; sentCur = -1; sentDoc = null
            send("""{"t":"hello","app":"xnotes","v":1}""")
        }
        val n = src.livePageCount()
        val title = src.liveTitle()
        val docJson = src.liveDocJson()
        val cur = src.liveCurrentPage().coerceIn(0, (n - 1).coerceAtLeast(0))
        if (n != sentCount || title != sentTitle || docJson != sentDoc) {
            send("""{"t":"doc","title":${quote(title)},"n":$n,"cur":$cur,"doc":$docJson}""")
            if (n < sentCount) sentPages.keys.removeAll { it >= n }
            sentCount = n; sentTitle = title; sentDoc = docJson
        }
        pdfFileForRender = src.livePdfFile()
        val v = src.liveVersion()
        val first = sentVersion == -1
        if (v != sentVersion || cur != sentCur) {
            // a página da tela e as vizinhas na hora; o resto numa varredura logo depois
            for (i in (cur - 2)..(cur + 2)) if (i in 0 until n) sendPageIfChanged(src, i)
        }
        if (v != sentVersion) pendingSweep = true
        if (first || (pendingSweep && now - lastSweep > SWEEP_MS)) {
            for (i in 0 until n) sendPageIfChanged(src, i)
            lastSweep = now
            pendingSweep = false
        }
        sentVersion = v
        if (cur != sentCur) {
            send("""{"t":"view","cur":$cur}""")
            sentCur = cur
        }
    }

    private fun sendPageIfChanged(src: Source, i: Int) {
        val keyOf: (File) -> String = { f -> imageKey(f) }
        val json = src.livePageJson(i, keyOf) ?: return
        if (sentPages[i] == json) return
        for (f in src.liveImages(i)) {
            val k = imageKey(f)
            if (sentImages.add(k)) send(ImageTask(k, f))
        }
        src.livePdfPage(i)?.let { pp -> if (sentPdf.add(pp)) pdfFileForRender?.let { send(PdfTask(pp, it)) } }
        send("""{"t":"page","i":$i,"page":$json}""")
        sentPages[i] = json
    }

    private fun imageKey(f: File) = "${f.name}-${f.length()}"

    /** Chamado a cada movimento da caneta, com o traço ainda sendo desenhado (na thread principal). */
    fun wet(stroke: Stroke?, pageIndex: Int?) {
        if (!enabled || !connected || stroke == null || pageIndex == null) return
        val src = source?.get() ?: return
        val samples = stroke.samples
        if (stroke !== wetStroke || stroke.straight || samples.size < wetSent) {
            if (stroke !== wetStroke) wetId++
            wetStroke = stroke
            wetSent = samples.size
            send("""{"t":"wet","i":$pageIndex,"id":$wetId,"stroke":${src.liveStrokeJson(stroke)}}""")
            return
        }
        if (samples.size == wetSent) return
        val sb = StringBuilder("""{"t":"wet","i":$pageIndex,"id":$wetId,"pts":[""")
        for (k in wetSent until samples.size) {
            val s = samples[k]
            if (k > wetSent) sb.append(',')
            sb.append('[').append(r2(s.x)).append(',').append(r2(s.y)).append(',').append(r3(s.pressure)).append(']')
        }
        sb.append("]}")
        wetSent = samples.size
        send(sb.toString())
    }

    /** A caneta subiu (o traço virou parte da página) ou o traço foi descartado. */
    fun wetEnd() {
        if (wetStroke == null) return
        wetStroke = null
        wetSent = 0
        if (enabled && connected) send("""{"t":"wetend","id":$wetId}""")
    }

    private fun r2(v: Double) = Math.round(v * 100.0) / 100.0
    private fun r3(v: Double) = Math.round(v * 1000.0) / 1000.0

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
        return sb.append('"').toString()
    }

    // ---------------- thread da rede ----------------

    private class ImageTask(val key: String, val file: File)
    private class PdfTask(val pdfPage: Int, val file: File)

    private fun startWorker() {
        val t = Thread({ runWorker() }, "xnotes-live")
        t.isDaemon = true
        worker = t
        t.start()
    }

    private fun setStatus(s: String) = main.post { if (enabled) status = s }

    private fun runWorker() {
        val me = Thread.currentThread()
        while (enabled && worker === me) {
            var sock: Socket? = null
            try {
                sock = Socket()
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(HOST, PORT), 1500)
                val out = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
                queue.clear()
                connected = true
                main.post { needFull = true }
                setStatus("conectado ao PC")
                while (enabled && worker === me) {
                    val m = queue.poll(2, TimeUnit.SECONDS)
                    val line = when (m) {
                        null -> """{"t":"ping"}"""
                        is String -> m
                        is ImageTask -> imageMessage(m)
                        is PdfTask -> pdfMessage(m)
                        else -> null
                    } ?: continue
                    out.write(line)
                    out.write("\n")
                    if (queue.isEmpty()) out.flush()
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                // PC ainda não está ouvindo (ou o cabo saiu): tenta de novo daqui a pouco
            } finally {
                connected = false
                runCatching { sock?.close() }
            }
            if (!enabled || worker !== me) break
            setStatus("procurando o PC… (cabo USB e Leitor aberto)")
            try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
        }
    }

    private fun imageMessage(t: ImageTask): String? {
        val bytes = runCatching { t.file.readBytes() }.getOrNull() ?: return null
        val mime = when {
            bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
            bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
            bytes.size > 11 && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> "application/octet-stream"
        }
        return """{"t":"img","key":${quote(t.key)},"mime":"$mime","b64":"${Base64.encodeToString(bytes, Base64.NO_WRAP)}"}"""
    }

    /** O fundo de uma página de PDF em PNG, a ~110 dpi (bom para ler, leve para mandar). */
    private fun pdfMessage(t: PdfTask): String? = runCatching {
        ParcelFileDescriptor.open(t.file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                if (t.pdfPage !in 0 until r.pageCount) return null
                r.openPage(t.pdfPage).use { p ->
                    val scale = 110.0 / 72.0
                    val w = (p.width * scale).toInt().coerceIn(1, 2400)
                    val h = (p.height * scale).toInt().coerceIn(1, 3400)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val bo = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, bo)
                    bmp.recycle()
                    """{"t":"pdf","n":${t.pdfPage},"w":$w,"h":$h,"b64":"${Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)}"}"""
                }
            }
        }
    }.getOrNull()
}
