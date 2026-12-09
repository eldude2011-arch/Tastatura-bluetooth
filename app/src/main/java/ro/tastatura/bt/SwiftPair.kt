package ro.tastatura.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * Swift Pair (Windows 10/11): telefonul trimite un semnal Bluetooth LE cu secțiunea Microsoft,
 * iar laptopurile din apropiere arată notificarea „New BT Touchpad found” cu buton de Connect.
 *
 * Folosim varianta „împerechere prin Bluetooth clasic” (sub-scenariul 0x01), pentru că tastatura
 * și mouse-ul merg pe Bluetooth clasic. Varianta asta cere adresa Bluetooth a telefonului,
 * pe care Android n-o dă aplicațiilor, așa că utilizatorul o introduce o singură dată.
 */
@SuppressLint("MissingPermission")
object SwiftPair {

    private const val PREF_MAC = "adresa_bt_telefon"
    private const val MICROSOFT_ID = 0x0006
    private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var appContext: Context? = null

    /** Adresa salvată, sau null dacă n-a fost introdusă încă. */
    fun savedMac(context: Context): String? =
        context.getSharedPreferences("setari", Context.MODE_PRIVATE).getString(PREF_MAC, null)

    /** Normalizează și verifică adresa; întoarce null dacă nu e validă. */
    fun normalizeMac(text: String): String? {
        val clean = text.trim().uppercase().replace('-', ':')
        val withColons = if (!clean.contains(':') && clean.length == 12)
            clean.chunked(2).joinToString(":") else clean
        if (!MAC_REGEX.matches(withColons)) return null
        if (withColons == "02:00:00:00:00:00" || withColons == "00:00:00:00:00:00") return null
        return withColons
    }

    /** Caută o adresă Bluetooth oriunde într-un text (de ex. ce ai copiat din Setări). */
    fun findMacIn(text: CharSequence?): String? {
        if (text == null) return null
        val m = Regex("([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}").find(text) ?: return null
        return normalizeMac(m.value)
    }

    private val OCR_MAC = Regex("([0-9A-FO]{2}\\s?[:\\-.]\\s?){5}[0-9A-FO]{2}")

    /**
     * Caută adresa Bluetooth în textul recunoscut dintr-o captură de ecran.
     * Pe ecranul „Informații stare” e și adresa Wi-Fi, deci luăm prima adresă de după
     * rândul care conține „Bluetooth”. Dacă nu găsim eticheta, acceptăm doar o adresă unică.
     */
    fun findMacInScreenshotLines(lines: List<String>): String? {
        fun macIn(line: String): String? {
            val m = OCR_MAC.find(line.uppercase()) ?: return null
            val cleaned = m.value.replace('O', '0').replace(Regex("\\s"), "")
                .replace('-', ':').replace('.', ':')
            return normalizeMac(cleaned)
        }
        val label = lines.indexOfFirst { it.contains("bluetooth", ignoreCase = true) }
        if (label >= 0) {
            for (i in label until minOf(lines.size, label + 4)) macIn(lines[i])?.let { return it }
        }
        val all = lines.mapNotNull { macIn(it) }.distinct()
        return all.singleOrNull()
    }

    /**
     * Încearcă să citească singură adresa telefonului. Pe Android 6+ sistemul o ascunde de obicei,
     * deci de cele mai multe ori întoarce null; pe unele telefoane mai vechi merge.
     */
    @SuppressLint("HardwareIds")
    fun detectMac(context: Context): String? {
        val tries = mutableListOf<() -> String?>()
        tries += {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.address
        }
        tries += {
            android.provider.Settings.Secure.getString(context.contentResolver, "bluetooth_address")
        }
        tries += {
            // metoda veche prin reflecție (blocată pe Android-urile noi, dar nu strică să încercăm)
            val a = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            val f = a.javaClass.getDeclaredField("mService").apply { isAccessible = true }
            val svc = f.get(a)
            svc?.javaClass?.getMethod("getAddress")?.invoke(svc) as? String
        }
        for (t in tries) {
            val found = try { t() } catch (_: Throwable) { null }
            val mac = found?.let { normalizeMac(it) }
            if (mac != null) return mac
        }
        return null
    }

    fun saveMac(context: Context, mac: String) {
        context.getSharedPreferences("setari", Context.MODE_PRIVATE)
            .edit().putString(PREF_MAC, mac).apply()
    }

    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            log("Swift Pair: advertising started (Windows can now show the pop-up)")
        }

        override fun onStartFailure(errorCode: Int) {
            active = false
            val reason = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "data too large"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "not supported by this phone"
                else -> "internal error"
            }
            log("Swift Pair: could not start ($reason)")
        }
    }

    /** Pornește semnalul pentru [seconds] secunde (cât e telefonul vizibil). */
    fun start(context: Context, seconds: Int) {
        val ctx = context.applicationContext
        appContext = ctx
        val mac = savedMac(ctx) ?: return log("Swift Pair: phone Bluetooth address not set")
        val adv = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter?.bluetoothLeAdvertiser
            ?: return log("Swift Pair: this phone cannot send Bluetooth LE advertisements")

        stop()

        // Adresa în ordine inversă (little endian), cum cere Microsoft.
        val macBytes = mac.split(":").map { it.toInt(16).toByte() }.reversed()
        // Class of Device: periferic (0x05), tastatură + mouse (0xC0) => C0 05 00
        val cod = byteArrayOf(0xC0.toByte(), 0x05, 0x00)
        val name = "BT Touchpad".toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(
            0x03,            // Microsoft Beacon ID (Swift Pair)
            0x01,            // sub-scenariu: împerechere prin Bluetooth clasic (BR/EDR)
            0x80.toByte()    // octet RSSI rezervat
        ) + macBytes + cod + name

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY) // ~100 ms, recomandat
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(MICROSOFT_ID, payload)
            .build()
        try {
            adv.startAdvertising(settings, data, callback)
            active = true
            main.postDelayed(stopRunnable, seconds * 1000L)
        } catch (e: Exception) {
            log("Swift Pair: error ${e.message}")
        }
    }

    private val stopRunnable = Runnable { stop(); log("Swift Pair: stopped (visibility time over)") }

    /** Oprește semnalul (la expirare sau după ce un laptop s-a conectat). */
    fun stop() {
        main.removeCallbacks(stopRunnable)
        if (!active) return
        active = false
        val ctx = appContext ?: return
        try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
                .adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback)
        } catch (_: Exception) {
        }
    }

    val isActive: Boolean get() = active

    private fun log(msg: String) {
        appContext?.let { HidManager.get(it).log(msg) }
    }
}
