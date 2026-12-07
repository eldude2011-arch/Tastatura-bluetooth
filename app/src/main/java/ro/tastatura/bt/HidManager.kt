package ro.tastatura.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Face telefonul să apară ca tastatură + mouse + telecomandă media Bluetooth (profil HID Device).
 * Rapoarte: ID 1 = tastatură (8 octeți), ID 2 = mouse (4 octeți), ID 3 = taste media (1 octet).
 *
 * Există o singură instanță pentru toată aplicația (HidManager.get), ca legătura Bluetooth
 * să rămână deschisă când ieși din aplicație, rotești ecranul sau revii în ea.
 */
@SuppressLint("MissingPermission")
class HidManager private constructor(private val context: Context) {

    /** Ecranul aplicației se abonează aici la mesajele de stare. */
    @Volatile
    var listener: ((String) -> Unit)? = null

    @Volatile
    var lastStatus: String = "Pornire…"
        private set

    private fun onStatus(msg: String) {
        lastStatus = msg
        log(msg)
        listener?.invoke(msg)
    }

    // ---------- jurnal pentru diagnosticare ----------
    private val logLines = ArrayDeque<String>()
    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
    private var connectedAt = 0L
    private var sendFails = 0

    fun log(msg: String) {
        synchronized(logLines) {
            logLines.addLast("${timeFmt.format(java.util.Date())}  $msg")
            while (logLines.size > 300) logLines.removeFirst()
        }
    }

    val logText: String
        get() = synchronized(logLines) { logLines.joinToString("\n") }

    private val main = Handler(Looper.getMainLooper())
    private var started = false

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var hid: BluetoothHidDevice? = null
    private var registered = false
    private var pendingConnect: BluetoothDevice? = null
    private val prefs = context.getSharedPreferences("setari", Context.MODE_PRIVATE)

    /** Adresa ultimului dispozitiv la care ne-am conectat (pentru conectare automată). */
    val lastAddress: String?
        get() = prefs.getString("ultimul_dispozitiv", null)
    private val sender = Executors.newSingleThreadExecutor()

    @Volatile
    var host: BluetoothDevice? = null
        private set

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            this@HidManager.registered = registered
            if (registered) {
                if (host == null) onStatus("Pregătit. Alege dispozitivul și apasă Conectează.")
                val chosen = pendingConnect
                pendingConnect = null
                if (chosen != null) {
                    hid?.connect(chosen)
                } else {
                    // Laptopul/TV-ul încearcă adesea să se reconecteze singur. Îi lăsăm 2,5 secunde,
                    // ca să nu pornim două conexiuni în același timp (de aici veneau întreruperile).
                    val last = bondedDevices().firstOrNull { it.address == lastAddress }
                    if (last != null) {
                        onStatus("Aștept reconectarea la ${last.name ?: last.address}…")
                        main.postDelayed({
                            if (host == null && this@HidManager.registered) {
                                onStatus("Mă conectez automat la ${last.name ?: last.address}…")
                                hid?.connect(last)
                            }
                        }, 2500)
                    }
                }
            } else {
                onStatus("Profil HID neînregistrat")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    connectedAt = System.currentTimeMillis()
                    sendFails = 0
                    firstMotionAfterConnect = true
                    // fiecare dispozitiv își are intervalul lui (unele laptopuri vor pachete mai rare)
                    motionIntervalMs = prefs.getInt("interval_${device.address}", DEFAULT_INTERVAL)
                    warmupSec = prefs.getInt("pauza_${device.address}", 0)
                    smoothStart = prefs.getBoolean("pornire_lina_${device.address}", true)
                    log("Interval pachete mouse: $motionIntervalMs ms; pauză după conectare: $warmupSec s; " +
                        "pornire lină: " + if (smoothStart) "da" else "nu")
                    prefs.edit().putString("ultimul_dispozitiv", device.address).apply()
                    onStatus("Conectat la ${device.name ?: device.address}")
                    if (warmupSec > 0) startWarmup(device)
                }
                BluetoothProfile.STATE_CONNECTING -> onStatus("Se conectează…")
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host?.address == device.address) host = null
                    var lastedSec = 0.0
                    if (connectedAt > 0) {
                        lastedSec = (System.currentTimeMillis() - connectedAt) / 1000.0
                        log("Conexiunea a durat %.1f s; pachete refuzate: %d".format(lastedSec, sendFails))
                        connectedAt = 0
                    }
                    // o conexiune care a ținut mai mult de 20 s resetează numărul de încercări
                    if (lastedSec > 20) reconnectAttempts = 0
                    if (!userDisconnected && reconnectAttempts < MAX_RECONNECTS && registered) {
                        reconnectAttempts++
                        onStatus("Legătura a căzut, reconectez ($reconnectAttempts/$MAX_RECONNECTS)…")
                        // așteptăm puțin: poate laptopul se reconectează singur
                        main.postDelayed({
                            if (host == null && !userDisconnected && registered) hid?.connect(device)
                        }, 3000)
                    } else {
                        onStatus("Deconectat")
                    }
                }
                BluetoothProfile.STATE_DISCONNECTING -> log("Se deconectează…")
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            log("Laptopul cere GET_REPORT tip=$type id=$id")
            val size = when (id.toInt()) { 2 -> 4; 3 -> 1; else -> 8 }
            hid?.replyReport(device, type, id, ByteArray(size))
        }

        // Unele laptopuri (mai ales Windows) trimit SET_REPORT / SET_PROTOCOL la conectare și
        // închid legătura dacă nu primesc confirmare. Le confirmăm pe toate.
        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            log("Laptopul trimite SET_REPORT tip=$type id=$id (${data.size} octeți)")
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            log("Laptopul cere protocol " + if (protocol.toInt() == 0) "BOOT (simplificat)" else "REPORT (normal)")
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) {
            log("Date de la laptop: id=$reportId (${data.size} octeți)")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            log("Laptopul a „scos cablul virtual” (a uitat dispozitivul)")
        }
    }

    /** Se poate apela de câte ori vrei; pornește serviciul HID o singură dată. */
    @Synchronized
    fun start() {
        if (started) { onStatus(lastStatus); return }
        val a = adapter ?: return onStatus("Telefonul nu are Bluetooth")
        if (!a.isEnabled) return onStatus("Pornește Bluetooth-ul și redeschide aplicația")
        started = true
        a.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val h = proxy as BluetoothHidDevice
                hid = h
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    "Tastatura BT", "Tastatura si touchpad", "Android",
                    BluetoothHidDevice.SUBCLASS1_COMBO, REPORT_MAP
                )
                // Fără setări QoS: limitau debitul și pe unele laptopuri touchpad-ul se bloca.
                val ok = h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
                if (!ok) onStatus("Telefonul nu permite modul tastatură Bluetooth (HID)")
                else log("Cerere de înregistrare HID trimisă")
            }

            override fun onServiceDisconnected(profile: Int) {
                hid = null
                registered = false
                host = null
                started = false
                onStatus("Serviciul HID s-a oprit. Redeschide aplicația.")
            }
        }, BluetoothProfile.HID_DEVICE)
    }

    /** Deconectare la cerere (butonul „Deconectează”). Serviciul rămâne pornit. */
    private var userDisconnected = false
    private var reconnectAttempts = 0

    fun disconnect() {
        userDisconnected = true
        val h = hid ?: return
        host?.let { h.disconnect(it) }
    }

    fun bondedDevices(): List<BluetoothDevice> =
        adapter?.bondedDevices?.toList()?.sortedBy { it.name ?: it.address } ?: emptyList()

    fun connect(device: BluetoothDevice) {
        userDisconnected = false
        reconnectAttempts = 0
        val h = hid
        if (h == null || !registered) {
            pendingConnect = device
            onStatus("Aștept serviciul HID…")
            return
        }
        host?.let { if (it.address != device.address) h.disconnect(it) }
        h.connect(device)
    }

    // ---------- trimitere ----------

    /** Întoarce false dacă pachetul n-a putut fi pus în coada Bluetooth (coadă plină). */
    private fun send(id: Int, data: ByteArray): Boolean {
        val h = hid ?: return false
        val d = host ?: return false
        return h.sendReport(d, id, data)
    }

    private fun pressRaw(code: Int, mod: Int) {
        send(1, byteArrayOf(mod.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
        Thread.sleep(8)
        send(1, ByteArray(8))
        Thread.sleep(8)
    }

    fun typeText(text: String) = sender.execute {
        for (c in KeyMap.normalize(text)) {
            val k = KeyMap.lookup(c) ?: continue
            pressRaw(k.first, k.second)
        }
    }

    fun key(code: Int, mod: Int = 0) = sender.execute { pressRaw(code, mod) }

    // ---------- mouse: mișcările se adună și pleacă într-un pachet la fiecare „interval” ms ----------

    /** Cât așteptăm între două pachete de mouse. Mai mare = mai puține pachete = mai stabil. */
    @Volatile
    var motionIntervalMs = DEFAULT_INTERVAL
        private set

    fun setMotionInterval(ms: Int) {
        motionIntervalMs = ms
        host?.let { prefs.edit().putInt("interval_${it.address}", ms).apply() }
    }

    private var lastSendAt = 0L
    private var backoffUntil = 0L

    // ---------- pauză după conectare ----------
    // În primele secunde laptopul încă negociază legătura; mișcările trimise atunci o pot strica.
    @Volatile
    private var warmupUntil = 0L

    /** Pauza după conectare, în secunde (0 = fără pauză). Se ține minte pentru fiecare dispozitiv. */
    @Volatile
    var warmupSec = 0
        private set

    fun setWarmup(sec: Int) {
        warmupSec = sec
        host?.let { prefs.edit().putInt("pauza_${it.address}", sec).apply() }
    }

    private fun startWarmup(device: BluetoothDevice) {
        val name = device.name ?: device.address
        val sec = warmupSec
        warmupUntil = android.os.SystemClock.uptimeMillis() + sec * 1000L
        log("Pauză de $sec s după conectare")
        fun tick(left: Int) {
            if (host?.address != device.address) return       // s-a deconectat între timp
            if (left <= 0) {
                onStatus("Conectat la $name")
            } else {
                onStatus("Conectat la $name — touchpad gata în $left s")
                main.postDelayed({ tick(left - 1) }, 1000)
            }
        }
        main.post { tick(sec) }
    }

    private val motionLock = Any()
    private var accX = 0
    private var accY = 0
    private var accWheel = 0

    private var buttons = 0
    private var buttonsDirty = false


    private val flusher = Executors.newSingleThreadScheduledExecutor().also {
        // verificăm des (la 4 ms), dar trimitem doar când a trecut intervalul ales
        it.scheduleAtFixedRate({ flushMotion() }, 4, 4, TimeUnit.MILLISECONDS)
    }

    /** Adaugă mișcare; nu trimite imediat, ca să nu se umple coada Bluetooth. */
    // Pornire lină: după o pauză fără mișcare legătura „doarme”; primele pachete pleacă mai rar.
    private var lastMotionAt = 0L
    private var rampUntil = 0L
    private var firstMotionAfterConnect = true

    /** Pornirea lină se poate opri din setări; se ține minte pentru fiecare dispozitiv. */
    @Volatile
    var smoothStart = true
        private set

    fun setSmoothStart(on: Boolean) {
        smoothStart = on
        if (!on) rampUntil = 0
        host?.let { prefs.edit().putBoolean("pornire_lina_${it.address}", on).apply() }
    }

    fun move(dx: Int, dy: Int, wheel: Int) {
        synchronized(motionLock) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now >= warmupUntil) {
                if (!smoothStart) {
                    firstMotionAfterConnect = false
                } else if (firstMotionAfterConnect) {
                    rampUntil = now + 1500
                    firstMotionAfterConnect = false
                    log("Prima mișcare după conectare: pornire lină 1,5 s")
                } else if (now - lastMotionAt > 2000) {
                    rampUntil = now + 600
                }
                lastMotionAt = now
            }
            accX += dx; accY += dy; accWheel += wheel
        }
    }

    private fun flushMotion() {
        try {
            val x: Int
            val y: Int
            val w: Int
            val b: Int
            synchronized(motionLock) {
                if (host == null) {
                    accX = 0; accY = 0; accWheel = 0; buttonsDirty = false
                    return
                }
                if (accX == 0 && accY == 0 && accWheel == 0 && !buttonsDirty) return
                val now = android.os.SystemClock.uptimeMillis()
                if (now < warmupUntil) {
                    // în pauza de după conectare aruncăm mișcarea, ca să nu se adune și să sară cursorul
                    accX = 0; accY = 0; accWheel = 0
                    if (!buttonsDirty) return
                }
                // apăsarea/eliberarea butoanelor pleacă imediat; mișcarea doar la interval
                val interval = if (now < rampUntil) motionIntervalMs * 3 else motionIntervalMs
                if (!buttonsDirty && (now - lastSendAt < interval || now < backoffUntil)) return
                lastSendAt = now
                // netezirea are sens doar la pachete dese; la pachete rare trimitem tot
                val smooth = motionIntervalMs < 20
                x = if (smooth) smoothPart(accX) else accX.coerceIn(-127, 127)
                y = if (smooth) smoothPart(accY) else accY.coerceIn(-127, 127)
                w = accWheel.coerceIn(-127, 127)
                accX -= x; accY -= y; accWheel -= w
                b = buttons
                buttonsDirty = false
            }
            val ok = send(2, byteArrayOf(b.toByte(), x.toByte(), y.toByte(), w.toByte()))
            if (!ok) {
                sendFails++
                if (sendFails == 1 || sendFails % 50 == 0) log("Pachet de mouse refuzat (de $sendFails ori)")
                // coada e plină: punem mișcarea înapoi și încercăm puțin mai târziu
                synchronized(motionLock) {
                    accX = (accX + x).coerceIn(-400, 400)
                    accY = (accY + y).coerceIn(-400, 400)
                    accWheel = (accWheel + w).coerceIn(-20, 20)
                    buttonsDirty = true
                    backoffUntil = android.os.SystemClock.uptimeMillis() + 2L * motionIntervalMs
                }
            }
        } catch (_: Exception) {
            // nu lăsăm o eroare să oprească trimiterea periodică
        }
    }

    /**
     * Netezire: când degetul raportează mișcarea în salturi, nu trimitem tot saltul într-un pachet,
     * ci cam 60% acum și restul în pachetele următoare. Mișcarea iese mai uniformă.
     */
    private fun smoothPart(acc: Int): Int {
        if (acc in -2..2) return acc
        val part = (acc * 0.6f).toInt()
        return part.coerceIn(-127, 127)
    }

    /** Apasă (down = true) sau eliberează un buton al mouse-ului. 1 = stânga, 2 = dreapta. */
    fun setButton(button: Int, down: Boolean) {
        synchronized(motionLock) {
            buttons = if (down) buttons or button else buttons and button.inv()
            buttonsDirty = true
        }
    }

    /** Click complet: apasă, așteaptă puțin, eliberează. */
    fun click(button: Int) = sender.execute {
        setButton(button, true)
        Thread.sleep(40)
        setButton(button, false)
    }

    /** bit: 0 Vol+, 1 Vol-, 2 Mute, 3 Play/Pauză, 4 următoarea, 5 anterioara, 6 derulare înainte, 7 înapoi */
    fun media(bit: Int) = sender.execute {
        send(3, byteArrayOf((1 shl bit).toByte()))
        Thread.sleep(30)
        send(3, byteArrayOf(0))
    }

    companion object {
        const val DEFAULT_INTERVAL = 40
        const val MAX_RECONNECTS = 3

        @Volatile
        private var instance: HidManager? = null

        fun get(context: Context): HidManager =
            instance ?: synchronized(this) {
                instance ?: HidManager(context.applicationContext).also { instance = it }
            }

        const val MEDIA_VOL_UP = 0
        const val MEDIA_VOL_DOWN = 1
        const val MEDIA_MUTE = 2
        const val MEDIA_PLAY = 3
        const val MEDIA_NEXT = 4
        const val MEDIA_PREV = 5
        const val MEDIA_FFWD = 6
        const val MEDIA_REWIND = 7

        val REPORT_MAP: ByteArray = intArrayOf(
            // ---- Tastatură (ID 1) ----
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95, 0x08, 0x81, 0x02,             // 8 biți modificatori
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,             // octet rezervat
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00, // 6 taste
            0xC0,
            // ---- Mouse (ID 2) ----
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02,
            0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
            0x95, 0x03, 0x75, 0x01, 0x81, 0x02,             // 3 butoane
            0x95, 0x01, 0x75, 0x05, 0x81, 0x03,             // completare
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
            0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06, // X, Y, rotiță
            0xC0, 0xC0,
            // ---- Taste media (ID 3) ----
            0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, 0x03,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08,
            0x09, 0xE9,             // Vol+
            0x09, 0xEA,             // Vol-
            0x09, 0xE2,             // Mute
            0x09, 0xCD,             // Play/Pauză
            0x09, 0xB5,             // Piesa următoare
            0x09, 0xB6,             // Piesa anterioară
            0x09, 0xB3,             // Derulare înainte
            0x09, 0xB4,             // Derulare înapoi
            0x81, 0x02,
            0xC0
        ).map { it.toByte() }.toByteArray()
    }
}
