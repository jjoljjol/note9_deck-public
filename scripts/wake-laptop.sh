#!/bin/bash
# Termux에서 테스트용 WoL 전송기 (Phase 3 테스트용 — Phase 1에서는 실행하지 않음)
# 사용법: ./wake-laptop.sh AA:BB:CC:DD:EE:FF
# 노트9 홈 네트워크 WoL 릴레이 모드에서 이 스크립트와 동일한 로직이 RelayManager.kt에서 동작한다
# TODO: 실제 노트북 유선 LAN MAC으로 교체 (기본값 AA:BB:CC:DD:EE:FF는 플레이스홀더)
MAC=${1:-AA:BB:CC:DD:EE:FF}
python3 -c "
import socket, sys
mac = sys.argv[1].replace(':', '').replace('-', '')
packet = bytes.fromhex('FF'*6 + mac*16)
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
for i in range(3):
    s.sendto(packet, ('255.255.255.255', 9))
    print(f'WoL 전송 {i+1}/3 -> {sys.argv[1]}')
    import time; time.sleep(5)
s.close()
" "$MAC"
