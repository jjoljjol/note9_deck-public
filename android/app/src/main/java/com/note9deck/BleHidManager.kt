package com.note9deck

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * BLE HID Manager - Phase 1: Keyboard, Phase 2: Digitizer 추가됨
 * - HID over GATT (HOGP) 사용, Android 9+ BluetoothHidDevice API 기준
 * - Battery Service 0x180F로 폰 배터리 %를 PC에 보고 (GATT 서버)
 *
 * HID Report 구조 (디스크립터는 HID_DESCRIPTOR 참조):
 * - Keyboard: Report ID 1, 페이로드 8바이트 (Modifier + Reserved + 6 Keycode)
 *   - F13=0x68 ~ F20=0x6F, 전송 시 ID 바이트 포함 9바이트
 * - Digitizer (Phase 2): Report ID 2, 페이로드 9바이트
 *   [Buttons(1B)][X(2B LE)][Y(2B LE)][Pressure(2B LE)][TiltX(1B)][TiltY(1B)]
 *   - Android의 BluetoothHidDevice.sendReport()는 data에 Report ID를
 *     포함하지 않는다 ("Report data, not including Report Id"). 스택이
 *     ID 바이트를 앞에 붙여서 보내므로, 실제 전송되는 리포트는 10바이트다.
 *   - X/Y: 0..32767, Pressure: 0..4095 (곡선 pow(p, 1.3)),
 *     Tilt X/Y: -127..127 (각도 -90..90도를 스케일, §6.2 주석 참조)
 *
 * 키 전송은 Press Report 후 즉시 Release Report를 보낸다.
 * 길게 누르기(종료/절전)는 여기서가 아니라 DeckView의 LongPress로 1초/1.5초 유지 후 전송한다.
 *
 * 저전력: 폴링 없음. 버튼 누를 때만 HID Report 전송. Idle 시 연결 간격은
 * 호스트(PC BlueZ)가 협상한다. 광고는 연결이 끊겼을 때만, 연결되면 중단한다.
 * 펜 리포트도 동일하다: 바이트가 같은 연속 리포트는 보내지 않는다 (sendPen 참조).
 */
@SuppressLint("MissingPermission")
class BleHidManager(private val context: Context) {

    companion object {
        private const val TAG = "BleHidManager"
        // sendReport()의 id는 Int, replyReport()/onGetReport()의 id는 Byte다.
        // 상수는 Int로 두고, Byte가 필요한 곳에서는 .toByte() / .toInt()로 맞춘다.
        // HID 스펙상 리포트 ID를 하나라도 쓰면 모든 리포트에 ID가 있어야 한다.
        // 키보드 무ID + 디지타이저 ID 1 조합은 스펙 위반이라 호스트/스택의
        // 디스크립터 파서가 통째로 거부할 수 있다 (2026-12-05: 시스템 HID
        // 등록은 성공하는데 0x1812 서비스가 GATT에 안 뜨는 현상). 그래서
        // 키보드 ID 1, 디지타이저 ID 2로 둘 다 ID를 준다.
        private const val REPORT_ID_KEYBOARD: Int = 1
        private const val REPORT_ID_DIGITIZER: Int = 2

        // Digitizer (Phase 2) 리포트 범위 — HID 디스크립터와 같은 값이어야 한다.
        private const val DIGITIZER_MAX_XY = 32767
        private const val DIGITIZER_MAX_PRESSURE = 4095
        /** Digitizer 페이로드 크기 (Report ID 제외): Buttons 1 + X 2 + Y 2 + Pressure 2 + Tilt 2. */
        private const val DIGITIZER_REPORT_BYTES = 9

        /**
         * Letterboxing 목표 화면 비율 (가로/세로). 기본값 16:9 가로형 PC 화면.
         * 이 값 하나만 바꾸면 매핑이 따라간다. 자세한 가정은 mapPenXY() 주석 참조.
         */
        private const val TARGET_ASPECT_RATIO = 16f / 9f

        /**
         * Letterboxing 켜기/끄기. true면 DrawingView를 TARGET_ASPECT_RATIO
         * 직사각형에 맞춰 HID 공간에 넣는다. Krita 테스트에서 선이 가로로
         * 늘어나 보이면 호스트가 축을 독립적으로 매핑하는 것이므로 false로
         * 바꿔서 전체 HID 범위를 쓴다 (mapPenXY() 주석 참조).
         */
        // 2026-12-06: 원이 좌우로 퍼짐 (가로로 늘어남) — libinput이 축을 독립
        // 매핑하므로 레터박스가 오히려 왜곡을 키운다. false로 끄면 원은 세로로
        // ~13.5% 길쭉해지는 정도로 줄어든다 (폰 18.5:9 vs 화면 16:9).
        private const val LETTERBOX_TO_TARGET_ASPECT = false

        // DrawingView 실측 비율 (가로/세로). uiautomator 실측 2026-12-06:
        // DrawingView bounds [0,253][1080,2181] → 1080 x 1928, 세로형.
        // 앱은 portrait 고정이라 이 값은 안 바뀐다. 원이 좌우로 퍼지는 건
        // 세로형 폰 화면을 가로형 PC 화면에 그대로 늘려서 매핑하기 때문이라,
        // HID 정사각형 안에 폰 화면 비율 그대로(세로형) 넣어야 원이 원으로 보인다.
        // → X는 가운데 56% 범위만 쓰고 Y는 전체를 쓴다 (mapPenXY 참조).
        private const val VIEW_ASPECT_RATIO = 1080f / 1928f

        // 노트북 BT 컨트롤러 주소 (deck.yaml/RelayManager의 WoL 대상과 동일).
        private const val NOTEBOOK_BT_ADDRESS = "XX:XX:XX:XX:XX:XX"

        // HID Service UUID 0x1812, Battery Service UUID 0x180F
        private val HID_SERVICE_UUID = UUID.fromString("00001812-0000-1000-8000-00805f9b34fb")
        private val BATTERY_SERVICE_UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val BATTERY_LEVEL_UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

        // HID GATT 특성/디스크립터 UUID (직접 올리는 0x1812 서비스용, HOGP 표준)
        private val HID_INFORMATION_UUID = UUID.fromString("00002a4a-0000-1000-8000-00805f9b34fb")
        private val REPORT_MAP_UUID = UUID.fromString("00002a4b-0000-1000-8000-00805f9b34fb")
        private val HID_CONTROL_POINT_UUID = UUID.fromString("00002a4c-0000-1000-8000-00805f9b34fb")
        private val REPORT_UUID = UUID.fromString("00002a4d-0000-1000-8000-00805f9b34fb")
        private val PROTOCOL_MODE_UUID = UUID.fromString("00002a4e-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val REPORT_REF_UUID = UUID.fromString("00002908-0000-1000-8000-00805f9b34fb")

        // 표준 키보드 리포트 디스크립터.
        // 주의: Logical Maximum을 0x73(F24)까지 열어 F13(0x68)~F20(0x6F)이
        // 디스크립터 범위를 벗어나지 않게 했다. 부트 키보드의 0x65 그대로 두면
        // F13 이상이 잘릴 수 있다.
        private val HID_DESCRIPTOR: ByteArray = byteArrayOf(
            0x05.toByte(), 0x01.toByte(), // Usage Page (Generic Desktop)
            0x09.toByte(), 0x06.toByte(), // Usage (Keyboard)
            0xA1.toByte(), 0x01.toByte(), // Collection (Application)
            0x85.toByte(), 0x01.toByte(), //   Report ID (1)
            0x05.toByte(), 0x07.toByte(), //   Usage Page (Key Codes)
            0x19.toByte(), 0xE0.toByte(), //   Usage Minimum (224)
            0x29.toByte(), 0xE7.toByte(), //   Usage Maximum (231)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(), //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(), //   Report Size (1)
            0x95.toByte(), 0x08.toByte(), //   Report Count (8)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute) - Modifier
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x75.toByte(), 0x08.toByte(), //   Report Size (8)
            0x81.toByte(), 0x03.toByte(), //   Input (Constant) - Reserved
            0x95.toByte(), 0x05.toByte(), //   Report Count (5)
            0x75.toByte(), 0x01.toByte(), //   Report Size (1)
            0x05.toByte(), 0x08.toByte(), //   Usage Page (LEDs)
            0x19.toByte(), 0x01.toByte(), //   Usage Minimum (1)
            0x29.toByte(), 0x05.toByte(), //   Usage Maximum (5)
            0x91.toByte(), 0x02.toByte(), //   Output (Data, Variable, Absolute) - LEDs
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x75.toByte(), 0x03.toByte(), //   Report Size (3)
            0x91.toByte(), 0x03.toByte(), //   Output (Constant) - LED padding
            0x95.toByte(), 0x06.toByte(), //   Report Count (6)
            0x75.toByte(), 0x08.toByte(), //   Report Size (8)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x25.toByte(), 0x73.toByte(), //   Logical Maximum (115, F24) - F13~F20 포함
            0x05.toByte(), 0x07.toByte(), //   Usage Page (Key Codes)
            0x19.toByte(), 0x00.toByte(), //   Usage Minimum (0)
            0x29.toByte(), 0x73.toByte(), //   Usage Maximum (115)
            0x81.toByte(), 0x00.toByte(), //   Input (Data, Array)
            0xC0.toByte(), // End Collection (Keyboard)
            // ---- Digitizer (Phase 2, Report ID 2) — Keyboard 컬렉션과 별개 ----
            // Input 비트 합계: Buttons 3 + padding 5 + X 16 + Y 16 + Pressure 16
            // + Tilt 8 + 8 = 72비트 = 9바이트 페이로드. Report ID 1바이트를
            // 합쳐서 전송되는 리포트는 10바이트다.
            0x05.toByte(), 0x0D.toByte(), // Usage Page (Digitizer)
            0x09.toByte(), 0x02.toByte(), // Usage (Pen)
            0xA1.toByte(), 0x01.toByte(), // Collection (Application)
            0x85.toByte(), 0x02.toByte(), //   Report ID (2)
            0x09.toByte(), 0x42.toByte(), //   Usage (Tip Switch)
            0x09.toByte(), 0x44.toByte(), //   Usage (Barrel Switch)
            0x09.toByte(), 0x32.toByte(), //   Usage (In Range)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(), //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(), //   Report Size (1)
            0x95.toByte(), 0x03.toByte(), //   Report Count (3)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute)
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x75.toByte(), 0x05.toByte(), //   Report Size (5)
            0x81.toByte(), 0x03.toByte(), //   Input (Constant) - 5비트 패딩
            // X/Y는 물리 크기(Physical Min/Max + Unit)를 따로 줘야 커널이
            // 해상도(resolution)를 계산한다. 해상도가 0이면 libinput이
            // "missing tablet capabilities: resolution"으로 태블릿을 무시한다
            // (2026-12-05 확인). 노트9 화면 물리 크기: 71mm x 146mm
            // (1440x2960, 516ppi). X와 Y의 물리 최대가 달라서 Input을 나눈다.
            // 와이어 포맷은 그대로 (X 16비트 + Y 16비트, 순서 동일).
            0x05.toByte(), 0x01.toByte(), //   Usage Page (Generic Desktop)
            0x09.toByte(), 0x30.toByte(), //   Usage (X)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x26.toByte(), 0xFF.toByte(), 0x7F.toByte(), // Logical Maximum (32767)
            0x35.toByte(), 0x00.toByte(), //   Physical Minimum (0)
            0x46.toByte(), 0x47.toByte(), 0x00.toByte(), // Physical Maximum (71mm)
            0x65.toByte(), 0x11.toByte(), //   Unit (SI Linear, mm)
            0x55.toByte(), 0x00.toByte(), //   Unit Exponent (0)
            0x75.toByte(), 0x10.toByte(), //   Report Size (16)
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute)
            0x09.toByte(), 0x31.toByte(), //   Usage (Y)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x26.toByte(), 0xFF.toByte(), 0x7F.toByte(), // Logical Maximum (32767)
            0x35.toByte(), 0x00.toByte(), //   Physical Minimum (0)
            0x46.toByte(), 0x92.toByte(), 0x00.toByte(), // Physical Maximum (146mm)
            0x75.toByte(), 0x10.toByte(), //   Report Size (16)
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute)
            // 압력/틸트는 공간 축이 아니라서 물리 스케일 해제 (해상도 0 유지)
            0x65.toByte(), 0x00.toByte(), //   Unit (None)
            0x35.toByte(), 0x00.toByte(), //   Physical Minimum (0)
            0x46.toByte(), 0x00.toByte(), 0x00.toByte(), // Physical Maximum (0)
            0x05.toByte(), 0x0D.toByte(), //   Usage Page (Digitizer)
            0x09.toByte(), 0x30.toByte(), //   Usage (Tip Pressure)
            0x15.toByte(), 0x00.toByte(), //   Logical Minimum (0)
            0x26.toByte(), 0xFF.toByte(), 0x0F.toByte(), // Logical Maximum (4095)
            0x75.toByte(), 0x10.toByte(), //   Report Size (16)
            0x95.toByte(), 0x01.toByte(), //   Report Count (1)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute)
            0x09.toByte(), 0x3D.toByte(), //   Usage (Tilt X)
            0x09.toByte(), 0x3E.toByte(), //   Usage (Tilt Y)
            0x15.toByte(), 0x81.toByte(), //   Logical Minimum (-127)
            0x25.toByte(), 0x7F.toByte(), //   Logical Maximum (127)
            0x75.toByte(), 0x08.toByte(), //   Report Size (8)
            0x95.toByte(), 0x02.toByte(), //   Report Count (2)
            0x81.toByte(), 0x02.toByte(), //   Input (Data, Variable, Absolute)
            0xC0.toByte() // End Collection (Digitizer)
        )
    }

    // F13~F20 HID Usage ID (USB HID Usage Table)
    private val deckKeyMap = mapOf(
        "F13" to 0x68,
        "F14" to 0x69,
        "F15" to 0x6A,
        "F16" to 0x6B,
        "F17" to 0x6C,
        "F18" to 0x6D,
        "F19" to 0x6E,
        "F20" to 0x6F
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter

    private var hidDevice: BluetoothHidDevice? = null
    private var hostDevice: BluetoothDevice? = null

    /** 마지막으로 보낸 Digitizer 페이로드 (9바이트). 바이트가 같은 연속 리포트 건너뛰기용. */
    private var lastPenReport: ByteArray? = null
    /** 마지막으로 보낸 키보드 리포트 (8바이트, Report ID 제외). GATT 읽기 요청 응답용. */
    private var lastKeyboardReport: ByteArray? = null
    private var gattServer: BluetoothGattServer? = null
    private var batteryCharacteristic: BluetoothGattCharacteristic? = null
    private var isAppRegistered = false
    private var isAdvertising = false
    // 직접 올리는 HID GATT 서비스(0x1812) 상태. 시스템 BluetoothHidDevice는
    // 이 노트9에서 0x1812를 노출하지 않으므로, 이 서비스가 실제 HID 경로다.
    private var keyboardReportChar: BluetoothGattCharacteristic? = null
    private var digitizerReportChar: BluetoothGattCharacteristic? = null
    private var gattHostDevice: BluetoothDevice? = null
    private var keyboardNotifyEnabled = false
    private var digitizerNotifyEnabled = false
    /** release()로 의도적으로 해제 중이면 true. 그 외의 unregister는 복구 대상이다. */
    private var isReleasing = false

    /** MainActivity가 BLE 연결 상태를 UI에 표시할 때 쓴다. */
    var onConnectionChanged: ((connected: Boolean, deviceName: String?) -> Unit)? = null
    var onBatteryReported: ((percent: Int) -> Unit)? = null

    val isConnected: Boolean get() = hostDevice != null

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            super.onAppStatusChanged(pluggedDevice, registered)
            isAppRegistered = registered
            Log.i(TAG, "HID app registered=$registered")
            if (registered) connectToHost()
            if (!registered && !isReleasing) {
                // 의도치 않은 해제 (2026-12-05에 등록 3.5분 뒤 자발적 해제 관측).
                // 앱이 살아 있는 한 1초 뒤 다시 등록한다. 해제 중이면 건드리지 않는다.
                Log.w(TAG, "HID app unexpectedly unregistered - re-registering in 1s")
                mainHandler.postDelayed({
                    if (!isReleasing && !isAppRegistered) registerHidApp()
                }, 1000)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            super.onConnectionStateChanged(device, state)
            if (state == BluetoothProfile.STATE_CONNECTED) {
                hostDevice = device
                stopAdvertising()
                Log.i(TAG, "HID connected: ${device?.name} ${device?.address}")
                mainHandler.post {
                    onConnectionChanged?.invoke(true, device?.name ?: device?.address)
                }
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                if (hostDevice?.address == device?.address) hostDevice = null
                // 연결이 끊기면 호스트 상태도 초기화되므로, 재연결 후 첫 펜
                // 리포트는 이전 것과 바이트가 같아도 반드시 보내야 한다.
                lastPenReport = null
                Log.i(TAG, "HID disconnected: ${device?.address}")
                mainHandler.post {
                    onConnectionChanged?.invoke(false, null)
                }
                // 연결이 끊기면 다시 광고 시작 (Idle 광고 간격: 시스템 기본, 폴링 없음)
                startAdvertising()
                connectToHost()
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            super.onGetReport(device, type, id, bufferSize)
            // 호스트가 리포트를 ID로 요청하면 그 ID의 리포트로 답한다.
            // replyReport()의 data도 Report ID를 포함하지 않는다 (sendReport와 동일).
            if (id.toInt() == REPORT_ID_DIGITIZER) {
                hidDevice?.replyReport(device, type, id,
                    lastPenReport ?: ByteArray(DIGITIZER_REPORT_BYTES))
            } else {
                hidDevice?.replyReport(device, type, REPORT_ID_KEYBOARD.toByte(),
                    byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            super.onSetReport(device, type, id, data)
            // LED 상태(NumLock 등)는 Phase 1에서 쓰지 않는다. 무시하고 받기만 한다.
            Log.d(TAG, "onSetReport type=$type id=$id data=${data?.joinToString()}")
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hidDevice = proxy as BluetoothHidDevice
            registerHidApp()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) hidDevice = null
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            super.onConnectionStateChange(device, status, newState)
            Log.d(TAG, "GATT connection ${device?.address} -> $newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // GATT 연결만으로는 HID 호스트가 아니다 (nRF 같은 조회용 클라이언트도
                // 연결된다). 진짜 HID 호스트는 Report 특성 알림(CCCD)을 켠다.
                if (gattHostDevice == null) gattHostDevice = device
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (gattHostDevice?.address == device?.address) {
                    gattHostDevice = null
                    keyboardNotifyEnabled = false
                    digitizerNotifyEnabled = false
                    Log.i(TAG, "HID GATT host disconnected: ${device?.address}")
                    mainHandler.post { onConnectionChanged?.invoke(false, null) }
                    startAdvertising()
                }
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice?, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic?) {
            super.onCharacteristicReadRequest(device, requestId, offset, characteristic)
            val value: ByteArray = when (characteristic?.uuid) {
                REPORT_MAP_UUID -> HID_DESCRIPTOR
                HID_INFORMATION_UUID -> byteArrayOf(0x11, 0x01, 0x00, 0x03)
                PROTOCOL_MODE_UUID -> byteArrayOf(0x01)
                REPORT_UUID -> when (characteristic) {
                    keyboardReportChar -> lastKeyboardReport ?: ByteArray(8)
                    digitizerReportChar -> lastPenReport ?: ByteArray(DIGITIZER_REPORT_BYTES)
                    else -> ByteArray(0)
                }
                else -> ByteArray(0)
            }
            val sliced = if (offset in value.indices) value.copyOfRange(offset, value.size) else ByteArray(0)
            try {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, sliced)
            } catch (e: SecurityException) {
                Log.e(TAG, "GATT read response needs BLUETOOTH_CONNECT permission", e)
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice?, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor?) {
            super.onDescriptorReadRequest(device, requestId, offset, descriptor)
            val value: ByteArray = when (descriptor?.uuid) {
                CCCD_UUID -> {
                    val enabled = when (descriptor?.characteristic) {
                        keyboardReportChar -> keyboardNotifyEnabled
                        digitizerReportChar -> digitizerNotifyEnabled
                        else -> false
                    }
                    if (enabled) byteArrayOf(0x01, 0x00) else byteArrayOf(0x00, 0x00)
                }
                REPORT_REF_UUID -> {
                    val id = when (descriptor?.characteristic) {
                        keyboardReportChar -> REPORT_ID_KEYBOARD
                        digitizerReportChar -> REPORT_ID_DIGITIZER
                        else -> 0
                    }
                    byteArrayOf(id.toByte(), 0x01)
                }
                else -> ByteArray(0)
            }
            try {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            } catch (e: SecurityException) {
                Log.e(TAG, "GATT descriptor read needs BLUETOOTH_CONNECT permission", e)
            }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice?, requestId: Int, descriptor: BluetoothGattDescriptor?, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            super.onDescriptorWriteRequest(device, requestId, descriptor, preparedWrite, responseNeeded, offset, value)
            if (descriptor?.uuid == CCCD_UUID) {
                val enabled = value?.getOrNull(0) == 0x01.toByte()
                when (descriptor?.characteristic) {
                    keyboardReportChar -> keyboardNotifyEnabled = enabled
                    digitizerReportChar -> digitizerNotifyEnabled = enabled
                }
                Log.i(TAG, "CCCD notifications ${if (enabled) "ON" else "OFF"} for ${descriptor?.characteristic?.uuid}")
                if (enabled) {
                    // 호스트가 Report 알림을 켰다 = 진짜 HID 호스트. 연결로 취급한다.
                    stopAdvertising()
                    mainHandler.post { onConnectionChanged?.invoke(true, device?.name ?: device?.address) }
                }
            }
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                } catch (e: SecurityException) {
                    Log.e(TAG, "GATT descriptor write response needs BLUETOOTH_CONNECT permission", e)
                }
            }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice?, requestId: Int, characteristic: BluetoothGattCharacteristic?, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            super.onCharacteristicWriteRequest(device, requestId, characteristic, preparedWrite, responseNeeded, offset, value)
            // Protocol Mode / Control Point / 키보드 LED 출력 리포트: 받고 OK만 답한다.
            Log.d(TAG, "GATT write ${characteristic?.uuid} value=${value?.joinToString()}")
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                } catch (e: SecurityException) {
                    Log.e(TAG, "GATT write response needs BLUETOOTH_CONNECT permission", e)
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
            super.onNotificationSent(device, status)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "GATT notification failed status=$status")
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            super.onStartSuccess(settingsInEffect)
            isAdvertising = true
            Log.i(TAG, "BLE advertising started")
        }

        override fun onStartFailure(errorCode: Int) {
            super.onStartFailure(errorCode)
            isAdvertising = false
            Log.w(TAG, "BLE advertising failed: $errorCode")
        }
    }

    /** 연결 재시도 루프: 끊긴 동안 10초마다 호스트에 HID 연결을 시도한다. */
    private fun scheduleConnectRetry(delayMs: Long = 10_000) {
        mainHandler.postDelayed({
            if (!isReleasing && hostDevice == null && !keyboardNotifyEnabled && !digitizerNotifyEnabled) {
                connectToHost()
            }
            if (!isReleasing) scheduleConnectRetry()
        }, delayMs)
    }

    /** HID 프로파일 + 배터리 GATT 서버를 열고 앱을 등록한다. MainActivity.onCreate에서 1회 호출. */
    /** init()이 두 번 불리면 두 번째 GATT 서버 + 두 번째 HID 등록이 생겨 연결
     *  상태가 꼬인다 (2026-12-05: initBle이 onCreate와 권한 콜백에서 두 번 불려
     *  HID가 붙었다가 1초 안에 hostDevice가 null이 됐다). 한 번만 초기화한다. */
    @Volatile
    private var initialized = false

    fun init() {
        if (initialized) {
            Log.d(TAG, "init() already called - ignoring duplicate")
            return
        }
        initialized = true
        val adapter = bluetoothAdapter
        if (adapter == null) {
            Log.e(TAG, "Bluetooth not supported on this device")
            return
        }
        if (!adapter.isEnabled) {
            Log.w(TAG, "Bluetooth is off - MainActivity should ask the user to enable it")
            return
        }
        startBatteryService()
        startHidService()
        adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        scheduleConnectRetry(5_000)
    }

    private fun registerHidApp() {
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Note9 Deck",
            "Note9 Deck + Drawing Pad",
            "com.note9deck",
            BluetoothHidDevice.SUBCLASS1_KEYBOARD,
            HID_DESCRIPTOR
        )
        val inQos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_GUARANTEED, 250, 9, 0, 11250, 0
        )
        val outQos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_GUARANTEED, 250, 9, 0, 11250, 0
        )
        // registerApp() 서명 (API 29+): (sdp, inQos, outQos, executor, callback).
        // null + Runnable을 넘기던 기존 호출은 컴파일이 안 된다.
        try {
            hidDevice?.registerApp(sdp, inQos, outQos, context.mainExecutor, hidCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "registerApp needs BLUETOOTH_CONNECT permission", e)
        }
    }

    private fun startBatteryService() {
        try {
            gattServer = bluetoothManager.openGattServer(context, gattServerCallback)
            val service = BluetoothGattService(
                BATTERY_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            batteryCharacteristic = BluetoothGattCharacteristic(
                BATTERY_LEVEL_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            service.addCharacteristic(batteryCharacteristic)
            gattServer?.addService(service)
        } catch (e: SecurityException) {
            Log.e(TAG, "Battery GATT server needs BLUETOOTH_CONNECT permission", e)
        }
    }

    /**
     * HID GATT 서비스(0x1812)를 직접 올린다. 시스템 BluetoothHidDevice.registerApp()는
     * 이 노트9(Android 10)에서 등록 성공을 보고하면서도 GATT에 0x1812 서비스를
     * 노출하지 않는다 (2026-12-05 nRF + dumpsys 확인). 그래서 배터리 서비스처럼
     * 직접 GATT 서버에 HID 서비스를 만들고, 리포트는 notify로 보낸다. 호스트(BlueZ
     * HOGP)는 표준 HID 서비스만 보면 되므로 시스템 프로파일이 없어도 동작한다.
     * Report 특성 값은 Report ID를 포함하지 않는다 (ID는 Report Reference
     * 디스크립터 0x2908이 알려준다). 키보드/펜 리포트 전송은 아래 sendKeyboardReport/
     * sendDigitizerReport가 GATT notify 우선, 시스템 HID 프로파일은 폴백으로 쓴다.
     */
    private fun startHidService() {
        val server = gattServer ?: run {
            Log.e(TAG, "Cannot start HID service - GATT server is null")
            return
        }
        val service = BluetoothGattService(HID_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val hidInfo = BluetoothGattCharacteristic(
            HID_INFORMATION_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = byteArrayOf(0x11, 0x01, 0x00, 0x03) }
        val reportMap = BluetoothGattCharacteristic(
            REPORT_MAP_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply { value = HID_DESCRIPTOR }
        val controlPoint = BluetoothGattCharacteristic(
            HID_CONTROL_POINT_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val protocolMode = BluetoothGattCharacteristic(
            PROTOCOL_MODE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        ).apply { value = byteArrayOf(0x01) }
        keyboardReportChar = BluetoothGattCharacteristic(
            REPORT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        ).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            addDescriptor(BluetoothGattDescriptor(REPORT_REF_UUID,
                BluetoothGattDescriptor.PERMISSION_READ).apply {
                value = byteArrayOf(REPORT_ID_KEYBOARD.toByte(), 0x01)
            })
        }
        digitizerReportChar = BluetoothGattCharacteristic(
            REPORT_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            addDescriptor(BluetoothGattDescriptor(REPORT_REF_UUID,
                BluetoothGattDescriptor.PERMISSION_READ).apply {
                value = byteArrayOf(REPORT_ID_DIGITIZER.toByte(), 0x01)
            })
        }
        service.addCharacteristic(hidInfo)
        service.addCharacteristic(reportMap)
        service.addCharacteristic(controlPoint)
        service.addCharacteristic(keyboardReportChar)
        service.addCharacteristic(digitizerReportChar)
        service.addCharacteristic(protocolMode)
        val ok = try {
            server.addService(service)
        } catch (e: SecurityException) {
            Log.e(TAG, "HID GATT service needs BLUETOOTH_CONNECT permission", e)
            false
        }
        Log.i(TAG, "HID GATT service added=$ok")
    }

    /** 키보드 리포트(8바이트) 전송: GATT notify 우선, 시스템 HID 프로파일은 폴백. */
    private fun sendKeyboardReport(data: ByteArray): Boolean {
        lastKeyboardReport = data
        val gattHost = gattHostDevice
        if (gattHost != null && keyboardNotifyEnabled && keyboardReportChar != null) {
            keyboardReportChar!!.value = data
            return try {
                gattServer?.notifyCharacteristicChanged(gattHost, keyboardReportChar, false) == true
            } catch (e: SecurityException) {
                Log.e(TAG, "Keyboard notify needs BLUETOOTH_CONNECT permission", e)
                false
            }
        }
        val host = hostDevice
        val hid = hidDevice
        if (host != null && hid != null) {
            return try {
                val ok = hid.sendReport(host, REPORT_ID_KEYBOARD, data)
                if (!ok) Log.w(TAG, "hid.sendReport returned false (system HID profile not forwarding?)")
                ok
            } catch (e: SecurityException) {
                Log.e(TAG, "sendReport needs BLUETOOTH_CONNECT permission", e)
                false
            }
        }
        return false
    }

    /** Digitizer 리포트(9바이트) 전송: GATT notify 우선, 시스템 HID 프로파일은 폴백. */
    private fun sendDigitizerReport(data: ByteArray): Boolean {
        val gattHost = gattHostDevice
        if (gattHost != null && digitizerNotifyEnabled && digitizerReportChar != null) {
            digitizerReportChar!!.value = data
            return try {
                gattServer?.notifyCharacteristicChanged(gattHost, digitizerReportChar, false) == true
            } catch (e: SecurityException) {
                Log.e(TAG, "Pen notify needs BLUETOOTH_CONNECT permission", e)
                false
            }
        }
        val host = hostDevice
        val hid = hidDevice
        if (host != null && hid != null) {
            return try {
                hid.sendReport(host, REPORT_ID_DIGITIZER, data)
            } catch (e: SecurityException) {
                Log.e(TAG, "sendReport(pen) needs BLUETOOTH_CONNECT permission", e)
                false
            }
        }
        return false
    }

    fun startAdvertising() {
        val advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: run {
            Log.w(TAG, "No BLE advertiser (Bluetooth off or unsupported)")
            return
        }
        if (isAdvertising || isConnected || keyboardNotifyEnabled || digitizerNotifyEnabled) return
        if (!isAppRegistered) {
            // 앱 등록이 아직이면 광고만 먼저 시작하고, 등록 완료 후 호스트가 연결한다.
            Log.d(TAG, "Advertising before HID app registration completes")
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .addServiceUuid(ParcelUuid(HID_SERVICE_UUID))
            .build()
        try {
            advertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "startAdvertising needs BLUETOOTH_ADVERTISE permission", e)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Advertising already started or adapter off", e)
        }
    }

    fun stopAdvertising() {
        if (!isAdvertising) return
        try {
            bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "stopAdvertising needs BLUETOOTH_ADVERTISE permission", e)
        }
        isAdvertising = false
    }

    /**
     * 호스트(노트북)에 HID 연결을 건다. 실제 BLE 키보드가 하는 방식이다: 폰이
     * 본디드 호스트에 직접 연결을 시도하면, 호스트(BlueZ)가 LE로 연결하고 HOGP
     * 입력 장치를 만든다. 광고만 기다리는 방식으로는 BlueZ가 HID를 안 집는다
     * (배터리 플러그인만 LE로 잠깐 연결하고 끊는다, 2026-12-05 확인).
     */
    /** 마지막 HID 연결 시도 시각. 펜 이벤트가 초당 수십 번 들어와도 연결 시도를
     *  남발하지 않도록 스로틀한다 (2026-12-05: 스로틀 없이 sendPen이 매 이벤트마다
     *  connect()를 호출해 스택을 스팸하고 재연결을 막았다). */
    private var lastConnectAttemptMs = 0L

    fun connectToHost() {
        val now = System.currentTimeMillis()
        if (now - lastConnectAttemptMs < 5_000) return
        lastConnectAttemptMs = now
        val hid = hidDevice ?: run {
            Log.d(TAG, "connectToHost: HID proxy not ready")
            return
        }
        if (hostDevice != null || keyboardNotifyEnabled || digitizerNotifyEnabled) return
        val notebook = bluetoothAdapter?.bondedDevices?.firstOrNull {
            it.address.equals(NOTEBOOK_BT_ADDRESS, ignoreCase = true)
        } ?: run {
            Log.w(TAG, "connectToHost: notebook $NOTEBOOK_BT_ADDRESS not bonded")
            return
        }
        try {
            val ok = hid.connect(notebook)
            Log.i(TAG, "HID connect to ${notebook.address} requested=$ok")
        } catch (e: SecurityException) {
            Log.e(TAG, "HID connect needs BLUETOOTH_CONNECT permission", e)
        }
    }

    /**
     * 덱 버튼 1회 전송: Press Report 후 50ms 뒤 Release Report.
     * 길게 누르기(종료/절전)는 DeckView가 임계시간을 채운 뒤에야 이 함수를 부른다.
     * 볼륨 hold_repeat는 DeckView가 이 함수를 반복 호출한다.
     */
    fun sendDeckKey(hidKey: String) {
        val code = deckKeyMap[hidKey] ?: run {
            Log.w(TAG, "Unknown HID key: $hidKey")
            return
        }
        if (gattHostDevice == null && hostDevice == null) {
            Log.w(TAG, "sendDeckKey($hidKey) ignored - no HID host connected")
            connectToHost()
            return
        }
        val press = byteArrayOf(0, 0, code.toByte(), 0, 0, 0, 0, 0)
        val release = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0)
        val sent = sendKeyboardReport(press)
        Log.d(TAG, "sendDeckKey($hidKey) press sent=$sent")
        if (!sent) return
        // 50ms 뒤 떼기: 너무 빠르면 호스트가 키를 놓칠 수 있고, 너무 느리면 반복 입력이 된다.
        mainHandler.postDelayed({ sendKeyboardReport(release) }, 50)
    }

    /**
     * S Pen 이벤트를 Digitizer HID 리포트(Report ID 1)로 PC에 보낸다.
     *
     * 리포트 (페이로드 9바이트, 리틀엔디안):
     * [Buttons][X lo][X hi][Y lo][Y hi][Pressure lo][Pressure hi][TiltX][TiltY]
     * - Buttons: bit0 Tip Switch, bit1 Barrel Switch, bit2 In Range
     * - X/Y: 0..32767 (mapPenXY()의 letterboxing 적용)
     * - Pressure: 0..4095, 곡선 pow(p, 1.3) (마스터 스펙 §3)
     * - Tilt X/Y: 각도 -90..90도를 -127..127로 스케일.
     *   (마스터 스펙 §3은 "HID -90~90 그대로"라고 적혀 있으나, HID Usage
     *   Tables의 Tilt 관례는 -127..127 범위이고 디스크립터도 그렇게
     *   선언했으므로 스케일한다. Krita 테스트에서 틸트가 이상하면
     *   디스크립터를 -90..90으로 바꾸고 스케일을 빼면 된다.)
     * - In Range는 펜이 닿아 있거나 호버 중일 때 ON. ACTION_UP은
     *   tip=false, hovering=false로 들어오므로 이 호출이 그대로
     *   pen-up 리포트(Tip OFF, In Range OFF)가 되어 호스트에서
     *   스트로크를 끝낸다.
     * - Report ID는 data에 넣지 않는다. Android의 BluetoothHidDevice가
     *   sendReport()의 id 인자로 받은 ID 바이트를 앞에 붙여 보내므로,
     *   실제 전송되는 리포트는 10바이트다 (공식 API 문서:
     *   "Report data, not including Report Id").
     * - 저전력 (§8): 바이트가 같은 연속 리포트는 보내지 않는다. 펜을
     *   가만히 들고 있으면 라디오가 조용하다. Tip/In Range 비트가
     *   바뀌는 pen-up은 이전 리포트와 달라서 항상 보내진다.
     */
    fun sendPen(
        xNorm: Float, yNorm: Float,
        pressureNorm: Float,
        tiltX: Float, tiltY: Float,
        tip: Boolean, barrel: Boolean, hovering: Boolean
    ) {
        if (gattHostDevice == null && hostDevice == null) {
            Log.d(TAG, "sendPen ignored - no HID host connected")
            connectToHost()
            return
        }
        val (xHid, yHid) = mapPenXY(xNorm, yNorm)
        val pressureHid = (pressureNorm.coerceIn(0f, 1f).pow(1.3f) * DIGITIZER_MAX_PRESSURE)
            .roundToInt().coerceIn(0, DIGITIZER_MAX_PRESSURE)
        val tiltXHid = ((tiltX.coerceIn(-90f, 90f) / 90f) * 127f)
            .roundToInt().coerceIn(-127, 127)
        val tiltYHid = ((tiltY.coerceIn(-90f, 90f) / 90f) * 127f)
            .roundToInt().coerceIn(-127, 127)

        var buttons = 0
        if (tip) buttons = buttons or 0x01
        if (barrel) buttons = buttons or 0x02
        if (tip || hovering) buttons = buttons or 0x04

        val report = byteArrayOf(
            buttons.toByte(),
            (xHid and 0xFF).toByte(), (xHid shr 8).toByte(),
            (yHid and 0xFF).toByte(), (yHid shr 8).toByte(),
            (pressureHid and 0xFF).toByte(), (pressureHid shr 8).toByte(),
            tiltXHid.toByte(), tiltYHid.toByte()
        )
        if (lastPenReport != null && lastPenReport.contentEquals(report)) return
        lastPenReport = report
        sendDigitizerReport(report)
    }

    /**
     * 정규화 좌표(0..1)를 HID 절대 좌표(0..32767)로 바꾼다.
     *
     * Letterboxing 가정 (이 함수가 전제하는 것 — Krita 테스트 전에 확인할 것):
     * - DrawingView의 그리기 영역은 TARGET_ASPECT_RATIO(기본 16:9 가로형
     *   PC 화면)와 같은 비율이라고 가정한다. 마스터 스펙 §3은 "폰 18.5:9
     *   vs PC 16:9 -> 캔버스 양쪽 여백으로 보정"을 말하는데, DrawingView는
     *   아직 그 여백을 구현하지 않아서 전체화면일 때 실제 뷰는 18.5:9다.
     *   이 경우 원은 세로로 최대 13.5% 정도 길쭉해 보인다 (16/18.5).
     *   정확히 맞추려면 DrawingView에 16:9 여백을 넣거나, 이 함수에
     *   실제 뷰 크기를 넘겨야 한다. Phase 2는 스펙의 16:9 가정을 그대로 둔다.
     * - 호스트(리눅스 libinput 태블릿)는 HID 영역을 화면에 비율을 유지하며
     *   매핑한다고 가정한다. 그래서 HID 정사각형 안에서 TARGET_ASPECT_RATIO
     *   직사각형(가로형이면 X 전체, Y는 가운데 18431 범위)을 쓰면
     *   그 직사각형이 화면 전체에 맞고, 원이 원으로 보인다.
     * - 만약 Krita 테스트에서 선이 가로로 늘어나 보이면 호스트가 X/Y 축을
     *   독립적으로 매핑하는 것이므로, LETTERBOX_TO_TARGET_ASPECT를
     *   false로 바꿔서 전체 HID 범위를 쓰면 된다 (한 줄 변경).
     */
    private fun mapPenXY(xNorm: Float, yNorm: Float): Pair<Int, Int> {
        val x = xNorm.coerceIn(0f, 1f)
        val y = yNorm.coerceIn(0f, 1f)
        if (!LETTERBOX_TO_TARGET_ASPECT) {
            // 세로형 폰 화면(1080x1928)을 HID 정사각형 안에 비율 그대로 넣는다.
            // X는 가운데 56% 범위(7209..25558), Y는 전체 범위. 이렇게 해야
            // 폰에서 그린 원이 PC 화면에서도 원으로 보인다. X 범위를 줄이는
            // 대신 화면 좌우는 덜 쓰게 된다 (세로형 태블릿을 가로형 화면에
            // 맞추는 정상적인 동작 — 비율을 맞추지 않으면 원이 좌우로 퍼진다).
            val width = (DIGITIZER_MAX_XY * VIEW_ASPECT_RATIO).roundToInt()
            val xOffset = (DIGITIZER_MAX_XY - width) / 2
            return (xOffset + x * width).roundToInt()
                .coerceIn(0, DIGITIZER_MAX_XY) to
                (y * DIGITIZER_MAX_XY).roundToInt().coerceIn(0, DIGITIZER_MAX_XY)
        }
        return if (TARGET_ASPECT_RATIO >= 1f) {
            // 가로형 목표 화면 (16:9): X 전체 범위, Y는 가운데 직사각형.
            // 16:9면 높이 18431, 위/아래 여백 7168.
            val height = (DIGITIZER_MAX_XY / TARGET_ASPECT_RATIO).roundToInt()
            val yOffset = (DIGITIZER_MAX_XY - height) / 2
            (x * DIGITIZER_MAX_XY).roundToInt().coerceIn(0, DIGITIZER_MAX_XY) to
                (yOffset + y * height).roundToInt().coerceIn(0, DIGITIZER_MAX_XY)
        } else {
            // 세로형 목표 화면: Y 전체 범위, X는 가운데 직사각형.
            val width = (DIGITIZER_MAX_XY * TARGET_ASPECT_RATIO).roundToInt()
            val xOffset = (DIGITIZER_MAX_XY - width) / 2
            (xOffset + x * width).roundToInt().coerceIn(0, DIGITIZER_MAX_XY) to
                (y * DIGITIZER_MAX_XY).roundToInt().coerceIn(0, DIGITIZER_MAX_XY)
        }
    }

    fun reportBattery(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        batteryCharacteristic?.value = byteArrayOf(clamped.toByte())
        val host = gattHostDevice ?: hostDevice
        if (host != null) {
            try {
                gattServer?.notifyCharacteristicChanged(host, batteryCharacteristic, false)
            } catch (e: SecurityException) {
                Log.e(TAG, "Battery notify needs BLUETOOTH_CONNECT permission", e)
            }
        }
        // 배터리 20% 미만이면 광고 간격을 늘린다 (§8 규칙 6). Phase 1에서는
        // 로그로 남기고, 광고 모드는 BALANCED를 유지한다 (간격 변경은 재광고 필요).
        if (clamped < 20) Log.w(TAG, "Battery low ($clamped%) - consider lengthening advertise interval")
        mainHandler.post { onBatteryReported?.invoke(clamped) }
    }

    /** 정리: 광고 중단 + HID 앱 해제 + GATT 서버 닫기. MainActivity.onDestroy에서 호출. */
    fun release() {
        isReleasing = true
        initialized = false
        hostDevice = null
        mainHandler.removeCallbacksAndMessages(null)
        gattHostDevice = null
        keyboardNotifyEnabled = false
        digitizerNotifyEnabled = false
        stopAdvertising()
        try {
            hidDevice?.unregisterApp()
        } catch (e: SecurityException) {
            Log.e(TAG, "unregisterApp needs BLUETOOTH_CONNECT permission", e)
        }
        try {
            gattServer?.close()
        } catch (e: SecurityException) {
            Log.e(TAG, "GATT close needs BLUETOOTH_CONNECT permission", e)
        }
        bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hidDevice)
        hidDevice = null
    }
}
