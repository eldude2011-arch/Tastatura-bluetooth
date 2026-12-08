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
        warmupLabel.text = "Pauză după conectare: ${hid.warmupSec} s"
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
        // notificările sunt opționale; contează doar permisiunile Bluetooth
        val btOk = Build.VERSION.SDK_INT < 31 || listOf(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE
        ).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (btOk) {
            startHid()
        } else {
            status.text = "Fără permisiunea Bluetooth aplicația nu poate funcționa."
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
            .ifEmpty { listOf("(niciun dispozitiv asociat)") }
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
        status = TextView(this).apply { text = "Pornire…"; textSize = 14f; maxLines = 2 }
        val menuBtn = btn("☰ Meniu") {}
        menuBtn.setOnClickListener {
            val open = menu.visibility != View.VISIBLE
            menu.visibility = if (open) View.VISIBLE else View.GONE
            menuBtn.text = if (open) "✕ Închide" else "☰ Meniu"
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
            btn("Conectează") {
                devices.getOrNull(spinner.selectedItemPosition)?.let {
                    KeepAliveService.start(this)
                    hid.connect(it)
                }
            },
            btn("Deconectează") {
                hid.disconnect()
                KeepAliveService.stop(this)
            },
            btn("↻ Listă") { refreshDevices() },
            btn("Fă vizibil") {
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                )
            }
        ))

        val touchpad = TouchpadView(this, hid)
        val prefs = getSharedPreferences("setari", MODE_PRIVATE)
        // bara 0..25  =>  sensibilitate 0.5 … 3.0
        val savedStep = prefs.getInt("sensibilitate", 5)
        touchpad.sensitivity = 0.5f + savedStep / 10f
        val sensLabel = TextView(this).apply { text = "Sensibilitate: %.1f".format(touchpad.sensitivity) }
        val seek = SeekBar(this).apply {
            max = 25
            progress = savedStep
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    touchpad.sensitivity = 0.5f + value / 10f
                    sensLabel.text = "Sensibilitate: %.1f".format(touchpad.sensitivity)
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
                    warmupLabel.text = "Pauză după conectare: $value s"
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
            text = "Pornire lină (cursorul pornește mai încet după o pauză)"
            setOnCheckedChangeListener { _, checked -> if (!syncing) hid.setSmoothStart(checked) }
        }
        menu.addView(smoothCheck)
        menu.addView(TextView(this).apply {
            text = "Intervalul, pauza și pornirea lină se țin minte pentru dispozitivul conectat acum."
            textSize = 12f
        })
        syncIntervalSeek()

        volumeKeysToHost = prefs.getBoolean("volum_fizic", true)
        menu.addView(CheckBox(this).apply {
            text = "Butoanele de volum ale telefonului controlează dispozitivul"
            isChecked = volumeKeysToHost
            setOnCheckedChangeListener { _, checked ->
                volumeKeysToHost = checked
                prefs.edit().putBoolean("volum_fizic", checked).apply()
            }
        })
        menu.addView(btn("Jurnal conexiune") { showLog() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- mereu vizibile: caseta de scris, butoanele media, touchpad-ul și click-urile ----
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(buildInput(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(btn("⏎ Enter") { enter() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(btn("Golește") { clearBox() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })

        root.addView(row(
            btn("Esc") { hid.key(KeyMap.ESC) },
            // săgeata stângă e săgeata dreaptă oglindită, ca să aibă exact aceeași mărime
            repeatBtn("→") { hid.key(KeyMap.LEFT) }.apply { scaleX = -1f },
            repeatBtn("→") { hid.key(KeyMap.RIGHT) },
            btn("Mut") { hid.media(HidManager.MEDIA_MUTE) },
            btn("⏯") { hid.media(HidManager.MEDIA_PLAY) }
        ))

        root.addView(
            touchpad,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = 8; bottomMargin = 12 }
        )

        root.addView(row(
            holdBtn("Click stânga", 1),
            holdBtn("Click dreapta", 2)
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
        hint = "Atinge aici și scrie"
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

    /** Arată jurnalul de conexiune, cu buton de copiere (ca să mi-l poți trimite). */
    private fun showLog() {
        val text = hid.logText.ifEmpty { "(jurnalul e gol)" }
        val tv = TextView(this).apply {
            this.text = text
            setTextIsSelectable(true)
            textSize = 12f
            setPadding(32, 24, 32, 24)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Jurnal conexiune")
            .setView(scroll)
            .setPositiveButton("Copiază") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("jurnal", text))
            }
            .setNegativeButton("Închide", null)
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
}
