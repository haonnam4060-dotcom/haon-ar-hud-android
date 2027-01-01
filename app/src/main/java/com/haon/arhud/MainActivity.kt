package com.haon.arhud

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.Calendar
import java.util.Locale

class MainActivity : AppCompatActivity(), BleHudManager.Listener {

    private lateinit var ble: BleHudManager

    // link
    private lateinit var tvStatus: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnTest: Button
    private lateinit var tvFindState: TextView

    // notifications
    private lateinit var tvListenerStatus: TextView
    private lateinit var btnListenerSettings: Button
    private lateinit var swForward: SwitchCompat
    private lateinit var swImportant: SwitchCompat
    private lateinit var etKeywords: EditText
    private lateinit var cbAllApps: CheckBox
    private lateinit var cbPickle: CheckBox
    private lateinit var cbKakao: CheckBox
    private lateinit var cbMaps: CheckBox

    // nav
    private lateinit var etNavDist: EditText
    private lateinit var etNavLine: EditText

    // msg
    private lateinit var etMsgTag: EditText
    private lateinit var etMsgL1: EditText
    private lateinit var etMsgL2: EditText
    private lateinit var btnMsgSend: Button
    private lateinit var btnPresetRoblox: Button
    private lateinit var btnPresetLookUp: Button
    private lateinit var btnPresetBattery: Button
    private lateinit var btnPresetCallMom: Button

    // clk
    private lateinit var etClkNote: EditText
    private lateinit var btnClkSync: Button

    // note (Korean frame)
    private lateinit var etNote: EditText
    private lateinit var btnNoteSend: Button
    private lateinit var ivNotePreview: ImageView

    // screen control
    private lateinit var btnMode0: Button
    private lateinit var btnMode1: Button
    private lateinit var btnMode2: Button
    private lateinit var btnMode3: Button
    private lateinit var swMirror: SwitchCompat
    private lateinit var seekBright: SeekBar
    private lateinit var tvBright: TextView

    // debug
    private lateinit var tvLastPacket: TextView

    private var pendingConnect = false

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (pendingConnect) {
            pendingConnect = false
            if (missingBlePermissions().isEmpty()) proceedConnect()
            else toast("블루투스 권한을 허용해야 연결돼요")
        }
    }

    private val btEnableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) startLinkService()
        else toast("블루투스를 켜야 안경을 찾을 수 있어요")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ble = BleHudManager.get(this)

        tvStatus = findViewById(R.id.tvStatus)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        btnConnect = findViewById(R.id.btnConnect)
        btnTest = findViewById(R.id.btnTest)
        tvFindState = findViewById(R.id.tvFindState)

        tvListenerStatus = findViewById(R.id.tvListenerStatus)
        btnListenerSettings = findViewById(R.id.btnListenerSettings)
        swForward = findViewById(R.id.swForward)
        swImportant = findViewById(R.id.swImportant)
        etKeywords = findViewById(R.id.etKeywords)
        cbAllApps = findViewById(R.id.cbAllApps)
        cbPickle = findViewById(R.id.cbPickle)
        cbKakao = findViewById(R.id.cbKakao)
        cbMaps = findViewById(R.id.cbMaps)

        etNavDist = findViewById(R.id.etNavDist)
        etNavLine = findViewById(R.id.etNavLine)

        etMsgTag = findViewById(R.id.etMsgTag)
        etMsgL1 = findViewById(R.id.etMsgL1)
        etMsgL2 = findViewById(R.id.etMsgL2)
        btnMsgSend = findViewById(R.id.btnMsgSend)
        btnPresetRoblox = findViewById(R.id.btnPresetRoblox)
        btnPresetLookUp = findViewById(R.id.btnPresetLookUp)
        btnPresetBattery = findViewById(R.id.btnPresetBattery)
        btnPresetCallMom = findViewById(R.id.btnPresetCallMom)

        etClkNote = findViewById(R.id.etClkNote)
        btnClkSync = findViewById(R.id.btnClkSync)

        etNote = findViewById(R.id.etNote)
        btnNoteSend = findViewById(R.id.btnNoteSend)
        ivNotePreview = findViewById(R.id.ivNotePreview)

        btnMode0 = findViewById(R.id.btnMode0)
        btnMode1 = findViewById(R.id.btnMode1)
        btnMode2 = findViewById(R.id.btnMode2)
        btnMode3 = findViewById(R.id.btnMode3)
        swMirror = findViewById(R.id.swMirror)
        seekBright = findViewById(R.id.seekBright)
        tvBright = findViewById(R.id.tvBright)

        tvLastPacket = findViewById(R.id.tvLastPacket)

        loadPrefs()
        wireUi()
        renderState(ble.state, null)
        refreshListenerStatus()
        refreshFindState()
        ivNotePreview.setImageBitmap(FrameRenderer.renderNote(etNote.text.toString()))
    }

    // ------------------------------------------------------------------ prefs

    private fun loadPrefs() {
        swForward.isChecked = HudPrefs.forwardEnabled(this)
        swImportant.isChecked = HudPrefs.onlyImportant(this)
        etKeywords.setText(HudPrefs.keywordsRaw(this))
        cbAllApps.isChecked = HudPrefs.filterAll(this)
        cbPickle.isChecked = HudPrefs.filterPickle(this)
        cbKakao.isChecked = HudPrefs.filterKakao(this)
        cbMaps.isChecked = HudPrefs.filterMaps(this)
        swMirror.isChecked = HudPrefs.mirror(this)
        val b = HudPrefs.bright(this)
        seekBright.progress = b
        tvBright.text = "BRIGHT $b"
        etNote.setText(HudPrefs.note(this))
    }

    // ------------------------------------------------------------------ UI wiring

    private fun wireUi() {
        btnConnect.setOnClickListener { onConnectClicked() }
        btnTest.setOnClickListener { sendPacket(HudProtocol.msg("BLOXY", "TEST OK", "HAON AR!")) }
        tvFindState.setOnClickListener {
            PhoneFinder.stopAlert(this)
            refreshFindState()
            toast("폰 찾기 소리를 껐어요")
        }
        btnListenerSettings.setOnClickListener { openListenerSettings() }
        tvListenerStatus.setOnClickListener { openListenerSettings() }

        swForward.setOnCheckedChangeListener { _, v ->
            HudPrefs.setForwardEnabled(this, v)
            if (v && !hasNotificationAccess()) toast("아래 '알림 접근'을 켜야 알림이 와요")
        }
        swImportant.setOnCheckedChangeListener { _, v -> HudPrefs.setOnlyImportant(this, v) }
        etKeywords.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                HudPrefs.setKeywordsRaw(this@MainActivity, s?.toString() ?: "")
            }
        })
        cbAllApps.setOnCheckedChangeListener { _, v -> HudPrefs.setFilterAll(this, v) }
        cbPickle.setOnCheckedChangeListener { _, v -> HudPrefs.setFilterPickle(this, v) }
        cbKakao.setOnCheckedChangeListener { _, v -> HudPrefs.setFilterKakao(this, v) }
        cbMaps.setOnCheckedChangeListener { _, v -> HudPrefs.setFilterMaps(this, v) }

        // NAV arrows
        val dirButtons = mapOf(
            R.id.btnNavU to "U",
            R.id.btnNavL to "L",
            R.id.btnNavR to "R",
            R.id.btnNavUL to "UL",
            R.id.btnNavUR to "UR",
            R.id.btnNavUT to "UT",
            R.id.btnNavARR to "ARR"
        )
        for ((id, dir) in dirButtons) {
            findViewById<Button>(id).setOnClickListener {
                sendPacket(HudProtocol.nav(dir, etNavDist.text.toString(), etNavLine.text.toString()))
            }
        }

        // MSG
        btnMsgSend.setOnClickListener {
            sendPacket(HudProtocol.msg(etMsgTag.text.toString(), etMsgL1.text.toString(), etMsgL2.text.toString()))
        }
        btnPresetRoblox.setOnClickListener { sendPreset("GAME", "SAVE ROBLOX!", "") }
        btnPresetLookUp.setOnClickListener { sendPreset("BLOXY", "LOOK UP!", "HAON AR") }
        btnPresetBattery.setOnClickListener { sendPreset("HUD", "BATTERY LOW", "CHARGE ME!") }
        btnPresetCallMom.setOnClickListener { sendPreset("CALL", "CALL MOM", "NOW!") }

        // CLK
        btnClkSync.setOnClickListener { sendClock() }

        // NOTE (Korean frame)
        etNote.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                HudPrefs.setNote(this@MainActivity, s?.toString() ?: "")
            }
        })
        btnNoteSend.setOnClickListener { sendNote() }

        // Screen control
        btnMode0.setOnClickListener { sendPacket(HudProtocol.mode(0)) }
        btnMode1.setOnClickListener { sendPacket(HudProtocol.mode(1)) }
        btnMode2.setOnClickListener { sendPacket(HudProtocol.mode(2)) }
        btnMode3.setOnClickListener { sendPacket(HudProtocol.mode(3)) }

        swMirror.setOnCheckedChangeListener { _, v ->
            HudPrefs.setMirror(this, v)
            sendPacket(HudProtocol.mirror(v), quietIfOffline = true)
        }
        seekBright.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = progress.coerceIn(1, 255)
                tvBright.text = "BRIGHT $v"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val v = (seekBar?.progress ?: 255).coerceIn(1, 255)
                HudPrefs.setBright(this@MainActivity, v)
                sendPacket(HudProtocol.bright(v), quietIfOffline = true)
            }
        })
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        ble.addListener(this)
        renderState(ble.state, null)
        refreshListenerStatus()
        refreshFindState()
    }

    override fun onPause() {
        ble.removeListener(this)
        super.onPause()
    }

    // ------------------------------------------------------------------ BleHudManager.Listener

    override fun onHudState(state: BleHudManager.State, message: String?) {
        renderState(state, message)
        if (state == BleHudManager.State.CONNECTED) {
            // push the saved screen settings to the fresh connection
            ble.send(HudProtocol.mirror(swMirror.isChecked))
            ble.send(HudProtocol.bright(seekBright.progress.coerceIn(1, 255)))
        }
    }

    override fun onHudPacket(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        tvLastPacket.text = "✓ SENT  $text   [$bytes B]"
    }

    override fun onFindPhone() {
        refreshFindState()
    }

    // ------------------------------------------------------------------ connect flow

    private fun onConnectClicked() {
        val st = ble.state
        if (st == BleHudManager.State.CONNECTED ||
            st == BleHudManager.State.SCANNING ||
            st == BleHudManager.State.CONNECTING
        ) {
            ble.disconnect()
            stopService(Intent(this, HudLinkService::class.java))
            renderState(BleHudManager.State.DISCONNECTED, "연결을 끊었어요")
            return
        }
        val missing = missingBlePermissions()
        val optional = missingOptionalPermissions()
        if (missing.isNotEmpty()) {
            pendingConnect = true
            permLauncher.launch((missing + optional).toTypedArray())
            return
        }
        if (optional.isNotEmpty()) permLauncher.launch(optional.toTypedArray())
        proceedConnect()
    }

    private fun proceedConnect() {
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter
        if (adapter == null) {
            toast("이 폰에는 블루투스가 없어요")
            return
        }
        if (!adapter.isEnabled) {
            try {
                btEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (e: Exception) {
                toast("블루투스를 켜 주세요")
            }
            return
        }
        startLinkService()
    }

    private fun startLinkService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, HudLinkService::class.java))
        } catch (e: Exception) {
            // Fallback: connect without the foreground service
            ble.connect()
        }
    }

    private fun missingBlePermissions(): List<String> {
        val out = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                out.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                out.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                out.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        return out
    }

    private fun missingOptionalPermissions(): List<String> {
        val out = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            out.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return out
    }

    // ------------------------------------------------------------------ notification access

    private fun hasNotificationAccess(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun refreshListenerStatus() {
        val on = hasNotificationAccess()
        tvListenerStatus.text = if (on) "알림 접근: 켜짐 ✓" else "알림 접근: 꺼짐 — 여기를 눌러 허용하세요"
        tvListenerStatus.setTextColor(ContextCompat.getColor(this, if (on) R.color.mint else R.color.amber))
        btnListenerSettings.text = if (on) "알림 접근 설정" else "알림 접근 켜기"
    }

    private fun openListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: Exception) {
                toast("설정 화면을 열 수 없어요")
            }
        }
    }

    private fun refreshFindState() {
        if (PhoneFinder.isAlarming()) {
            tvFindState.text = "🔔 폰 찾기 신호! 소리를 끄려면 여기를 누르세요"
            tvFindState.setTextColor(ContextCompat.getColor(this, R.color.amber))
        } else {
            tvFindState.text = "안경 버튼(GPIO 3)을 1.2초 이상 길게 누르면 이 폰이 울려요 (폰 찾기)"
            tvFindState.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        }
    }

    // ------------------------------------------------------------------ send helpers

    private fun sendPacket(packet: String, quietIfOffline: Boolean = false) {
        if (ble.send(packet)) {
            tvLastPacket.text = "→ 전송 중…  $packet"
        } else {
            if (!quietIfOffline) toast("안경이 연결 안 돼 있어요")
            tvLastPacket.text = "(미연결) $packet"
        }
    }

    private fun sendPreset(tag: String, l1: String, l2: String) {
        etMsgTag.setText(tag)
        etMsgL1.setText(l1)
        etMsgL2.setText(l2)
        sendPacket(HudProtocol.msg(tag, l1, l2))
    }

    private fun sendClock() {
        val c = Calendar.getInstance()
        val time = String.format(Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
        val date = String.format(
            Locale.US, "%04d-%02d-%02d",
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)
        )
        sendPacket(HudProtocol.clk(time, date, etClkNote.text.toString()))
    }

    /** Render the Korean note to 128x64 and stream it to the glasses as a frame. */
    private fun sendNote() {
        val text = etNote.text.toString()
        HudPrefs.setNote(this, text)
        val bmp = FrameRenderer.renderNote(text)
        ivNotePreview.setImageBitmap(bmp)
        val fb = FrameRenderer.toSsd1306PageBuffer(bmp)
        if (ble.sendFrame(fb)) {
            tvLastPacket.text = "→ 전송 중…  FRAME 128x64 한글 노트 (1024 B)"
        } else {
            toast("안경이 연결 안 돼 있어요")
            tvLastPacket.text = "(미연결) NOTE: ${text.take(40)}"
        }
    }

    // ------------------------------------------------------------------ state rendering

    private fun renderState(state: BleHudManager.State, message: String?) {
        val color: Int
        val label: String
        when (state) {
            BleHudManager.State.CONNECTED -> {
                color = ContextCompat.getColor(this, R.color.mint)
                label = "CONNECTED"
            }
            BleHudManager.State.CONNECTING -> {
                color = ContextCompat.getColor(this, R.color.blue)
                label = "CONNECTING"
            }
            BleHudManager.State.SCANNING -> {
                color = ContextCompat.getColor(this, R.color.amber)
                label = "SCANNING..."
            }
            else -> {
                color = ContextCompat.getColor(this, R.color.text_dim)
                label = "DISCONNECTED"
            }
        }
        tvStatus.text = "● $label"
        tvStatus.setTextColor(color)
        (tvStatus.background?.mutate() as? GradientDrawable)?.let {
            it.setColor(Color.argb(36, Color.red(color), Color.green(color), Color.blue(color)))
            it.setStroke(dp(1), color)
        }

        when (state) {
            BleHudManager.State.CONNECTED -> {
                btnConnect.text = "연결 끊기"
                tvStatusDetail.text = message ?: "HAON-AR-v2.1 연결됨 · 명령 보낼 준비 완료"
            }
            BleHudManager.State.SCANNING -> {
                btnConnect.text = "찾는 중… (취소)"
                tvStatusDetail.text = message ?: "HAON-AR-v2.1 찾는 중… 안경 전원이 켜져 있고 가까이 있는지 확인!"
            }
            BleHudManager.State.CONNECTING -> {
                btnConnect.text = "연결 중… (취소)"
                tvStatusDetail.text = message ?: "HUD와 연결하는 중…"
            }
            else -> {
                btnConnect.text = "안경 연결하기"
                tvStatusDetail.text = message ?: "ESP32-C3 전원을 켜면 자동으로 찾아요"
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
