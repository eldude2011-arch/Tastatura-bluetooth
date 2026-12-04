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
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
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

    // previzualizarea a ceea ce s-a trimis
    private lateinit var preview: TextView
    private val sentText = StringBuilder()

    // Câmpul de text păstrează mereu 2 spații, ca să putem detecta și Backspace.
    private val sentinel = "  "

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hid = HidManager(this) { msg -> runOnUiThread { status.text = msg } }
        setContentView(buildUi())

        if (Build.VERSION.SDK_INT >= 31) {
            val perms = arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
            if (perms.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
                requestPermissions(perms, 1)
                return
            }
        }
        startHid()
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(rc, perms, results)
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) {
            startHid()
        } else {
            status.text = "Fără permisiunea Bluetooth aplicația nu poate funcționa."
        }
    }

    override fun onDestroy() {
        hid.stop()
        super.onDestroy()
    }

    private fun startHid() {
        hid.start()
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

        status = TextView(this).apply { text = "Pornire…"; textSize = 16f }
        root.addView(status)

        spinner = Spinner(this)
        root.addView(spinner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        root.addView(row(
            btn("Conectează") {
                devices.getOrNull(spinner.selectedItemPosition)?.let { hid.connect(it) }
            },
            btn("Reîmprospătează") { refreshDevices() },
            btn("Fă vizibil") {
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                )
            }
        ))

        preview = TextView(this).apply {
            hint = "Aici vezi ce ai scris (ține apăsat ca să golești)"
            textSize = 18f
            minLines = 1
            gravity = android.view.Gravity.BOTTOM
            setBackgroundColor(0xFF1E1E1E.toInt())
            setPadding(16, 12, 16, 12)
            setOnLongClickListener { sentText.clear(); updatePreview(); true }
        }
        root.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })
        root.addView(buildInput(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        root.addView(row(
            btn("Esc") { hid.key(KeyMap.ESC) },
            btn("Tab") { hid.key(KeyMap.TAB) },
            btn("←") { hid.key(KeyMap.LEFT) },
            btn("↑") { hid.key(KeyMap.UP) },
            btn("↓") { hid.key(KeyMap.DOWN) },
            btn("→") { hid.key(KeyMap.RIGHT) },
            btn("⌫") { backspace() },
            btn("⏎") { enter() }
        ))

        root.addView(row(
            btn("Acasă") { hid.media(HidManager.MEDIA_HOME) },
            btn("Înapoi") { hid.media(HidManager.MEDIA_BACK) },
            btn("Vol−") { hid.media(HidManager.MEDIA_VOL_DOWN) },
            btn("Vol+") { hid.media(HidManager.MEDIA_VOL_UP) },
            btn("Mut") { hid.media(HidManager.MEDIA_MUTE) },
            btn("⏯") { hid.media(HidManager.MEDIA_PLAY) }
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
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(sensLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(seek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 8 })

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

    private fun buildInput(): EditText = EditText(this).apply {
        hint = "Atinge aici și scrie"
        // fără autocorectare, ca fiecare literă să plece imediat
        inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setText(sentinel)
        setSelection(sentinel.length)
        setOnEditorActionListener { _, _, _ -> enter(); true }

        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (ignoreChanges) return
                val t = s.toString()
                when {
                    t.startsWith(sentinel) -> {
                        val added = t.substring(sentinel.length)
                        if (added.isNotEmpty()) typeOut(added)
                    }
                    t.length < sentinel.length ->
                        repeat(sentinel.length - t.length) { backspace() }
                    else -> typeOut(t.trim())
                }
                ignoreChanges = true
                s.replace(0, s.length, sentinel)
                this@apply.setSelection(sentinel.length)
                ignoreChanges = false
            }
        })
    }

    // ---------------- trimitere text + previzualizare ----------------

    private fun typeOut(text: String) {
        hid.typeText(text)
        // arătăm exact ce pleacă (fără diacritice, ca pe dispozitiv)
        KeyMap.normalize(text).filter { KeyMap.lookup(it) != null }.let { sentText.append(it) }
        updatePreview()
    }

    private fun backspace() {
        hid.key(KeyMap.BACKSPACE)
        if (sentText.isNotEmpty()) sentText.deleteCharAt(sentText.length - 1)
        updatePreview()
    }

    private fun enter() {
        hid.key(KeyMap.ENTER)
        sentText.append('\n')
        updatePreview()
    }

    private fun updatePreview() {
        // păstrăm doar finalul, ca să nu crească la nesfârșit
        if (sentText.length > 2000) sentText.delete(0, sentText.length - 1000)
        // arătăm ultimele 3 rânduri, maximum ~100 de caractere, ca să se vadă mereu ce scrii acum
        preview.text = sentText.takeLast(100).toString().split('\n').takeLast(3).joinToString("\n")
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
    }

    /** Buton de mouse care rămâne apăsat cât ții degetul pe el (pentru drag and drop). */
    private fun holdBtn(label: String, button: Int) = Button(this).apply {
        text = label
        isAllCaps = false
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
        setPadding(0, 0, 0, 0)
        setOnClickListener { onClick() }
    }
}
