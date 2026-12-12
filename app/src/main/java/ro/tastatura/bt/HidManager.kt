package ro.tastatura.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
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
class HidManager private constructor(private val context: Context) : Output {

    /** Ecranul aplicației se abonează aici la mesajele de stare. */
    @Volatile
    var listener: ((String) -> Unit)? = null

    @Volatile
    override var lastStatus: String = "Starting…"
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
    @Volatile
    private var hid: BluetoothHidDevice? = null
    @Volatile
    private var registered = false
    @Volatile
    private var pendingConnect: BluetoothDevice? = null

    // ---------- pornirea serviciului HID, cu reîncercări ----------
    /** Câte încercări de înregistrare am făcut la rând fără răspuns de la Android. */
    private var registerAttempts = 0
    /** Când am început ultima încercare (proxy sau înregistrare); 0 = nu așteptăm nimic. */
    @Volatile
    private var waitingSince = 0L
    /** Am cerut noi anularea înregistrării; ignorăm „neînregistrat” care vine după. */
    @Volatile
    private var expectingUnregister = false
    private val prefs = context.getSharedPreferences("setari", Context.MODE_PRIVATE)

    /** Adresa ultimului dispozitiv la care ne-am conectat (pentru conectare automată). */
    val lastAddress: String?
        get() = prefs.getString("ultimul_dispozitiv", null)
    private val sender = Executors.newSingleThreadExecutor()

    @Volatile
    var host: BluetoothDevice? = null
        private set

    override val isConnected: Boolean
        get() = host != null

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            log("Android: HID app " + (if (registered) "registered" else "not registered") +
                (pluggedDevice?.let { " (device ${it.name ?: it.address})" } ?: ""))
            if (!registered && expectingUnregister) {
                // răspunsul la anularea cerută de noi înainte de o nouă înregistrare
                expectingUnregister = false
                return
            }
            this@HidManager.registered = registered
            if (registered) {
                main.removeCallbacks(watchdog)
                registerAttempts = 0
                waitingSince = 0
                if (host == null) onStatus("Ready. Pick a device and tap Connect.")
                val chosen = pendingConnect
                pendingConnect = null
                if (chosen != null) {
                    hid?.connect(chosen)
                } else {
                    // Laptopul/TV-ul încearcă adesea să se reconecteze singur. Îi lăsăm 2,5 secunde,
                    // ca să nu pornim două conexiuni în același timp (de aici veneau întreruperile).
                    val last = bondedDevices().firstOrNull { it.address == lastAddress }
                    if (last != null) {
                        onStatus("Waiting to reconnect to ${last.name ?: last.address}…")
                        main.postDelayed({
                            if (host == null && this@HidManager.registered) {
                                onStatus("Auto-connecting to ${last.name ?: last.address}…")
                                hid?.connect(last)
                            }
                        }, 2500)
                    }
                }
            } else {
                // Android a pierdut înregistrarea (alt program a preluat HID-ul, Bluetooth repornit etc.)
                host = null
                if (hid != null && adapter?.isEnabled == true) {
                    onStatus("HID registration lost, registering again…")
                    main.postDelayed({
                        if (!this@HidManager.registered && hid != null) {
                            registerAttempts = 0
                            registerHid()
                        }
                    }, 1000)
                } else {
                    onStatus("HID profile not registered")
                }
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
                    log("Mouse packet interval: $motionIntervalMs ms; post-connect delay: $warmupSec s; " +
                        "smooth start: " + if (smoothStart) "on" else "off")
                    // ținem minte când a fost folosit cu aplicația (pentru ordinea din listă)
                    prefs.edit()
                        .putString("ultimul_dispozitiv", device.address)
                        .putLong("folosit_${device.address}", System.currentTimeMillis())
                        .apply()
                    onStatus("Connected to ${device.name ?: device.address}")
                    if (warmupSec > 0) startWarmup(device)
                }
                BluetoothProfile.STATE_CONNECTING -> onStatus("Connecting…")
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host?.address == device.address) host = null
                    var lastedSec = 0.0
                    if (connectedAt > 0) {
                        lastedSec = (System.currentTimeMillis() - connectedAt) / 1000.0
                        log("Connection lasted %.1f s; rejected packets: %d".format(lastedSec, sendFails))
                        connectedAt = 0
                    }
                    // o conexiune care a ținut mai mult de 20 s resetează numărul de încercări
                    if (lastedSec > 20) reconnectAttempts = 0
                    if (!userDisconnected && reconnectAttempts < MAX_RECONNECTS && registered) {
                        reconnectAttempts++
                        onStatus("Connection dropped, reconnecting ($reconnectAttempts/$MAX_RECONNECTS)…")
                        // așteptăm puțin: poate laptopul se reconectează singur
                        main.postDelayed({
                            if (host == null && !userDisconnected && registered) hid?.connect(device)
                        }, 3000)
                    } else {
                        onStatus("Disconnected")
                    }
                }
                BluetoothProfile.STATE_DISCONNECTING -> log("Disconnecting…")
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            log("Host requests GET_REPORT type=$type id=$id")
            val size = when (id.toInt()) { 2 -> 4; 3 -> 1; else -> 8 }
            hid?.replyReport(device, type, id, ByteArray(size))
        }

        // Unele laptopuri (mai ales Windows) trimit SET_REPORT / SET_PROTOCOL la conectare și
        // închid legătura dacă nu primesc confirmare. Le confirmăm pe toate.
        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            log("Host sends SET_REPORT type=$type id=$id (${data.size} bytes)")
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            log("Host requests protocol " + if (protocol.toInt() == 0) "BOOT (simplified)" else "REPORT (normal)")
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) {
            log("Data from host: id=$reportId (${data.size} bytes)")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            log("Host \"unplugged the virtual cable\" (forgot the device)")
        }
    }

    /** Se poate apela de câte ori vrei; pornește serviciul HID o singură dată. */
    @Synchronized
    fun start() {
        listenBluetoothState()
        if (started) { onStatus(lastStatus); return }
        val a = adapter ?: return onStatus("This phone has no Bluetooth")
        if (!a.isEnabled) return onStatus("Bluetooth is off. Turn it on and the app will start by itself.")
        started = true
        if (registerAttempts == 0) registerAttempts = 1
        waitingSince = android.os.SystemClock.uptimeMillis()
        armWatchdog()
        log("Requesting HID service from Android")
        val ok = a.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                hid = proxy as BluetoothHidDevice
                log("HID service available")
                registerHid(firstTry = true)
            }

            override fun onServiceDisconnected(profile: Int) {
                main.removeCallbacks(watchdog)
                hid = null
                registered = false
                host = null
                started = false
                if (adapter?.isEnabled == true) {
                    onStatus("HID service stopped, restarting…")
                    registerAttempts = 0
                    main.postDelayed({ if (!started) start() }, 1500)
                } else {
                    onStatus("Bluetooth is off")
                }
            }
        }, BluetoothProfile.HID_DEVICE)
        if (!ok) log("Android refused the HID service request")
    }

    /** Înregistrează aplicația ca tastatură/mouse. La reîncercări anulează întâi înregistrarea veche. */
    private fun registerHid(firstTry: Boolean = false) {
        val h = hid ?: return
        if (!firstTry) {
            registerAttempts++
            onStatus("Registering HID… (attempt $registerAttempts/$MAX_REGISTER_ATTEMPTS)")
            try {
                expectingUnregister = true
                h.unregisterApp()
            } catch (e: Exception) {
                expectingUnregister = false
                log("Unregister failed: ${e.message}")
            }
        }
        waitingSince = android.os.SystemClock.uptimeMillis()
        armWatchdog()
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "BT Touchpad", "Keyboard and touchpad", "Android",
            BluetoothHidDevice.SUBCLASS1_COMBO, REPORT_MAP
        )
        // Fără setări QoS: limitau debitul și pe unele laptopuri touchpad-ul se bloca.
        val ok = try {
            h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
        } catch (e: Exception) {
            log("Register error: ${e.message}")
            false
        }
        if (ok) log("HID registration request sent (attempt $registerAttempts)")
        else log("Android rejected the HID registration request (attempt $registerAttempts)")
    }

    private fun armWatchdog() {
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, REGISTER_TIMEOUT_MS)
    }

    /** Dacă Android nu răspunde în 5 s, reîncercăm; după 3 încercări ne oprim și spunem ce să faci. */
    private val watchdog = Runnable {
        if (registered || adapter?.isEnabled != true) return@Runnable
        log("No answer from Android in ${REGISTER_TIMEOUT_MS / 1000} s")
        if (registerAttempts >= MAX_REGISTER_ATTEMPTS) {
            waitingSince = 0
            onStatus("HID did not start. Tap Connect to retry, or turn Bluetooth off and on.")
            return@Runnable
        }
        if (hid != null) {
            registerHid()
        } else {
            // serviciul HID nu a răspuns deloc: cerem altul
            registerAttempts++
            onStatus("Starting HID service… (attempt $registerAttempts/$MAX_REGISTER_ATTEMPTS)")
            synchronized(this) { started = false }
            start()
        }
    }

    /** Repornire forțată (din butonul Connect, când așteptarea durează prea mult). */
    private fun restartHid() {
        log("Forced HID restart")
        registerAttempts = 0
        if (hid != null) {
            registerHid()
        } else {
            synchronized(this) { started = false }
            start()
        }
    }

    // ---------- Bluetooth pornit / oprit ----------
    private var stateReceiverOn = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    if (!started && hid == null && lastStatus == "Bluetooth is off") return
                    main.removeCallbacks(watchdog)
                    hid?.let { h ->
                        try { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, h) } catch (_: Exception) {}
                    }
                    hid = null
                    registered = false
                    host = null
                    waitingSince = 0
                    synchronized(this@HidManager) { started = false }
                    onStatus("Bluetooth is off")
                }
                BluetoothAdapter.STATE_ON -> {
                    onStatus("Bluetooth is back on, restarting…")
                    registerAttempts = 0
                    main.postDelayed({ if (!started) start() }, 1000)
                }
            }
        }
    }

    private fun listenBluetoothState() {
        if (stateReceiverOn) return
        stateReceiverOn = true
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(stateReceiver, filter)
        }
    }

    /** Deconectare la cerere (butonul „Deconectează”). Serviciul rămâne pornit. */
    private var userDisconnected = false
    private var reconnectAttempts = 0

    override fun disconnect() {
        userDisconnected = true
        val h = hid ?: return
        host?.let { h.disconnect(it) }
    }

    fun bondedDevices(): List<BluetoothDevice> =
        adapter?.bondedDevices?.toList()?.sortedBy { it.name ?: it.address } ?: emptyList()

    /** Când a fost folosit ultima dată cu aplicația (0 = niciodată). */
    fun lastUsed(device: BluetoothDevice): Long {
        val t = prefs.getLong("folosit_${device.address}", 0L)
        // dispozitivul folosit înainte de versiunea asta n-are dată: îl punem totuși la „folosite”
        return if (t == 0L && device.address == lastAddress) 1L else t
    }

    fun connect(device: BluetoothDevice) {
        userDisconnected = false
        reconnectAttempts = 0
        val h = hid
        if (h == null || !registered) {
            pendingConnect = device
            val since = waitingSince
            val now = android.os.SystemClock.uptimeMillis()
            when {
                adapter?.isEnabled != true -> { onStatus("Bluetooth is off"); return }
                !started -> start()
                since == 0L || now - since > REGISTER_TIMEOUT_MS -> restartHid()
            }
            onStatus("Waiting for HID service…")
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

    override fun typeText(text: String) = sender.execute {
        for (c in KeyMap.normalize(text)) {
            val k = KeyMap.lookup(c) ?: continue
            pressRaw(k.first, k.second)
        }
    }

    override fun key(code: Int, mod: Int) = sender.execute { pressRaw(code, mod) }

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
        log("Waiting $sec s after connecting")
        fun tick(left: Int) {
            if (host?.address != device.address) return       // s-a deconectat între timp
            if (left <= 0) {
                onStatus("Connected to $name")
            } else {
                onStatus("Connected to $name — touchpad ready in $left s")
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

    override fun move(dx: Int, dy: Int, wheel: Int) {
        synchronized(motionLock) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now >= warmupUntil) {
                if (!smoothStart) {
                    firstMotionAfterConnect = false
                } else if (firstMotionAfterConnect) {
                    rampUntil = now + 1500
                    firstMotionAfterConnect = false
                    log("First movement after connecting: smooth start 1.5 s")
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
                if (sendFails == 1 || sendFails % 50 == 0) log("Mouse packet rejected ($sendFails times)")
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
    override fun setButton(button: Int, down: Boolean) {
        synchronized(motionLock) {
            buttons = if (down) buttons or button else buttons and button.inv()
            buttonsDirty = true
        }
    }

    /** Click complet: apasă, așteaptă puțin, eliberează. */
    override fun click(button: Int) = sender.execute {
        setButton(button, true)
        Thread.sleep(40)
        setButton(button, false)
    }

    /** bit: 0 Vol+, 1 Vol-, 2 Mute, 3 Play/Pauză, 4 următoarea, 5 anterioara, 6 derulare înainte, 7 înapoi */
    override fun media(bit: Int) = sender.execute {
        send(3, byteArrayOf((1 shl bit).toByte()))
        Thread.sleep(30)
        send(3, byteArrayOf(0))
    }

    // ---------- banda de scroll orizontal (se poate scoate cu totul împreună cu HScrollStrip) ----------
    /**
     * Prin Bluetooth trimitem Shift + rotiță: Windows și browserele o fac scroll orizontal.
     * (Un scroll orizontal „adevărat” ar cere alt descriptor HID, adică re-împerechere pe fiecare laptop.)
     */
    override fun hScroll(steps: Int) {
        if (steps == 0 || host == null) return
        if (android.os.SystemClock.uptimeMillis() < warmupUntil) return
        sender.execute {
            val w = steps.coerceIn(-127, 127)
            val b = synchronized(motionLock) { buttons }
            send(1, byteArrayOf(KeyMap.SHIFT.toByte(), 0, 0, 0, 0, 0, 0, 0))
            Thread.sleep(8)
            send(2, byteArrayOf(b.toByte(), 0, 0, w.toByte()))
            Thread.sleep(8)
            send(1, ByteArray(8))
        }
    }

    companion object {
        const val DEFAULT_INTERVAL = 40
        const val MAX_RECONNECTS = 3
        const val MAX_REGISTER_ATTEMPTS = 3
        const val REGISTER_TIMEOUT_MS = 5000L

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
