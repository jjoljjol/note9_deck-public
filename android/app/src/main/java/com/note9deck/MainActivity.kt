package com.note9deck

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.note9deck.databinding.ActivityMainBinding

/**
 * Note9 Deck + Drawing Pad
 * - 손가락 = 덱 버튼 (DeckView)
 * - S Pen = 드로잉 (DrawingView)
 * - 구분은 MotionEvent.getToolType()으로 한다
 * - 화면 5초 후 자동 꺼짐은 Window + Handler로 처리, BLE 연결은 유지
 *
 * 화면 꺼짐에 대한 정직한 설명:
 * 일반 앱은 PowerManager.goToSleep()을 부를 수 없다 (DEVICE_POWER 권한은
 * 시스템 앱 전용). 그래서 Phase 1은 5초 무입력 시 화면 밝기를 최저로 내리고
 * 검은 오버레이를 덮는 방식으로 화면을 "끄는 것처럼" 만든다. BLE 연결은
 * 그대로 유지되고, 터치하면 밝기가 즉시 복원된다. 진짜 SCREEN_OFF가
 * 필요하면 Device Owner / Device Admin 방식을 Phase 2에서 검토한다.
 *
 * Phase 1 범위: 덱(BLE Keyboard F13~F20) + 드로잉 로컬 프리뷰.
 * Phase 2: 드로잉이 Digitizer HID(Report ID 1)로 PC에 전송된다.
 *   onPenEvent가 sendPen()을 부르고, 로컬 프리뷰는 그대로 유지한다.
 * RelayManager 자동 전환은 Phase 3에서 활성화한다. Phase 1에서는
 * 충전/SSID 상태를 받아 판정만 로그로 남기고, WiFi를 켜거나 끄지 않는다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bleHid: BleHidManager
    private lateinit var relayManager: RelayManager
    private var isDrawingFullscreen = false

    private val screenHandler = Handler(Looper.getMainLooper())
    private val screenTimeoutMs = 5_000L
    private var isScreenDimmed = false
    private val screenTimeoutRunnable = Runnable { dimScreen() }

    private val blePermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            initBle()
        } else {
            Toast.makeText(
                this,
                "블루투스 권한이 없으면 덱이 PC에 연결되지 않습니다",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) initBle()
    }

    /** 충전 상태 변화를 받아 릴레이 판정을 로그로 남긴다 (Phase 1: 판정만, 전환 안 함). */
    private val chargingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val battery = relayManager.getBatteryPercent()
            val ssid = currentSsid()
            // TODO Phase 3: RELAY_AUTO_ENABLED를 true로 바꾸고 여기서
            // relayManager.evaluateAutoSwitch(isCharging, ssid, battery, System.currentTimeMillis())
            // 를 호출해 자동 전환을 활성화한다. Phase 1에서는 판정만 로그로 남긴다.
            val wouldEnter = relayManager.shouldEnterRelayMode(
                isCharging, ssid, battery, System.currentTimeMillis()
            )
            android.util.Log.d(
                "MainActivity",
                "charging=$isCharging ssid=$ssid battery=$battery% wouldEnterRelay=$wouldEnter (Phase 1: no auto-switch)"
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 화면은 켜두되, 5초 후 자동 꺼짐(딤) 타이머 시작
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bleHid = BleHidManager(this)
        relayManager = RelayManager(this)

        // 덱 버튼 클릭 -> HID Keyboard F13~F20 전송
        binding.deckView.onButtonPressed = { hidKey ->
            bleHid.sendDeckKey(hidKey)
            resetScreenTimeout()
        }

        // 드로잉 전체화면 토글 버튼
        binding.deckView.onDrawingToggle = {
            toggleDrawingFullscreen()
        }

        // 뒤로가기: 드로잉 전체화면이면 덱으로 복귀하고, 덱 화면이면 앱 종료(기본 동작)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isDrawingFullscreen) {
                    toggleDrawingFullscreen()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        // DrawingView: S Pen만 그리기, 손가락은 무시 (덱이 처리)
        binding.drawingView.onPenEvent = { x, y, pressure, tiltX, tiltY, tip, barrel, hovering ->
            // Phase 2: Digitizer HID로 PC에 전송 (로컬 프리뷰와 별개).
            // ACTION_UP은 tip=false, hovering=false로 들어오므로 이 호출이
            // 그대로 pen-up 리포트(Tip OFF, In Range OFF)가 되어 호스트에서
            // 스트로크를 끝낸다. 바이트가 같은 연속 리포트는 sendPen이 건너뛴다.
            bleHid.sendPen(x, y, pressure, tiltX, tiltY, tip, barrel, hovering)
            if (hovering) {
                binding.drawingView.previewHover(x, y, pressure)
            } else if (tip) {
                binding.drawingView.previewStroke(x, y, pressure)
            } else {
                binding.drawingView.endStroke()
            }
            resetScreenTimeout()
        }

        // 딤 오버레이를 누르면 화면 밝기 복원 (오버레이가 화면 전체를 덮고 있을 때)
        binding.screenDimOverlay.setOnClickListener { undimScreen() }

        // 화면 터치 구분: S Pen이 캔버스에 닿으면 DrawingView로, 손가락이면 DeckView로.
        // 실제로는 DeckView/DrawingView가 각자 자기 영역의 터치를 직접 처리하고,
        // 이 리스너는 어느 자식도 소비하지 않은 터치(빈 영역 등)에서 타이머를 리셋한다.
        binding.root.setOnTouchListener { _, event ->
            resetScreenTimeout()
            if (isScreenDimmed) {
                undimScreen()
                return@setOnTouchListener true
            }
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                binding.drawingView.dispatchTouchEvent(event)
                true
            } else {
                // 손가락은 덱 버튼 영역에서만 처리
                false
            }
        }

        // BLE 연결 상태 표시
        bleHid.onConnectionChanged = { connected, name ->
            binding.statusText.text = if (connected) {
                "덱 모드 · BLE 연결됨 (${name ?: "PC"}) · 배터리 ${relayManager.getBatteryPercent()}%"
            } else {
                "덱 모드 · BLE 대기 중 · 배터리 ${relayManager.getBatteryPercent()}%"
            }
        }
        relayManager.onRelayModeChanged = { isRelay ->
            binding.statusText.text = if (isRelay) {
                "릴레이 모드 ON · 노트북 대기 중"
            } else {
                "덱 모드 · BLE 대기 중"
            }
        }

        // 릴레이 수동 토글 버튼 (Phase 3에서 WoL 엔드포인트와 연결)
        binding.relayToggleButton.setOnClickListener {
            // TODO Phase 3: 수동 토글을 RelayManager.setManualRelayMode()와 연결한다.
            // Phase 1에서는 토스트로만 알리고, 실제 전환은 하지 않는다.
            Toast.makeText(this, "릴레이 모드는 Phase 3에서 활성화됩니다", Toast.LENGTH_SHORT).show()
            resetScreenTimeout()
        }

        // 드로잉 지우기 버튼 (로컬 프리뷰만)
        binding.clearButton.setOnClickListener {
            binding.drawingView.clearCanvas()
            resetScreenTimeout()
        }

        requestBlePermissionsOrInit()
        startScreenTimeout()
        registerReceiver(chargingReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun requestBlePermissionsOrInit() {
        val missing = blePermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            initBle()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun initBle() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter: BluetoothAdapter? = manager.adapter
        if (adapter == null) {
            Toast.makeText(this, "이 기기는 블루투스를 지원하지 않습니다", Toast.LENGTH_LONG).show()
            return
        }
        if (!adapter.isEnabled) {
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        bleHid.init()
        bleHid.startAdvertising()
        // 배터리 %를 PC에 보고한다 (Battery Service 0x180F)
        bleHid.reportBattery(relayManager.getBatteryPercent())
    }

    private fun currentSsid(): String? {
        return try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifi.connectionInfo.ssid?.trim('"')
        } catch (e: Exception) {
            android.util.Log.d("MainActivity", "SSID read failed", e)
            null
        }
    }

    private fun toggleDrawingFullscreen() {
        isDrawingFullscreen = !isDrawingFullscreen
        if (isDrawingFullscreen) {
            binding.deckView.visibility = View.GONE
            binding.drawingView.layoutParams.height = WindowManager.LayoutParams.MATCH_PARENT
            binding.drawingView.requestLayout()
        } else {
            binding.deckView.visibility = View.VISIBLE
            // LinearLayout weight로 되돌린다 (activity_main.xml의 layout_weight 참조)
            val params = binding.drawingView.layoutParams
                as android.widget.LinearLayout.LayoutParams
            params.height = 0
            params.weight = 0.6f
            binding.drawingView.layoutParams = params
            binding.drawingView.requestLayout()
        }
        resetScreenTimeout()
    }

    private fun dimScreen() {
        if (isScreenDimmed) return
        isScreenDimmed = true
        val attrs = window.attributes
        attrs.screenBrightness = 0.02f
        window.attributes = attrs
        binding.screenDimOverlay.visibility = View.VISIBLE
    }

    private fun undimScreen() {
        isScreenDimmed = false
        val attrs = window.attributes
        attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attrs
        binding.screenDimOverlay.visibility = View.GONE
        resetScreenTimeout()
    }

    // Screen stays ON while the app is in the foreground (deck/drawing use needs
    // instant access — a 5 s auto-dim hid the buttons and the canvas).
    // FLAG_KEEP_SCREEN_ON (set in onCreate) keeps the display awake; the old
    // 5 s dim timer is disabled. Battery tradeoff: the screen draws power while
    // the app is open, so keep the phone on its charger during long sessions.
    // dimScreen()/undimScreen()/screenDimOverlay are kept for a future idle-dim
    // setting, but nothing calls them now.
    private fun startScreenTimeout() {
        screenHandler.removeCallbacks(screenTimeoutRunnable)
    }

    private fun resetScreenTimeout() {
        if (isScreenDimmed) undimScreen()
        startScreenTimeout()
    }

    override fun onResume() {
        super.onResume()
        bleHid.startAdvertising()
        startScreenTimeout()
    }

    override fun onPause() {
        super.onPause()
        // 화면이 꺼져도 BLE 연결 유지. Advertising만 중단하지 않는다
        screenHandler.removeCallbacks(screenTimeoutRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(chargingReceiver)
        } catch (e: IllegalArgumentException) {
            // 이미 해제됨
        }
        screenHandler.removeCallbacks(screenTimeoutRunnable)
        bleHid.release()
    }
}
