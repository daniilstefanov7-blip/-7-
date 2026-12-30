package com.volga.mikas

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class SerialWrap(private val port: UsbSerialPort) {
    fun open(usb: UsbManager, baud: Int = 38400): Boolean = try {
        port.open(usb)
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        port.setDTR(true)
        port.setRTS(true)
        true
    } catch (e: Exception) { false }
    fun close() { try { port.close() } catch (_: Exception) {} }
    fun write(d: ByteArray) { port.write(d, 1000) }
    fun read(buf: ByteArray, t: Int): Int = try { port.read(buf, t) } catch (_: Exception) { -1 }
}

class Elm(private val port: SerialWrap) {
    private val rxBuf = ByteArray(512)

    fun init(): Boolean {
        if (!at("ATZ", 1500)) return false
        at("ATE0"); at("ATL0"); at("ATS0"); at("ATH0"); at("ATAT1"); at("ATST FF")
        if (!at("ATSP 5", 2000)) return false
        at("ATSH 81 10 F1")
        repeat(3) {
            val r = cmd("3E", 800)
            if (r != null && r.contains("7E")) return true
            Thread.sleep(150)
        }
        return false
    }

    @Synchronized
    fun cmd(hex: String, timeoutMs: Int = 800): String? {
        port.write("$hex\r".toByteArray())
        val raw = readUntilPrompt(timeoutMs) ?: return null
        return clean(raw)
    }

    private fun at(cmd: String, t: Int = 500): Boolean {
        val r = cmd(cmd, t) ?: return false
        return r.contains("OK") || r.contains("ELM")
    }

    private fun readUntilPrompt(t: Int): String? {
        val buf = ByteArrayOutputStream()
        val deadline = System.currentTimeMillis() + t
        while (System.currentTimeMillis() < deadline) {
            val n = port.read(rxBuf, 80)
            if (n > 0) {
                buf.write(rxBuf, 0, n)
                if (buf.toString().contains('>')) break
            }
        }
        return if (buf.size() == 0) null else buf.toString()
    }

    private fun clean(raw: String): String? {
        val lines = raw.split("\r", "\n")
            .map { it.replace(" ", "").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("SEARCHING") && !it.startsWith("BUSINIT") && !it.contains(">") }
        return lines.firstOrNull { it.length >= 2 && it.all { ch -> ch in '0'..'9' || ch in 'A'..'F' || ch in 'a'..'f' } }
    }
}

object Mikas {
    fun readLocal(lid: Int) = "21%02X".format(lid)
    fun writeLocal(lid: Int, data: ByteArray) = "3D%02X".format(lid) + data.joinToString("") { "%02X".format(it) }
    fun startRoutine(lid: Int, data: ByteArray = byteArrayOf()) = "31%02X".format(lid) + data.joinToString("") { "%02X".format(it) }
    fun readDtcByStatus() = "18FF"
    fun readDtcLegacy() = "13"
    fun clearDtc() = "14FFFFFF"
}

fun String.hexToBytes(): ByteArray? {
    val s = this.replace(" ", "").uppercase()
    if (s.length % 2 != 0) return null
    return try { ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } } catch (_: Exception) { null }
}

data class Dtc(val code: String, val raw: Int, val status: Int,
               val isCurrent: Boolean, val isStored: Boolean, val milOn: Boolean, val desc: String)

object DtcParser {
    fun parse(resp: String): List<Dtc> {
        val b = resp.hexToBytes() ?: return emptyList()
        if (b.isEmpty()) return emptyList()
        if ((b[0].toInt() and 0xFF) == 0x58 && b.size >= 2) {
            val cnt = b[1].toInt() and 0xFF
            val out = mutableListOf<Dtc>()
            var i = 2
            repeat(cnt) {
                if (i + 3 > b.size) return out
                val raw = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
                val st = b[i + 2].toInt() and 0xFF
                out += Dtc(fmt(raw), raw, st, (st and 1) != 0, (st and 2) != 0, (st and 0x80) != 0, desc(raw))
                i += 3
            }
            return out
        }
        if ((b[0].toInt() and 0xFF) == 0x53 && b.size >= 2) {
            val cnt = b[1].toInt() and 0xFF
            val out = mutableListOf<Dtc>()
            var i = 2
            repeat(cnt) {
                if (i + 2 > b.size) return out
                val raw = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
                out += Dtc(fmt(raw), raw, 0, false, true, false, desc(raw))
                i += 2
            }
            return out
        }
        return emptyList()
    }
    private fun fmt(raw: Int): String {
        val letter = when ((raw shr 12) and 3) { 0 -> 'P'; 2 -> 'B'; 3 -> 'C'; else -> 'P' }
        return "%c%04X".format(letter, raw and 0x0FFF)
    }
    private fun desc(raw: Int): String = descs[raw] ?: "Код без описания"
    private val descs = mapOf(
        0x0100 to "ДТВ (температура воздуха)", 0x0105 to "ДАД (давление во впуске)",
        0x0110 to "ДТОЖ", 0x0120 to "ДПДЗ", 0x0130 to "Датчик кислорода",
        0x0300 to "Пропуски зажигания", 0x0320 to "Датчик детонации",
        0x0335 to "Датчик коленвала", 0x0340 to "Датчик фазы",
        0x0500 to "Датчик скорости", 0x0560 to "Низкое напряжение",
        0x0603 to "Ошибка ПЗУ ЭБУ", 0x1600 to "Иммобилайзер"
    )
}

class MainActivity : AppCompatActivity() {
    @Volatile private var connected = false
    private var elm: Elm? = null
    private var serial: SerialWrap? = null
    private lateinit var statusBar: TextView
    private val paramCells = mutableMapOf<String, TextView>()
    private lateinit var dtcStatus: TextView
    private lateinit var dtcList: LinearLayout
    private lateinit var knockCurrent: TextView
    private lateinit var knockLidInput: EditText
    private lateinit var knockStatus: TextView
    private lateinit var scanOutput: TextView
    private val ACTION_USB = "com.volga.mikas.USB_PERM"
    private val running = AtomicBoolean(true)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB -> {
                    val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        dev?.let { openDevice(it) }
                    } else toast("Нет разрешения USB")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    dev?.let { requestPerm(it) }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUI()
        val f = IntentFilter().apply {
            addAction(ACTION_USB)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
        else registerReceiver(receiver, f)
        tryAutoConnect()
    }

    private fun buildUI() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusBar = TextView(this).apply {
            text = "Вставьте USB-OBD адаптер"
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#EEEEEE"))
            textSize = 14f
        }
        root.addView(statusBar)
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#DDDDDD"))
        }
        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val pv = buildParamsView()
        val dv = buildDtcView()
        val kv = buildKnockView()
        val sv = buildScanView()
        val views = listOf(pv, dv, kv, sv)
        views.forEach { it.visibility = View.GONE }
        pv.visibility = View.VISIBLE
        views.forEach { content.addView(it) }
        listOf("Параметры", "Ошибки", "УОЗ", "Сканер").forEachIndexed { i, t ->
            val btn = TextView(this).apply {
                text = t; gravity = Gravity.CENTER
                setPadding(16, 24, 16, 24); textSize = 14f
                setOnClickListener {
                    views.forEach { it.visibility = View.GONE }
                    views[i].visibility = View.VISIBLE
                }
            }
            tabs.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(tabs); root.addView(content)
        setContentView(root)
        startPolling()
    }

    private fun buildParamsView(): View {
        val sv = ScrollView(this)
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        sv.addView(ll)
        listOf(
            "rpm" to "Обороты", "uoz" to "УОЗ", "map" to "ДАД",
            "iat" to "ДТВ", "ect" to "ДТОЖ", "tps" to "ДПДЗ",
            "volt" to "Напряжение", "inj" to "Впрыск", "rxx" to "РХХ", "flags" to "Флаги"
        ).forEach { (k, n) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; setPadding(0, 12, 0, 12)
            }
            row.addView(TextView(this).apply { text = n; textSize = 15f },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val v = TextView(this).apply {
                text = "—"; textSize = 17f; gravity = Gravity.END
                setTextColor(Color.parseColor("#1976D2"))
            }
            row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            ll.addView(row)
            paramCells[k] = v
        }
        return sv
    }

    private fun buildDtcView(): View {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rb = Button(this).apply { text = "Прочитать" }
        val cb = Button(this).apply { text = "Стереть" }
        row.addView(rb); row.addView(cb); ll.addView(row)
        dtcStatus = TextView(this).apply { text = "Нажмите Прочитать"; setPadding(0, 16, 0, 16) }
        ll.addView(dtcStatus)
        val sv = ScrollView(this)
        dtcList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(dtcList)
        ll.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rb.setOnClickListener { readDtc() }
        cb.setOnClickListener { clearDtc() }
        return ll
    }

    private fun buildKnockView(): View {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32)
        }
        knockCurrent = TextView(this).apply {
            text = "Коррекция: —"; textSize = 20f; setPadding(0, 0, 0, 24)
        }
        ll.addView(knockCurrent)
        ll.addView(TextView(this).apply { text = "LID коррекции (hex, например 16):" })
        knockLidInput = EditText(this).apply { setText("16"); inputType = InputType.TYPE_CLASS_TEXT }
        ll.addView(knockLidInput)
        val show = Button(this).apply { text = "Показать по этому LID" }
        val reset = Button(this).apply { text = "Сбросить коррекцию УОЗ" }
        ll.addView(show); ll.addView(reset)
        knockStatus = TextView(this).apply { setPadding(0, 24, 0, 0) }
        ll.addView(knockStatus)
        show.setOnClickListener {
            val lid = try { knockLidInput.text.toString().trim().toInt(16) } catch (_: Exception) { null } ?: return@setOnClickListener
            Thread {
                val d = readLocal(lid)
                runOnUiThread {
                    if (d != null && d.isNotEmpty()) {
                        val raw = d[0].toInt() and 0xFF
                        val signed = if (raw > 127) raw - 256 else raw
                        knockCurrent.text = "Коррекция: $signed°"
                    } else knockCurrent.text = "Нет ответа на LID 0x%02X".format(lid)
                }
            }.start()
        }
        reset.setOnClickListener {
            val lid = try { knockLidInput.text.toString().trim().toInt(16) } catch (_: Exception) { null }
            if (lid == null) { knockStatus.text = "Неверный LID"; return@setOnClickListener }
            knockStatus.text = "Сброс..."
            Thread {
                var ok = false
                var how = ""
                val e = elm
                if (connected && e != null) {
                    val r = e.cmd(Mikas.writeLocal(lid, byteArrayOf(0)), 1500)
                    if (r?.startsWith("7D") == true) { ok = true; how = "запись 0 в LID 0x%02X".format(lid) }
                    if (!ok) for (rt in listOf(0x01, 0x02, 0xFE, 0xFF)) {
                        val rr = e.cmd(Mikas.startRoutine(rt, byteArrayOf(0xFF.toByte())), 1500)
                        if (rr?.startsWith("71") == true) { ok = true; how = "рутина 0x31 LID 0x%02X".format(rt); break }
                    }
                }
                runOnUiThread {
                    knockStatus.text = if (ok) "Сброс выполнен ($how). Перезапустите двигатель."
                    else "Сброс не удался. Попробуйте другой LID."
                }
            }.start()
        }
        return ll
    }

    private fun buildScanView(): View {
        val ll = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val btn = Button(this).apply { text = "Сканировать LID 0x00–0xFF" }
        ll.addView(btn)
        scanOutput = TextView(this).apply { textSize = 11f; setPadding(24, 24, 24, 24) }
        val sv = ScrollView(this).apply { addView(scanOutput) }
        ll.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        btn.setOnClickListener {
            scanOutput.text = "Сканирование..."
            Thread {
                val sb = StringBuilder()
                for (lid in 0x00..0xFF) {
                    if (!connected || !running.get()) break
                    val d = readLocal(lid)
                    if (d != null && d.isNotEmpty()) {
                        sb.append("0x%02X: %s\n".format(lid, d.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }))
                        val txt = sb.toString()
                        runOnUiThread { scanOutput.text = txt }
                    }
                    Thread.sleep(30)
                }
                runOnUiThread { scanOutput.text = "Готово.\n\n" + scanOutput.text }
            }.start()
        }
        return ll
    }

    private fun startPolling() {
        Thread {
            while (running.get()) {
                if (!connected) { Thread.sleep(500); continue }
                pollParams()
                Thread.sleep(300)
            }
        }.start()
    }

    private fun pollParams() {
        val items = listOf<Triple<String, Int, (ByteArray) -> String>>(
            Triple("rpm", 0x0C) { b -> if (b.size >= 2) ((((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4).toString() + " об/мин" else "—" },
            Triple("uoz", 0x0D) { b -> if (b.isNotEmpty()) ((b[0].toInt() and 0xFF) - 64).toString() + "°" else "—" },
            Triple("map", 0x0E) { b -> if (b.isNotEmpty()) (b[0].toInt() and 0xFF).toString() + " кПа" else "—" },
            Triple("iat", 0x0F) { b -> if (b.isNotEmpty()) ((b[0].toInt() and 0xFF) - 40).toString() + " °C" else "—" },
            Triple("ect", 0x05) { b -> if (b.isNotEmpty()) ((b[0].toInt() and 0xFF) - 40).toString() + " °C" else "—" },
            Triple("tps", 0x11) { b -> if (b.isNotEmpty()) "%.1f%%".format((b[0].toInt() and 0xFF) * 100.0 / 255.0) else "—" },
            Triple("volt", 0x04) { b -> if (b.isNotEmpty()) "%.1f В".format((b[0].toInt() and 0xFF) * 0.1) else "—" },
            Triple("inj", 0x10) { b -> if (b.size >= 2) "%.2f мс".format((((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 100.0) else "—" },
            Triple("rxx", 0x14) { b -> if (b.isNotEmpty()) "%.1f%%".format((b[0].toInt() and 0xFF) * 100.0 / 255.0) else "—" },
            Triple("flags", 0x01) { b -> if (b.isNotEmpty()) "0x%02X".format(b[0].toInt() and 0xFF) else "—" }
        )
        for ((k, lid, fmt) in items) {
            if (!connected || !running.get()) break
            val d = readLocal(lid)
            val txt = if (d != null) fmt(d) else "нет ответа"
            runOnUiThread { paramCells[k]?.text = txt }
            Thread.sleep(40)
        }
    }

    @Synchronized
    private fun readLocal(lid: Int): ByteArray? {
        if (!connected) return null
        val e = elm ?: return null
        val r = e.cmd(Mikas.readLocal(lid), 1000) ?: return null
        val b = r.hexToBytes() ?: return null
        if (b.size < 3) return null
        if ((b[0].toInt() and 0xFF) != 0x61) return null
        if ((b[1].toInt() and 0xFF) != (lid and 0xFF)) return null
        return b.copyOfRange(2, b.size)
    }

    private fun readDtc() {
        dtcStatus.text = "Чтение..."
        Thread {
            val dtcs = mutableListOf<Dtc>()
            val e = elm
            if (connected && e != null) {
                val r18 = e.cmd(Mikas.readDtcByStatus(), 1500)
                if (r18 != null) {
                    val b = r18.hexToBytes()
                    if (b != null && b.isNotEmpty() && (b[0].toInt() and 0xFF) == 0x58)
                        dtcs.addAll(DtcParser.parse(r18))
                }
                if (dtcs.isEmpty()) {
                    val r13 = e.cmd(Mikas.readDtcLegacy(), 1500)
                    if (r13 != null) dtcs.addAll(DtcParser.parse(r13))
                }
            }
            runOnUiThread {
                dtcStatus.text = if (dtcs.isEmpty()) "Ошибок нет" else "Найдено: ${dtcs.size}"
                dtcList.removeAllViews()
                dtcs.forEach { d ->
                    val flags = listOfNotNull(
                        if (d.isCurrent) "активна" else null,
                        if (d.isStored) "сохранена" else null,
                        if (d.milOn) "MIL" else null
                    ).joinToString(", ")
                    dtcList.addView(TextView(this).apply {
                        text = "${d.code}  ${d.desc}\n[$flags]"
                        setPadding(0, 12, 0, 12); textSize = 14f
                    })
                }
            }
        }.start()
    }

    private fun clearDtc() {
        dtcStatus.text = "Стирание..."
        Thread {
            var ok = false
            val e = elm
            if (connected && e != null) {
                val r = e.cmd(Mikas.clearDtc(), 1500)
                ok = r?.startsWith("54") == true
            }
            runOnUiThread {
                dtcStatus.text = if (ok) "Ошибки стёрты" else "Не удалось"
                if (ok) readDtc()
            }
        }.start()
    }

    private fun tryAutoConnect() {
        val usb = getSystemService(UsbManager::class.java)
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb)
        if (drivers.isEmpty()) { toast("Адаптер не найден"); return }
        val dev = drivers[0].device
        if (usb.hasPermission(dev)) openDevice(dev) else requestPerm(dev)
    }

    private fun requestPerm(dev: UsbDevice) {
        val usb = getSystemService(UsbManager::class.java)
        val pi = PendingIntent.getBroadcast(
            this, 0, Intent(ACTION_USB).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        usb.requestPermission(dev, pi)
    }

    private fun openDevice(dev: UsbDevice) {
        val usb = getSystemService(UsbManager::class.java)
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb)
        val drv = drivers.firstOrNull { it.device.deviceId == dev.deviceId } ?: run {
            toast("Драйвер не найден"); return
        }
        val port = drv.ports[0]
        val s = SerialWrap(port)
        if (!s.open(usb, 38400)) { toast("Не открыть порт"); return }
        serial = s
        Thread {
            val e = Elm(s)
            val ok = e.init()
            elm = e
            connected = ok
            runOnUiThread {
                statusBar.text = if (ok) "Подключено" else "Ошибка инициализации"
                statusBar.setBackgroundColor(if (ok) Color.parseColor("#C8E6C9") else Color.parseColor("#FFCDD2"))
            }
        }.start()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        running.set(false)
        super.onDestroy()
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
    }
}
