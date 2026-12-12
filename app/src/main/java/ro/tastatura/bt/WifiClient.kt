package ro.tastatura.bt

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi mode: talks to the small Windows app "BT Touchpad PC" in the same network.
 *
 * Discovery: the phone sends a UDP broadcast "BTTP?" on port 47800; every PC running the app
 * answers "BTTP! <id> <tcpPort> <name>". Then a TCP connection carries simple text commands,
 * one per line (M = move, W = wheel, H = horizontal wheel, B = buttons, K = key, T = text,
 * D = media, P = ping). The first time a phone connects, Windows asks on the PC screen
 * whether to allow it; after that it connects directly.
 *
 * One instance for the whole app (WifiClient.get), like HidManager.
 */
class WifiClient private constructor(private val context: Context) : Output {

    data class Pc(val id: String, val name: String, val ip: String, val port: Int)

    @Volatile
    var listener: ((String) -> Unit)? = null

    @Volatile
    override var lastStatus: String = "Wi-Fi mode: pick a computer and tap Connect."
        private set

    private fun onStatus(msg: String) {
        lastStatus = msg
        HidManager.get(context).log("Wi-Fi: $msg")
        listener?.invoke(msg)
    }

    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("setari", Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadExecutor()          // connect / disconnect
    private val writer = Executors.newSingleThreadExecutor()      // all writes, in order

    @Volatile private var socket: Socket? = null
    /** Separate UDP channel for mouse movement (optional, see useUdp). */
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var pcSupportsUdp = false
    private var wifiLock: WifiManager.WifiLock? = null

    /** Keep Wi-Fi in its fast mode while connected (no power-save naps). */
    var lowLatency: Boolean
        get() = prefs.getBoolean("wifi_low_latency", true)
        set(v) {
            prefs.edit().putBoolean("wifi_low_latency", v).apply()
            if (isConnected) { if (v) acquireWifiLock() else releaseWifiLock() }
        }

    /** Send mouse movement over UDP: a lost packet is skipped instead of holding up the rest. */
    var useUdp: Boolean
        get() = prefs.getBoolean("wifi_udp", false)
        set(v) {
            prefs.edit().putBoolean("wifi_udp", v).apply()
            if (v && isConnected && !pcSupportsUdp) {
                onStatus("UDP needs the new BT Touchpad PC (v1.25) on the computer – using TCP for now.")
            }
        }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                       else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "bttp:lowlatency").apply { setReferenceCounted(false); acquire() }
            HidManager.get(context).log("Wi-Fi: low-latency mode on")
        } catch (e: Exception) {
            HidManager.get(context).log("Wi-Fi: low-latency mode failed: ${e.message}")
        }
    }

    private fun releaseWifiLock() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }
    @Volatile private var out: OutputStream? = null
    @Volatile private var connectedPc: Pc? = null
    @Volatile private var userDisconnected = false
    private var reconnectAttempts = 0
    /** Every new connection attempt gets a number; old reader threads stop when it changes. */
    @Volatile private var session = 0

    override val isConnected: Boolean
        get() = connectedPc != null

    /** A random id for this phone, so the PC remembers it was allowed. */
    private val phoneId: String by lazy {
        prefs.getString("wifi_phone_id", null) ?: UUID.randomUUID().toString().replace("-", "").take(16)
            .also { prefs.edit().putString("wifi_phone_id", it).apply() }
    }

    // ---------------- computers we know ----------------

    /** PCs connected before, most recently used first. */
    fun knownPcs(): List<Pc> {
        val ids = prefs.getStringSet("wifi_pcs", emptySet()) ?: emptySet()
        return ids.mapNotNull { id ->
            val name = prefs.getString("wifi_pc_name_$id", null) ?: return@mapNotNull null
            val ip = prefs.getString("wifi_pc_ip_$id", null) ?: return@mapNotNull null
            Pc(id, name, ip, prefs.getInt("wifi_pc_port_$id", TCP_PORT))
        }.sortedByDescending { prefs.getLong("wifi_pc_used_${it.id}", 0L) }
    }

    val lastPcId: String?
        get() = prefs.getString("wifi_last_pc", null)

    private fun remember(pc: Pc, used: Boolean) {
        val ids = (prefs.getStringSet("wifi_pcs", emptySet()) ?: emptySet()).toMutableSet()
        ids += pc.id
        prefs.edit().apply {
            putStringSet("wifi_pcs", ids)
            putString("wifi_pc_name_${pc.id}", pc.name)
            putString("wifi_pc_ip_${pc.id}", pc.ip)
            putInt("wifi_pc_port_${pc.id}", pc.port)
            if (used) {
                putLong("wifi_pc_used_${pc.id}", System.currentTimeMillis())
                putString("wifi_last_pc", pc.id)
            }
        }.apply()
    }

    // ---------------- discovery ----------------

    /** Looks for PCs for about 1.5 s; the answer comes on the main thread. */
    fun discover(onDone: (List<Pc>) -> Unit) {
        Thread {
            val found = discoverBlocking()
            // known PCs get their new address (the router may have changed it)
            found.forEach { pc -> if (knownPcs().any { it.id == pc.id }) remember(pc, used = false) }
            main.post { onDone(found) }
        }.start()
    }

    private fun discoverBlocking(): List<Pc> {
        val found = LinkedHashMap<String, Pc>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = try { wifi.createMulticastLock("bttp").apply { acquire() } } catch (_: Exception) { null }
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 300
                val msg = "BTTP?".toByteArray()
                val targets = broadcastAddresses()
                val until = System.currentTimeMillis() + 1500
                var nextSend = 0L
                val buf = ByteArray(512)
                while (System.currentTimeMillis() < until) {
                    // we send a few times, in case one packet gets lost
                    if (System.currentTimeMillis() >= nextSend) {
                        for (t in targets) {
                            try { s.send(DatagramPacket(msg, msg.size, t, UDP_PORT)) } catch (_: Exception) {}
                        }
                        nextSend = System.currentTimeMillis() + 500
                    }
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val parts = String(p.data, 0, p.length, Charsets.UTF_8).trim().split(" ", limit = 4)
                        if (parts.size >= 4 && parts[0] == "BTTP!") {
                            val ip = p.address.hostAddress ?: continue
                            found[parts[1]] = Pc(parts[1], parts[3], ip, parts[2].toIntOrNull() ?: TCP_PORT)
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        } catch (e: Exception) {
            HidManager.get(context).log("Wi-Fi: search failed: ${e.message}")
        } finally {
            try { lock?.release() } catch (_: Exception) {}
        }
        return found.values.toList()
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val list = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast
                    if (ia.address is Inet4Address && b != null && b !in list) list += b
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    // ---------------- connection ----------------

    fun connect(pc: Pc) {
        userDisconnected = false
        reconnectAttempts = 0
        openConnection(pc)
    }

    /** At app start / switching to Wi-Fi: reconnect to the last computer, if it is around. */
    fun autoConnectLast() {
        if (isConnected) { onStatus(lastStatus); return }
        val last = knownPcs().firstOrNull { it.id == lastPcId } ?: return
        onStatus("Looking for ${last.name}…")
        discover { found ->
            if (isConnected || userDisconnected) return@discover
            val pc = found.firstOrNull { it.id == last.id }
            if (pc != null) connect(pc) else onStatus("${last.name} not found. Is BT Touchpad PC running on it?")
        }
    }

    private fun openConnection(pc: Pc) {
        val my = ++session
        io.execute {
            closeSocket()
            onStatus("Connecting to ${pc.name}…")
            var target = pc
            var s = tryOpen(target)
            if (s == null) {
                // maybe the PC got a new address: search once and retry
                discoverBlocking().firstOrNull { it.id == pc.id }?.let { fresh ->
                    if (fresh.ip != pc.ip || fresh.port != pc.port) {
                        target = fresh
                        s = tryOpen(fresh)
                    }
                }
            }
            val sock = s
            if (my != session) { try { sock?.close() } catch (_: Exception) {}; return@execute }
            if (sock == null) {
                onStatus("Cannot reach ${pc.name}. Same Wi-Fi? Is BT Touchpad PC running?")
                return@execute
            }
            try {
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val o = sock.getOutputStream()
                val name = (Build.MANUFACTURER + " " + Build.MODEL).replace("\n", " ").trim()
                o.write("HELLO $phoneId $name\n".toByteArray(Charsets.UTF_8))
                o.flush()
                // the first time, someone has to click "Yes" on the PC
                sock.soTimeout = 60_000
                onStatus("Waiting for ${target.name}… (first time: click Yes on the PC)")
                val answer = reader.readLine() ?: throw java.io.IOException("connection closed")
                if (my != session) { sock.close(); return@execute }
                if (!answer.startsWith("OK")) {
                    sock.close()
                    onStatus(if (answer.startsWith("DENIED")) "${target.name} refused the connection." else "Unexpected answer from PC")
                    return@execute
                }
                // a PC app that understands UDP movement answers "OK <name>|udp"
                val rest = answer.removePrefix("OK").trim()
                pcSupportsUdp = rest.endsWith("|udp")
                val pcName = rest.removeSuffix("|udp").trim().ifEmpty { target.name }
                val final = target.copy(name = pcName)
                sock.soTimeout = 0
                if (pcSupportsUdp) {
                    udp = try {
                        DatagramSocket().apply { connect(InetSocketAddress(target.ip, UDP_PORT)) }
                    } catch (_: Exception) { null }
                }
                socket = sock
                out = o
                connectedPc = final
                remember(final, used = true)
                reconnectAttempts = 0
                if (lowLatency) acquireWifiLock()
                val extra = when {
                    useUdp && pcSupportsUdp -> ", UDP"
                    useUdp -> " – update BT Touchpad PC for UDP"
                    else -> ""
                }
                onStatus("Connected to $pcName (Wi-Fi$extra)")
                startReader(sock, reader, final, my)
            } catch (e: Exception) {
                try { sock.close() } catch (_: Exception) {}
                if (my == session) onStatus("Connection to ${target.name} failed: ${e.message}")
            }
        }
    }

    private fun tryOpen(pc: Pc): Socket? = try {
        Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(pc.ip, pc.port), 3000)
        }
    } catch (_: Exception) {
        null
    }

    /** Reads until the connection ends; then reconnects a few times unless you disconnected. */
    private fun startReader(sock: Socket, reader: BufferedReader, pc: Pc, my: Int) {
        Thread {
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("BYE")) break
                }
            } catch (_: Exception) {
            }
            if (my != session) return@Thread
            connectionLost(pc)
        }.start()
    }

    private fun connectionLost(pc: Pc) {
        closeSocket()
        if (!userDisconnected && reconnectAttempts < MAX_RECONNECTS) {
            reconnectAttempts++
            onStatus("Connection to ${pc.name} dropped, reconnecting ($reconnectAttempts/$MAX_RECONNECTS)…")
            main.postDelayed({ if (!isConnected && !userDisconnected) openConnection(pc) }, 2000)
        } else {
            onStatus("Disconnected from ${pc.name}")
        }
    }

    private fun closeSocket() {
        connectedPc = null
        out = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        try { udp?.close() } catch (_: Exception) {}
        udp = null
        releaseWifiLock()
        synchronized(motionLock) { accX = 0; accY = 0; accW = 0 }
    }

    override fun disconnect() {
        userDisconnected = true
        val pc = connectedPc
        session++
        io.execute {
            try { out?.write("BYE\n".toByteArray()); out?.flush() } catch (_: Exception) {}
            closeSocket()
            onStatus(if (pc != null) "Disconnected from ${pc.name}" else "Disconnected")
        }
    }

    // ---------------- sending ----------------

    private fun sendLine(line: String) {
        val o = out ?: return
        writer.execute {
            try {
                o.write((line + "\n").toByteArray(Charsets.UTF_8))
                o.flush()
            } catch (_: Exception) {
                // the reader thread notices the broken connection and reconnects
                try { socket?.close() } catch (_: Exception) {}
            }
        }
    }

    // mouse movement is collected and sent every 8 ms, like over Bluetooth
    private val motionLock = Any()
    private var accX = 0
    private var accY = 0
    private var accW = 0

    private val flusher = Executors.newSingleThreadScheduledExecutor().also {
        it.scheduleAtFixedRate({ flush() }, 8, 8, TimeUnit.MILLISECONDS)
        // keep-alive: the PC drops a phone that stays silent too long
        it.scheduleAtFixedRate({ if (isConnected) sendLine("P") }, 3, 3, TimeUnit.SECONDS)
    }

    private fun flush() {
        val x: Int
        val y: Int
        val w: Int
        synchronized(motionLock) {
            if (accX == 0 && accY == 0 && accW == 0) return
            x = accX; y = accY; w = accW
            accX = 0; accY = 0; accW = 0
        }
        if (!isConnected) return
        val u = udp
        if (useUdp && u != null) {
            try {
                val sb = StringBuilder("U")
                if (x != 0 || y != 0) sb.append(" M $x $y")
                if (w != 0) sb.append(" W $w")
                val b = sb.toString().toByteArray(Charsets.UTF_8)
                u.send(DatagramPacket(b, b.size))
                return
            } catch (_: Exception) {
                // fall back to TCP for this packet
            }
        }
        if (x != 0 || y != 0) sendLine("M $x $y")
        if (w != 0) sendLine("W $w")
    }

    override fun move(dx: Int, dy: Int, wheel: Int) {
        synchronized(motionLock) { accX += dx; accY += dy; accW += wheel }
    }

    private var buttons = 0

    override fun setButton(button: Int, down: Boolean) {
        val b = synchronized(motionLock) {
            buttons = if (down) buttons or button else buttons and button.inv()
            buttons
        }
        flush()                      // movement before the click goes first
        sendLine("B $b")
    }

    override fun click(button: Int) {
        setButton(button, true)
        main.postDelayed({ setButton(button, false) }, 40)
    }

    override fun key(code: Int, mod: Int) = sendLine("K $code $mod")

    /** Text goes as real characters, so diacritics (ă, ș, ț) work over Wi-Fi. */
    override fun typeText(text: String) {
        val parts = text.split('\n')
        parts.forEachIndexed { i, part ->
            if (part.isNotEmpty()) sendLine("T " + part.replace("\r", ""))
            if (i < parts.size - 1) key(KeyMap.ENTER, 0)
        }
    }

    override fun media(bit: Int) = sendLine("D $bit")

    override fun hScroll(steps: Int) {
        if (steps != 0) { flush(); sendLine("H $steps") }
    }

    companion object {
        const val UDP_PORT = 47800
        const val TCP_PORT = 47801
        const val MAX_RECONNECTS = 3

        @Volatile
        private var instance: WifiClient? = null

        fun get(context: Context): WifiClient =
            instance ?: synchronized(this) {
                instance ?: WifiClient(context.applicationContext).also { instance = it }
            }
    }
}
