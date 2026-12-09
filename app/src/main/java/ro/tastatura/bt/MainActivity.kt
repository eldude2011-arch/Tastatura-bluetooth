package ro.tastatura.bt

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView

@SuppressLint("MissingPermission", "SetTextI18n", "ClickableViewAccessibility")
class MainActivity : Activity() {

    private lateinit var hid: HidManager
    private lateinit var status: TextView
    private lateinit var spinner: Spinner
    private var devices: List<BluetoothDevice> = emptyList()
    private var ignoreChanges = false

    private lateinit var intervalLabel: TextView
    private lateinit var intervalSeek: SeekBar
    private lateinit var warmupLabel: TextView
    private lateinit var warmupSeek: SeekBar
    private lateinit var smoothCheck: CheckBox
    private var syncing = false

    /** Setările ținute pe dispozitiv arată valorile dispozitivului conectat acum. */
    private fun syncIntervalSeek() {
        syncing = true
        val ms = hid.motionIntervalMs
        intervalSeek.progress = (ms - 8).coerceIn(0, 52)
        intervalLabel.text = "Interval: $ms ms"
        warmupSeek.progress = hid.warmupSec.coerceIn(0, 5)
        warmupLabel.text = "Post-connect delay: ${hid.warmupSec} s"
        smoothCheck.isChecked = hid.smoothStart
        syncing = false
    }

    private lateinit var input: EditText
    // Caracter invizibil ținut mereu la începutul casetei, ca Backspace să meargă și când pare goală.
    private val marker = "\u200B"
    private var lastText = marker

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hid = HidManager.get(this)
        // pe ecranul blocat: aplicația apare peste lock screen dacă opțiunea e pornită
        setShowWhenLocked(getSharedPreferences("setari", MODE_PRIVATE).getBoolean("lock_screen", true))
        setContentView(buildUi())
        status.text = hid.lastStatus
        hid.listener = { msg -> runOnUiThread { status.text = msg; syncIntervalSeek() } }

        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_ADVERTISE
        }
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        startHid()
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(rc, perms, results)
        if (rc == RC_IMAGES) {
            // fără acces la poze alegi captura din galerie
            if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) openSettingsForScreenshot()
            else pickScreenshot()
            return
        }
        // notificările sunt opționale; contează doar permisiunile Bluetooth
        val btOk = Build.VERSION.SDK_INT < 31 || listOf(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE
        ).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (btOk) {
            startHid()
        } else {
            status.text = "The app cannot work without Bluetooth permission."
        }
    }

    // ---------------- butoanele fizice de volum ----------------

    private var volumeKeysToHost = true

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeKeysToHost && hid.host != null) {
            when (keyCode) {
                // fiecare apăsare (și repetarea când ții apăsat) schimbă volumul pe dispozitiv
                KeyEvent.KEYCODE_VOLUME_UP -> { hid.media(HidManager.MEDIA_VOL_UP); return true }
                KeyEvent.KEYCODE_VOLUME_DOWN -> { hid.media(HidManager.MEDIA_VOL_DOWN); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeKeysToHost && hid.host != null &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) return true   // nu lăsăm telefonul să-și schimbe propriul volum
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        // NU închidem legătura: rămâne deschisă cât timp aplicația trăiește în fundal,
        // ca la revenire să meargă imediat. Doar ne dezabonăm de la mesaje.
        hid.listener = null
        super.onDestroy()
    }

    private fun startHid() {
        hid.start()
        KeepAliveService.start(this)
        refreshDevices()
    }

    private fun refreshDevices() {
        devices = hid.bondedDevices()
        val names = devices.map { it.name ?: it.address }
            .ifEmpty { listOf("(no paired devices)") }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        // selectăm automat ultimul dispozitiv folosit
        val last = devices.indexOfFirst { it.address == hid.lastAddress }
        if (last >= 0) spinner.setSelection(last)
    }

    // ---------------- interfață ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        // ---- meniul ascuns: conexiune + setări + taste speciale ----
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(0xFF1E1E1E.toInt())
            setPadding(12, 8, 12, 8)
        }

        // rândul de sus, mereu vizibil: starea conexiunii + butonul de meniu
        status = TextView(this).apply { text = "Starting…"; textSize = 14f; maxLines = 2 }
        val menuBtn = btn("☰ Menu") {}
        menuBtn.setOnClickListener {
            val open = menu.visibility != View.VISIBLE
            menu.visibility = if (open) View.VISIBLE else View.GONE
            menuBtn.text = if (open) "✕ Close" else "☰ Menu"
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(menuBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        root.addView(menu, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        spinner = Spinner(this)
        menu.addView(spinner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        menu.addView(row(
            btn("Connect") {
                devices.getOrNull(spinner.selectedItemPosition)?.let {
                    KeepAliveService.start(this)
                    hid.connect(it)
                }
            },
            btn("Disconnect") {
                hid.disconnect()
                KeepAliveService.stop(this)
            },
            btn("↻ List") { refreshDevices() },
            btn("Make visible") { makeVisible() }
        ))

        val touchpad = TouchpadView(this, hid)
        val prefs = getSharedPreferences("setari", MODE_PRIVATE)
        // bara 0..25  =>  sensibilitate 0.5 … 3.0
        val savedStep = prefs.getInt("sensibilitate", 5)
        touchpad.sensitivity = 0.5f + savedStep / 10f
        val sensLabel = TextView(this).apply { text = "Sensitivity: %.1f".format(touchpad.sensitivity) }
        val seek = SeekBar(this).apply {
            max = 25
            progress = savedStep
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    touchpad.sensitivity = 0.5f + value / 10f
                    sensLabel.text = "Sensitivity: %.1f".format(touchpad.sensitivity)
                    prefs.edit().putInt("sensibilitate", value).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        menu.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(sensLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(seek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })

        // interval între pachete: 8 … 60 ms, ținut minte separat pentru fiecare dispozitiv
        intervalLabel = TextView(this)
        intervalSeek = SeekBar(this).apply {
            max = 52
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    val ms = 8 + value
                    intervalLabel.text = "Interval: $ms ms"
                    if (fromUser) hid.setMotionInterval(ms)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        menu.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(intervalLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(intervalSeek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // pauză după conectare: 0 … 5 s (0 = fără pauză), ținută minte pentru fiecare dispozitiv
        warmupLabel = TextView(this)
        warmupSeek = SeekBar(this).apply {
            max = 5
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    warmupLabel.text = "Post-connect delay: $value s"
                    if (fromUser) hid.setWarmup(value)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        menu.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(warmupLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(warmupSeek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // pornire lină: primele pachete după o pauză pleacă mai rar (se poate opri, pe dispozitiv)
        smoothCheck = CheckBox(this).apply {
            text = "Smooth start (cursor starts slower after a pause)"
            setOnCheckedChangeListener { _, checked -> if (!syncing) hid.setSmoothStart(checked) }
        }
        menu.addView(smoothCheck)
        menu.addView(TextView(this).apply {
            text = "Interval, delay and smooth start are saved for the currently connected device."
            textSize = 12f
        })
        syncIntervalSeek()

        volumeKeysToHost = prefs.getBoolean("volum_fizic", true)
        menu.addView(CheckBox(this).apply {
            text = "Phone volume buttons control the device"
            isChecked = volumeKeysToHost
            setOnCheckedChangeListener { _, checked ->
                volumeKeysToHost = checked
                prefs.edit().putBoolean("volum_fizic", checked).apply()
            }
        })
        menu.addView(CheckBox(this).apply {
            text = "Work on lock screen (no unlock needed)"
            isChecked = prefs.getBoolean("lock_screen", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("lock_screen", checked).apply()
                setShowWhenLocked(checked)
            }
        })
        menu.addView(row(
            btn("Connection log") { showLog() },
            btn("Swift Pair (beta)") { startSwiftPair() }.apply {
                // apăsare lungă: schimbi adresa Bluetooth a telefonului
                setOnLongClickListener { askPhoneMac { startSwiftPair() }; true }
            }
        ), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- mereu vizibile: caseta de scris, butoanele media, touchpad-ul și click-urile ----
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(buildInput(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(btn("⏎ Enter") { enter() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(btn("Clear") { clearBox() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })

        root.addView(row(
            btn("Esc") { hid.key(KeyMap.ESC) },
            btn("Mute") { hid.media(HidManager.MEDIA_MUTE) },
            // săgeata stângă e săgeata dreaptă oglindită, ca să aibă exact aceeași mărime
            repeatBtn("→") { hid.key(KeyMap.LEFT) }.apply { scaleX = -1f },
            repeatBtn("→") { hid.key(KeyMap.RIGHT) },
            btn("⏯") { hid.media(HidManager.MEDIA_PLAY) }
        ))

        root.addView(
            touchpad,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = 8; bottomMargin = 12 }
        )

        root.addView(row(
            holdBtn("Left click", 1),
            holdBtn("Right click", 2)
        ))
        return root
    }

    /** Deschide tastatura telefonului pe caseta de scris. */
    private fun showKeyboard() {
        input.requestFocus()
        input.setSelection(input.text.length)
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun buildInput(): EditText = EditText(this).apply {
        input = this
        hint = "Tap here and type"
        // fără autocorectare, ca fiecare literă să plece imediat; mai multe rânduri, Enter = rând nou
        inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        maxLines = 4
        setText(marker)
        setSelection(marker.length)

        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (ignoreChanges) return
                val new = s.toString()
                val old = lastText

                // ce s-a schimbat față de data trecută: partea comună de la început rămâne,
                // restul vechi se șterge (Backspace) și restul nou se scrie
                var common = 0
                while (common < old.length && common < new.length && old[common] == new[common]) common++
                val deleted = old.length - common
                val added = new.substring(common).replace(marker, "")
                repeat(deleted) { hid.key(KeyMap.BACKSPACE) }
                if (added.isNotEmpty()) hid.typeText(added)

                // marcajul invizibil trebuie să rămână la început; textul foarte lung se scurtează
                var fixed = new
                if (!fixed.startsWith(marker)) fixed = marker + fixed.replace(marker, "")
                if (fixed.length > 1500) fixed = marker + fixed.takeLast(1000)
                if (fixed != new) {
                    ignoreChanges = true
                    s.replace(0, s.length, fixed)
                    input.setSelection(fixed.length)
                    ignoreChanges = false
                }
                lastText = fixed
            }
        })
    }

    // ---------------- butoanele ⌫, ⏎ și Golește lucrează prin casetă ----------------

    private fun backspace() {
        val t = input.text
        if (t.length > marker.length) {
            t.delete(t.length - 1, t.length)      // caseta trimite singură Backspace
            input.setSelection(input.text.length)
        } else {
            hid.key(KeyMap.BACKSPACE)              // caseta e goală: trimitem direct
        }
    }

    private fun enter() {
        input.text.append("\n")                   // caseta trimite singură Enter
        input.setSelection(input.text.length)
    }

    /** Golește doar caseta de pe telefon; pe dispozitiv nu se șterge nimic. */
    private fun clearBox() {
        ignoreChanges = true
        input.setText(marker)
        input.setSelection(marker.length)
        lastText = marker
        ignoreChanges = false
    }

    /** Face telefonul vizibil 120 s (modul obișnuit, fără Swift Pair). */
    private fun makeVisible() {
        startActivity(
            Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, VISIBLE_SECONDS)
        )
    }

    /**
     * Swift Pair (beta): face telefonul vizibil și trimite semnalul la care laptopurile
     * cu Windows din apropiere arată pop-up-ul „New BT Touchpad found”.
     */
    private fun startSwiftPair() {
        if (SwiftPair.savedMac(this) == null) {
            val auto = SwiftPair.detectMac(this)
            if (auto != null) {
                SwiftPair.saveMac(this, auto)
                hid.log("Swift Pair: phone address detected automatically ($auto)")
            } else {
                askPhoneMac { startSwiftPair() }
                return
            }
        }
        makeVisible()
        SwiftPair.start(this, VISIBLE_SECONDS)
    }

    // ---------- adresa Bluetooth a telefonului (Android n-o dă aplicațiilor) ----------
    private var macDialog: android.app.AlertDialog? = null
    private var macField: EditText? = null
    private var macThen: (() -> Unit)? = null
    /** Când am trimis utilizatorul să facă o captură (secunde, ca în MediaStore); 0 = nu așteptăm. */
    private var screenshotWaitSince = 0L

    private val imagePermission: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
                else Manifest.permission.READ_EXTERNAL_STORAGE

    /** Adresa a fost găsită: o completează, o salvează și continuă. */
    private fun macFound(mac: String, source: String) {
        macField?.setText(mac)
        SwiftPair.saveMac(this, mac)
        hid.log("Swift Pair: phone address taken from $source ($mac)")
        android.widget.Toast.makeText(this, "Bluetooth address saved: $mac", android.widget.Toast.LENGTH_SHORT).show()
        val then = macThen
        macDialog?.dismiss()
        then?.invoke()
    }

    /** Dacă în clipboard e o adresă Bluetooth, o folosește. */
    private fun tryMacFromClipboard() {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val text = try { cm.primaryClip?.getItemAt(0)?.coerceToText(this) } catch (_: Exception) { null }
        SwiftPair.findMacIn(text)?.let { macFound(it, "clipboard") }
    }

    /** „Find automatically”: cere accesul la poze (o dată), apoi deschide Despre telefon. */
    private fun findAutomatically() {
        if (checkSelfPermission(imagePermission) == PackageManager.PERMISSION_GRANTED) {
            openSettingsForScreenshot()
        } else {
            requestPermissions(arrayOf(imagePermission), RC_IMAGES)
        }
    }

    private fun openSettingsForScreenshot() {
        screenshotWaitSince = System.currentTimeMillis() / 1000 - 2
        android.widget.Toast.makeText(
            this, "Open Status information, take a screenshot, then press Back",
            android.widget.Toast.LENGTH_LONG
        ).show()
        try {
            startActivity(Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
        }
    }

    /** Alegi manual captura din galerie (dacă n-ai dat acces la poze sau n-a găsit-o). */
    private fun pickScreenshot() {
        screenshotWaitSince = 0
        try {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), RC_PICK)
        } catch (e: Exception) {
            hid.log("Cannot open gallery: ${e.message}")
        }
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == RC_PICK && resultCode == RESULT_OK) {
            data?.data?.let { readMacFromImage(it, fromPicker = true) }
        }
    }

    /** La revenirea din Setări: caută cea mai nouă captură de ecran făcută între timp. */
    private fun checkNewestScreenshot(retry: Boolean = true) {
        val since = screenshotWaitSince
        if (since == 0L) return
        var uri: android.net.Uri? = null
        try {
            val col = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            contentResolver.query(
                col,
                arrayOf(android.provider.MediaStore.Images.Media._ID),
                "${android.provider.MediaStore.Images.Media.DATE_ADDED} >= ?",
                arrayOf(since.toString()),
                "${android.provider.MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                if (c.moveToFirst()) uri = android.content.ContentUris.withAppendedId(col, c.getLong(0))
            }
        } catch (e: Exception) {
            hid.log("Cannot read screenshots: ${e.message}")
        }
        val found = uri
        if (found != null) {
            screenshotWaitSince = 0
            readMacFromImage(found, fromPicker = false)
        } else if (retry) {
            // galeria are nevoie uneori de o secundă ca să vadă captura nouă
            macField?.postDelayed({ checkNewestScreenshot(retry = false) }, 1500)
        } else {
            android.widget.Toast.makeText(
                this, "No new screenshot found. Try again, or tap \"Pick screenshot\".",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Recunoaște textul din imagine (pe telefon, fără internet) și caută adresa Bluetooth. */
    private fun readMacFromImage(uri: android.net.Uri, fromPicker: Boolean) {
        val image = try {
            com.google.mlkit.vision.common.InputImage.fromFilePath(this, uri)
        } catch (e: Exception) {
            hid.log("Cannot open image: ${e.message}")
            return
        }
        val recognizer = com.google.mlkit.vision.text.TextRecognition.getClient(
            com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS
        )
        recognizer.process(image)
            .addOnSuccessListener { result ->
                // rândurile în ordinea de pe ecran, de sus în jos
                val lines = result.textBlocks.flatMap { it.lines }
                    .sortedBy { it.boundingBox?.top ?: 0 }
                    .map { it.text }
                val mac = SwiftPair.findMacInScreenshotLines(lines)
                if (mac != null) {
                    macFound(mac, if (fromPicker) "picked image" else "screenshot")
                } else {
                    hid.log("Swift Pair: no Bluetooth address found in the image")
                    android.widget.Toast.makeText(
                        this,
                        "No Bluetooth address found in the image. Make sure the screenshot shows " +
                            "\"Bluetooth address\" on the Status information screen.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
            .addOnFailureListener { e -> hid.log("Text recognition failed: ${e.message}") }
            .addOnCompleteListener { recognizer.close() }
    }

    /** Cere o singură dată adresa Bluetooth a telefonului. */
    private fun askPhoneMac(then: () -> Unit) {
        val field = EditText(this).apply {
            hint = "AA:BB:CC:DD:EE:FF"
            setText(SwiftPair.savedMac(this@MainActivity) ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val info = TextView(this).apply {
            text = "Swift Pair shows a \"Connect\" pop-up on nearby Windows laptops. " +
                "It needs this phone's Bluetooth address.\n\n" +
                "Tap \"Find automatically\", open Status information, take a screenshot " +
                "and press Back: the app reads the address by itself.\n\n" +
                "You only do this once. Long-press \"Swift Pair (beta)\" to change it."
            setPadding(0, 0, 0, 24)
        }
        fun dialogBtn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            styleButton(this)
            setOnClickListener { onClick() }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(info)
            addView(dialogBtn("Find automatically") { findAutomatically() },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(dialogBtn("Pick screenshot") { pickScreenshot() },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 12 })
            addView(TextView(this@MainActivity).apply {
                text = "Or type it:"
                setPadding(0, 32, 0, 0)
            })
            addView(field)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Phone Bluetooth address")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        macDialog = dialog
        macField = field
        macThen = then
        // la revenirea din Setări sau din galerie, dialogul primește din nou focus
        field.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if (focused && macDialog?.isShowing == true) field.post {
                if (screenshotWaitSince > 0) checkNewestScreenshot() else tryMacFromClipboard()
            }
        }
        dialog.setOnDismissListener {
            macDialog = null; macField = null; macThen = null; screenshotWaitSince = 0
        }
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val mac = SwiftPair.normalizeMac(field.text.toString())
                if (mac == null) {
                    field.error = "Invalid address (format AA:BB:CC:DD:EE:FF)"
                } else {
                    SwiftPair.saveMac(this, mac)
                    dialog.dismiss()
                    then()
                }
            }
        }
        dialog.show()
    }

    /** Arată jurnalul de conexiune, cu buton de copiere (ca să mi-l poți trimite). */
    private fun showLog() {
        val text = hid.logText.ifEmpty { "(log is empty)" }
        val tv = TextView(this).apply {
            this.text = text
            setTextIsSelectable(true)
            textSize = 12f
            setPadding(32, 24, 32, 24)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Connection log")
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("jurnal", text))
            }
            .setNegativeButton("Close", null)
            .show()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /**
     * Rând de butoane egale. Fără aliniere după textul butoanelor (altfel un buton cu text
     * pe două rânduri, ca „Deconectează”, coboară față de celelalte) și toate cu aceeași înălțime.
     */
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        val m = dp(2)
        views.forEach {
            addView(it, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { setMargins(m, m, m, m) })
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * Aspectul comun al butoanelor: colțuri ușor rotunjite, contur subțire gri deschis
     * și un ușor relief (mai luminos sus, mai închis jos); apăsat, relieful se inversează.
     */
    private fun styleButton(b: Button) {
        fun shape(top: Long, bottom: Long, stroke: Long) = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top.toInt(), bottom.toInt())
        ).apply {
            cornerRadius = dp(8).toFloat()
            setStroke(maxOf(1, dp(1)), stroke.toInt())
        }
        b.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(0xFF262626, 0xFF3A3A3A, 0xFFA0A0A0))
            addState(intArrayOf(), shape(0xFF545454, 0xFF333333, 0xFF808080))
        }
        b.setTextColor(0xFFFFFFFF.toInt())
        b.minHeight = dp(44)
        b.minimumHeight = dp(44)
        b.gravity = Gravity.CENTER
    }

    /** Buton de mouse care rămâne apăsat cât ții degetul pe el (pentru drag and drop). */
    /**
     * Buton care se repetă cât îl ții apăsat (ca o tastă ținută apăsată):
     * o apăsare imediat, apoi după 0,4 s câte una la fiecare 0,12 s, până ridici degetul.
     */
    private fun repeatBtn(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        styleButton(this)
        setPadding(0, 0, 0, 0)
        val repeater = object : Runnable {
            override fun run() {
                action()
                postDelayed(this, 120)
            }
        }
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    action()
                    postDelayed(repeater, 400)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> removeCallbacks(repeater)
            }
            false
        }
    }

    private fun holdBtn(label: String, button: Int) = Button(this).apply {
        text = label
        isAllCaps = false
        styleButton(this)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> hid.setButton(button, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> hid.setButton(button, false)
            }
            false
        }
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        styleButton(this)
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick() }
    }

    companion object {
        /** Cât timp e telefonul vizibil și trimite semnalul Swift Pair. */
        const val VISIBLE_SECONDS = 120
        private const val RC_IMAGES = 2
        private const val RC_PICK = 3
    }
}
