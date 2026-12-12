package ro.tastatura.bt

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.BaseAdapter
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
    private lateinit var wifi: WifiClient
    private lateinit var status: TextView
    private lateinit var spinner: Spinner
    private var ignoreChanges = false

    // ---------------- mod: Bluetooth sau Wi-Fi ----------------
    private var wifiMode = false
    /** Unde pleacă touchpad-ul și tastele acum. */
    private val out: Output
        get() = if (wifiMode) wifi else hid

    private lateinit var modeBtn: Button
    private lateinit var visibleBtn: Button
    /** Setările care țin doar de Bluetooth (se ascund în modul Wi-Fi). */
    private val btOnlyViews = mutableListOf<View>()
    private val wifiOnlyViews = mutableListOf<View>()

    private lateinit var touchpad: TouchpadView
    private lateinit var sensLabel: TextView
    private lateinit var sensSeek: SeekBar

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
    private val marker = "​"
    private var lastText = marker

    private val prefs by lazy { getSharedPreferences("setari", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hid = HidManager.get(this)
        wifi = WifiClient.get(this)
        wifiMode = prefs.getString("mod", "bt") == "wifi"
        // pe ecranul blocat: aplicația apare peste lock screen dacă opțiunea e pornită
        setShowWhenLocked(prefs.getBoolean("lock_screen", true))
        setContentView(buildUi())
        applyMode()
        hid.listener = { msg -> runOnUiThread { if (!wifiMode) status.text = msg; syncIntervalSeek(); onConnectionChanged() } }
        wifi.listener = { msg -> runOnUiThread { if (wifiMode) status.text = msg; onConnectionChanged() } }

        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_ADVERTISE
        }
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            if (wifiMode) startWifi()
            return
        }
        if (wifiMode) startWifi() else startHid()
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(rc, perms, results)
        if (wifiMode) return          // modul Wi-Fi nu are nevoie de Bluetooth
        // notificările sunt opționale; contează doar permisiunile Bluetooth
        if (btPermissionsOk()) {
            startHid()
        } else {
            status.text = "The app cannot work without Bluetooth permission."
        }
    }

    private fun btPermissionsOk() = Build.VERSION.SDK_INT < 31 || listOf(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE
    ).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onResume() {
        super.onResume()
        // lista se reîmprospătează singură (în locul vechiului buton „List”)
        if (wifiMode) refreshPcs(search = true)
        else if (btPermissionsOk()) refreshDevices()
    }

    // ---------------- butoanele fizice de volum ----------------

    private var volumeKeysToHost = true

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeKeysToHost && out.isConnected) {
            when (keyCode) {
                // fiecare apăsare (și repetarea când ții apăsat) schimbă volumul pe dispozitiv
                KeyEvent.KEYCODE_VOLUME_UP -> { out.media(HidManager.MEDIA_VOL_UP); return true }
                KeyEvent.KEYCODE_VOLUME_DOWN -> { out.media(HidManager.MEDIA_VOL_DOWN); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeKeysToHost && out.isConnected &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) return true   // nu lăsăm telefonul să-și schimbe propriul volum
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        // NU închidem legătura: rămâne deschisă cât timp aplicația trăiește în fundal,
        // ca la revenire să meargă imediat. Doar ne dezabonăm de la mesaje.
        hid.listener = null
        wifi.listener = null
        super.onDestroy()
    }

    private fun startHid() {
        hid.start()
        KeepAliveService.start(this)
        refreshDevices()
    }

    /** Modul Wi-Fi: caută calculatoarele și se reconectează la ultimul folosit. */
    private fun startWifi() {
        refreshPcs(search = false)
        wifi.autoConnectLast()
        refreshPcs(search = true)
    }

    private var lastBtConnected = false
    private var lastWifiConnected = false

    private fun onConnectionChanged() {
        val bt = hid.isConnected
        val w = wifi.isConnected
        if (bt == lastBtConnected && w == lastWifiConnected) return
        lastBtConnected = bt
        lastWifiConnected = w
        // după o conectare reușită, dispozitivul trece primul în listă
        if (wifiMode) refreshPcs(search = false)
        else if (btPermissionsOk()) refreshDevices()
        if (w) KeepAliveService.start(this)
    }

    // ---------------- schimbarea modului (butonul pus în locul lui „List”) ----------------

    private fun toggleMode() {
        wifiMode = !wifiMode
        prefs.edit().putString("mod", if (wifiMode) "wifi" else "bt").apply()
        applyMode()
        if (wifiMode) {
            startWifi()
        } else if (btPermissionsOk()) {
            startHid()
        } else {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), 1)
        }
    }

    /** Arată butoanele și setările modului ales. */
    private fun applyMode() {
        modeBtn.text = if (wifiMode) "Mode: Wi-Fi" else "Mode: BT"
        visibleBtn.isEnabled = !wifiMode
        visibleBtn.alpha = if (wifiMode) 0.4f else 1f
        btOnlyViews.forEach { it.visibility = if (wifiMode) View.GONE else View.VISIBLE }
        wifiOnlyViews.forEach { it.visibility = if (wifiMode) View.VISIBLE else View.GONE }
        status.text = out.lastStatus
        // sensibilitatea e ținută separat pentru Bluetooth și Wi-Fi
        val step = prefs.getInt(sensKey(), 5)
        sensSeek.progress = step
        touchpad.sensitivity = 0.5f + step / 10f
        sensLabel.text = "Sensitivity: %.1f".format(touchpad.sensitivity)
        othersExpanded = false
        if (wifiMode) refreshPcs(search = false) else if (btPermissionsOk()) refreshDevices() else setEntries(emptyList(), -1)
    }

    private fun sensKey() = if (wifiMode) "sensibilitate_wifi" else "sensibilitate"

    // ---------------- lista din drop-down ----------------

    private sealed class Entry {
        class Bt(val device: BluetoothDevice) : Entry()
        class Pc(val pc: WifiClient.Pc) : Entry()
        class Info(val text: String) : Entry()
        object Separator : Entry()
        object ShowOthers : Entry()
        object SearchPcs : Entry()
    }

    private var entries: List<Entry> = emptyList()
    private var selectedIndex = -1
    private var othersExpanded = false
    private var ignoreSelection = false
    /** Calculatoarele găsite la ultima căutare Wi-Fi. */
    private var foundPcs: List<WifiClient.Pc> = emptyList()
    private var searching = false

    /**
     * Bluetooth: sus dispozitivele folosite cu aplicația (ultimul folosit primul),
     * apoi o linie și „Show other devices”, care arată restul dispozitivelor asociate.
     */
    private fun refreshDevices() {
        if (wifiMode) return
        val all = hid.bondedDevices()
        val used = all.filter { hid.lastUsed(it) > 0 }.sortedByDescending { hid.lastUsed(it) }
        val others = all.filter { hid.lastUsed(it) == 0L }
        val list = mutableListOf<Entry>()
        if (used.isEmpty()) {
            // nimic folosit încă: arătăm direct toate dispozitivele
            others.forEach { list += Entry.Bt(it) }
        } else {
            used.forEach { list += Entry.Bt(it) }
            if (others.isNotEmpty()) {
                list += Entry.Separator
                if (othersExpanded) others.forEach { list += Entry.Bt(it) } else list += Entry.ShowOthers
            }
        }
        if (list.isEmpty()) list += Entry.Info("(no paired devices)")
        // păstrăm selecția curentă; altfel dispozitivul conectat sau ultimul folosit
        val keep = (entries.getOrNull(selectedIndex) as? Entry.Bt)?.device?.address
            ?: hid.host?.address ?: hid.lastAddress
        setEntries(list, list.indexOfFirst { it is Entry.Bt && it.device.address == keep })
    }

    /** Wi-Fi: calculatoarele folosite înainte (ultimul primul) + cele găsite acum, apoi „Search again”. */
    private fun refreshPcs(search: Boolean) {
        if (!wifiMode) return
        val known = wifi.knownPcs()
        val list = mutableListOf<Entry>()
        known.forEach { list += Entry.Pc(it) }
        val newOnes = foundPcs.filter { f -> known.none { it.id == f.id } }
        if (known.isNotEmpty() && newOnes.isNotEmpty()) list += Entry.Separator
        newOnes.forEach { list += Entry.Pc(it) }
        if (list.isEmpty()) {
            list += Entry.Info(if (searching) "Searching for computers…" else "(no computers found)")
        }
        list += Entry.SearchPcs
        val keep = (entries.getOrNull(selectedIndex) as? Entry.Pc)?.pc?.id ?: wifi.lastPcId
        val idx = list.indexOfFirst { it is Entry.Pc && it.pc.id == keep }
        setEntries(list, if (idx >= 0) idx else list.indexOfFirst { it is Entry.Pc })
        if (search && !searching) {
            searching = true
            if (list.none { it is Entry.Pc }) setEntries(list.map { if (it is Entry.Info) Entry.Info("Searching for computers…") else it }, -1)
            wifi.discover { found ->
                searching = false
                foundPcs = found
                refreshPcs(search = false)
            }
        }
    }

    private fun setEntries(list: List<Entry>, select: Int) {
        entries = list
        selectedIndex = if (select >= 0) select else list.indexOfFirst { it is Entry.Bt || it is Entry.Pc }
        ignoreSelection = true
        spinner.adapter = EntryAdapter()
        if (selectedIndex >= 0) spinner.setSelection(selectedIndex)
        spinner.post { ignoreSelection = false }
    }

    private fun entryLabel(e: Entry): String = when (e) {
        is Entry.Bt -> e.device.name ?: e.device.address
        is Entry.Pc -> e.pc.name + (if (foundPcs.any { it.id == e.pc.id }) "" else "  (not seen now)")
        is Entry.Info -> e.text
        Entry.Separator -> ""
        Entry.ShowOthers -> "Show other devices ▾"
        Entry.SearchPcs -> if (searching) "Searching…" else "↻ Search again"
    }

    /** Ce s-a ales din listă. Rândurile-acțiune fac ceva și lasă selecția pe dispozitivul de dinainte. */
    private fun onEntryPicked(position: Int) {
        if (ignoreSelection) return
        when (entries.getOrNull(position)) {
            is Entry.Bt, is Entry.Pc -> selectedIndex = position
            Entry.ShowOthers -> {
                othersExpanded = true
                refreshDevices()
                spinner.post { spinner.performClick() }      // redeschide lista, acum completă
            }
            Entry.SearchPcs -> refreshPcs(search = true)
            else -> restoreSelection()
        }
    }

    private fun restoreSelection() {
        ignoreSelection = true
        if (selectedIndex >= 0) spinner.setSelection(selectedIndex)
        spinner.post { ignoreSelection = false }
    }

    private inner class EntryAdapter : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int): Any = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) =
            entries[position] !is Entry.Separator && entries[position] !is Entry.Info

        /** Spinner-ul închis arată dispozitivul ales. */
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            label(entryLabel(entries.getOrNull(selectedIndex) ?: entries[position]), dp(10))

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val e = entries[position]
            if (e is Entry.Separator) {
                // linie subțire între dispozitivele folosite și celelalte
                return LinearLayout(this@MainActivity).apply {
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    addView(View(this@MainActivity).apply { setBackgroundColor(0xFF5A5A5A.toInt()) },
                        LinearLayout.LayoutParams(MATCH_PARENT, maxOf(1, dp(1))))
                }
            }
            return label(entryLabel(e), dp(14)).apply {
                if (e is Entry.ShowOthers || e is Entry.SearchPcs || e is Entry.Info) {
                    setTypeface(typeface, Typeface.ITALIC)
                    setTextColor(0xFFB0B0B0.toInt())
                }
            }
        }

        private fun label(text: String, vPad: Int) = TextView(this@MainActivity).apply {
            this.text = text
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), vPad, dp(12), vPad)
            maxLines = 1
        }
    }

    // ---------------- interfață ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        // ---- meniul ascuns: conexiune + setări ----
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
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(menuBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        root.addView(menu, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        spinner = Spinner(this)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) = onEntryPicked(position)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        menu.addView(spinner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        modeBtn = btn("Mode: BT") { toggleMode() }
        visibleBtn = btn("Make visible") { makeVisible() }
        menu.addView(row(
            btn("Connect") { connectSelected() },
            btn("Disconnect") {
                out.disconnect()
                if (!hid.isConnected && !wifi.isConnected) KeepAliveService.stop(this)
            },
            modeBtn,
            visibleBtn
        ))

        touchpad = TouchpadView(this) { out }
        // bara 0..25  =>  sensibilitate 0.5 … 3.0 (ținută separat pentru BT și Wi-Fi)
        sensLabel = TextView(this)
        sensSeek = SeekBar(this).apply {
            max = 25
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    touchpad.sensitivity = 0.5f + value / 10f
                    sensLabel.text = "Sensitivity: %.1f".format(touchpad.sensitivity)
                    if (fromUser) prefs.edit().putInt(sensKey(), value).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        menu.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(sensLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(sensSeek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })

        // interval între pachete: 8 … 60 ms, ținut minte separat pentru fiecare dispozitiv (doar BT)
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
        }.also { btOnlyViews += it }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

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
        }.also { btOnlyViews += it }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // pornire lină: primele pachete după o pauză pleacă mai rar (se poate opri, pe dispozitiv)
        smoothCheck = CheckBox(this).apply {
            text = "Smooth start (cursor starts slower after a pause)"
            setOnCheckedChangeListener { _, checked -> if (!syncing) hid.setSmoothStart(checked) }
        }
        menu.addView(smoothCheck)
        btOnlyViews += smoothCheck
        menu.addView(TextView(this).apply {
            text = "Interval, delay and smooth start are saved for the currently connected device."
            textSize = 12f
        }.also { btOnlyViews += it })
        syncIntervalSeek()

        // Wi-Fi only: two options to compare against stutter
        menu.addView(CheckBox(this).apply {
            text = "Wi-Fi: low-latency mode (no power-save naps)"
            isChecked = wifi.lowLatency
            setOnCheckedChangeListener { _, checked -> wifi.lowLatency = checked }
        }.also { wifiOnlyViews += it })
        menu.addView(CheckBox(this).apply {
            text = "Wi-Fi: send movement over UDP (needs BT Touchpad PC v1.25)"
            isChecked = wifi.useUdp
            setOnCheckedChangeListener { _, checked -> wifi.useUdp = checked }
        }.also { wifiOnlyViews += it })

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
        menu.addView(row(btn("Connection log") { showLog() }), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- mereu vizibile: caseta de scris, butoanele media, touchpad-ul și click-urile ----
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(buildInput(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(btn("⏎ Enter") { enter() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(btn("Clear") { clearBox() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })

        root.addView(row(
            btn("Esc") { out.key(KeyMap.ESC, 0) },
            btn("Mute") { out.media(HidManager.MEDIA_MUTE) },
            // săgeata stângă e săgeata dreaptă oglindită, ca să aibă exact aceeași mărime
            repeatBtn("→") { out.key(KeyMap.LEFT, 0) }.apply { scaleX = -1f },
            repeatBtn("→") { out.key(KeyMap.RIGHT, 0) },
            btn("⏯") { out.media(HidManager.MEDIA_PLAY) }
        ))

        root.addView(
            touchpad,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = 8 }
        )
        // banda de scroll orizontal, lipită de touchpad (piesă separată, se poate scoate ușor)
        root.addView(
            HScrollStrip(this) { out },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(30)).apply { bottomMargin = 12 }
        )

        root.addView(row(
            holdBtn("Left click", 1),
            holdBtn("Right click", 2)
        ))
        return root
    }

    private fun connectSelected() {
        when (val e = entries.getOrNull(selectedIndex)) {
            is Entry.Bt -> if (!wifiMode) {
                KeepAliveService.start(this)
                hid.connect(e.device)
            }
            is Entry.Pc -> if (wifiMode) {
                KeepAliveService.start(this)
                wifi.connect(e.pc)
            }
            else -> status.text = if (wifiMode) "No computer selected. Is BT Touchpad PC running on it?" else "No device selected."
        }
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
                repeat(deleted) { out.key(KeyMap.BACKSPACE, 0) }
                if (added.isNotEmpty()) out.typeText(added)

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

    /** Face telefonul vizibil 120 s, ca să-l găsească un laptop/TV nou. */
    private fun makeVisible() {
        startActivity(
            Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, VISIBLE_SECONDS)
        )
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
     * pe două rânduri coboară față de celelalte) și toate cu aceeași înălțime.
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

    /** Buton de mouse care rămâne apăsat cât ții degetul pe el (pentru drag and drop). */
    private fun holdBtn(label: String, button: Int) = Button(this).apply {
        text = label
        isAllCaps = false
        styleButton(this)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> out.setButton(button, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> out.setButton(button, false)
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
        /** Cât timp e telefonul vizibil pentru dispozitive noi. */
        const val VISIBLE_SECONDS = 120
    }
}
