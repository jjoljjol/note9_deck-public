package com.note9deck

import android.content.Context
import android.os.BatteryManager
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * RelayManager - Note9 홈 네트워크 WoL 릴레이 모드 (내 소유 기기 전용)
 * - 집에 남아있을 때: WiFi + Tailscale ON, WoL 대기
 * - 평소: BLE 덱 모드, WiFi OFF
 * - 전환: 충전기 꽂힘 + 집 WiFi 연결 시 자동 전환
 *
 * WoL 매직 패킷: 6x 0xFF + MAC 16번 = 102바이트, UDP 255.255.255.255:9 브로드캐스트
 * 보안: Tailscale IP에서 온 요청만 허용. 외부 직접 노출 금지.
 *   이 클래스는 패킷을 보낼 뿐, 어떤 요청을 받을지는 MainActivity의
 *   HTTP 엔드포인트(Phase 3)나 Termux SSH wake 스크립트가 결정한다.
 *   두 경로 모두 Tailscale IP에서 온 요청만 허용해야 한다.
 *
 * Phase 1 범위: 이 파일은 컴파일되고 단위 로직(shouldEnterRelayMode,
 * sendWakePacket, parseMac)이 동작하지만, MainActivity는 자동 전환을
 * 켜지 않는다. 자동 전환 + WoL 엔드포인트는 Phase 3에서 활성화한다.
 */
class RelayManager(private val context: Context) {

    companion object {
        private const val TAG = "RelayManager"
        private const val WOL_PORT = 9
        private const val WOL_BROADCAST = "255.255.255.255"
        private const val WOL_RETRY = 3
        private const val WOL_RETRY_INTERVAL_MS = 5_000L
        private const val CHARGING_DEBOUNCE_MS = 60_000L
        private const val RELAY_MAX_BATTERY = 85
    }

    // TODO: 실제 값으로 교체 (deck.yaml relay.target.* 와 동일하게 유지할 것)
    var targetMac: String = "XX:XX:XX:XX:XX:XX" // deck.yaml relay.target.mac (WiFi MAC, WoWLAN)
    var targetName: String = "ZBook"
    var targetIp: String = "192.168.X.X" // 참고용, WoL은 MAC으로 보냄
    var tailscaleIp: String = "100.X.X.X" // 노트북 Tailscale IP
    var homeWifiSsid: String = "YOUR_SSID" // 집 WiFi SSID

    var isRelayMode: Boolean = false
        private set

    /** 수동 토글. null이면 자동 판정, true/false면 자동 전환을 무시하고 그 상태를 유지한다. */
    var manualOverride: Boolean? = null

    /** 릴레이 모드가 바뀔 때 UI에 알린다. */
    var onRelayModeChanged: ((isRelayMode: Boolean) -> Unit)? = null

    /** 마지막 WoL 전송 시각 (ms). 덱 UI의 "마지막 깨움" 표시에 쓴다. */
    var lastWakeTimeMs: Long = 0L
        private set

    // 충전 기반 전환 - 단순 충전 여부만으로는 오작동이 많아서 3조건 + 디바운스로 다듬음
    // 1) 충전 중이 60초 이상 지속  2) 집 WiFi 연결  3) 배터리 85% 미만 (100%에서 계속 꽂아두는 것 방지)
    // 해제: 충전기 분리 OR 집 WiFi 끊김 -> 즉시 덱 모드로 복귀 (디바운스 없음, 빠르게)
    private var chargingSinceMs: Long = 0
    fun shouldEnterRelayMode(isCharging: Boolean, currentSsid: String?, batteryPercent: Int, nowMs: Long): Boolean {
        if (!isCharging || currentSsid != homeWifiSsid || batteryPercent >= RELAY_MAX_BATTERY) {
            chargingSinceMs = 0
            return false
        }
        if (chargingSinceMs == 0L) chargingSinceMs = nowMs
        return (nowMs - chargingSinceMs) >= CHARGING_DEBOUNCE_MS
    }

    /**
     * 자동 판정 1회분. 수동 오버라이드가 있으면 그것을 따르고,
     * 없으면 shouldEnterRelayMode() 결과대로 진입/해제한다.
     * true를 반환하면 모드가 바뀌었다는 뜻이다.
     */
    fun evaluateAutoSwitch(isCharging: Boolean, currentSsid: String?, batteryPercent: Int, nowMs: Long): Boolean {
        val wantRelay = manualOverride ?: shouldEnterRelayMode(
            isCharging, currentSsid, batteryPercent, nowMs
        )
        // 해제 조건은 디바운스 없이 즉시 적용한다: shouldEnterRelayMode()가
        // 충전 분리/집 WiFi 끊김 시 false를 즉시 반환하므로, 아래 분기로 충분하다.
        if (wantRelay == isRelayMode) return false
        if (wantRelay) enterRelayMode() else exitRelayMode()
        return true
    }

    fun enterRelayMode() {
        isRelayMode = true
        // WiFi ON, Tailscale은 Android Tailscale 앱이 담당 (백그라운드 유지)
        // BLE 덱은 유지 (덱 + 홈 네트워크 WoL 릴레이 동시 동작)
        // UI에 "홈 네트워크 WoL 릴레이 모드 ON, 노트북 대기 중" 표시
        Log.i(TAG, "Relay mode ON - waiting for WoL request")
        onRelayModeChanged?.invoke(true)
    }

    fun exitRelayMode() {
        isRelayMode = false
        // WiFi OFF (저전력 덱 모드로 복귀), BLE만 유지
        Log.i(TAG, "Relay mode OFF - back to deck-only mode")
        onRelayModeChanged?.invoke(false)
    }

    /** 수동 토글 버튼에서 호출. 자동 전환을 무시하고 켜고 끈다. */
    fun setManualRelayMode(enabled: Boolean) {
        manualOverride = enabled
        if (enabled) enterRelayMode() else exitRelayMode()
    }

    /** 수동 오버라이드를 지우고 자동 판정으로 돌아간다. */
    fun clearManualOverride() {
        manualOverride = null
        chargingSinceMs = 0
    }

    fun sendWakePacket(onResult: (Boolean) -> Unit) {
        Thread {
            try {
                val macBytes = parseMac(targetMac)
                val packet = ByteArray(102)
                for (i in 0 until 6) packet[i] = 0xFF.toByte()
                for (i in 0 until 16) {
                    System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6)
                }
                // 3회 재시도, 5초 간격
                repeat(WOL_RETRY) { attempt ->
                    val socket = DatagramSocket()
                    try {
                        socket.broadcast = true
                        val addr = InetAddress.getByName(WOL_BROADCAST)
                        val dp = DatagramPacket(packet, packet.size, addr, WOL_PORT)
                        socket.send(dp)
                        Log.i(TAG, "WoL sent ${attempt + 1}/$WOL_RETRY -> $targetMac")
                    } finally {
                        socket.close()
                    }
                    if (attempt < WOL_RETRY - 1) Thread.sleep(WOL_RETRY_INTERVAL_MS)
                }
                lastWakeTimeMs = System.currentTimeMillis()
                onResult(true)
            } catch (e: Exception) {
                Log.e(TAG, "sendWakePacket failed", e)
                onResult(false)
            }
        }.start()
    }

    private fun parseMac(mac: String): ByteArray {
        val parts = mac.split(":", "-")
        require(parts.size == 6) { "MAC must have 6 octets: $mac" }
        return ByteArray(6) { parts[it].toInt(16).toByte() }
    }

    /**
     * ping으로 노트북 살아있는지 확인 (홈 네트워크 WoL 릴레이 모드에서만).
     * ON / OFF 중 하나로 반환, 덱 UI에 표시.
     * 한계: ping이 안 되면 OFF와 절전(S3)을 구분할 수 없다. "OFF"는
     * "ping에 응답하지 않음"이라는 뜻으로 읽어야 한다.
     */
    fun getLaptopStatus(): String {
        return try {
            val addr = InetAddress.getByName(tailscaleIp)
            if (addr.isReachable(2000)) "ON" else "OFF"
        } catch (e: Exception) {
            Log.w(TAG, "getLaptopStatus failed for $tailscaleIp", e)
            "UNKNOWN"
        }
    }

    fun getBatteryPercent(): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }
}
