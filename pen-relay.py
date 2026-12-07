#!/usr/bin/env python3
"""
pen-relay.py — Note9 스타일러스를 안정적인 가상 태블릿으로 중계한다.
(NOTE9 DECK, owner-only: 본인 소유 노트9 1대 + 본인 소유 노트북 1대)

문제: 블루투스 HID 스타일러스는 연결될 때마다 /dev/input/event* 번호가 바뀌고
Hyprland/libinput이 새 노드를 못 잡아서 태블릿으로 안 뜬다 (Tablets 비어 있음).
그래서 이 데몬이 스타일러스(이름으로 찾음, 번호 바뀜에 강함)를 읽어
/dev/uinput 가상 태블릿("Note9 Pen Relay")으로 그대로 넘긴다.
가상 장치는 번호가 안 바뀌므로 libinput이 태블릿으로 잡아 Krita까지 간다.

중계하는 것: EV_ABS(X/Y/PRESSURE/TILT_X/TILT_Y) + EV_KEY(TOOL_PEN/TOUCH/STYLUS)
+ EV_SYN. 좌표 범위는 원본 그대로 (X/Y 0..32767, 압력 0..4095, 틸트 -127..127).
레터박싱(16:9)은 이미 앱(BleHidManager.mapPenXY)에서 적용돼서 들어온다.

사용법: python3 pen-relay.py  (systemd user service note9-deck-pen-relay.service 로 상주)
로그: ~/note9-deck/pen-relay.log
"""

import fcntl
import os
import re
import struct
import sys
import time

STYLUS_NAME = "Galaxy Note9 Stylus"
VIRTUAL_NAME = "Note9 Pen Relay"
LOG_PATH = os.path.expanduser("~/note9-deck/pen-relay.log")

# --- uinput ioctl ---
# (값은 커널 헤더에서 확인: uinput_setup=92, uinput_abs_setup=28)
UI_SET_EVBIT = 0x40045564
UI_SET_KEYBIT = 0x40045565
UI_SET_ABSBIT = 0x40045567
UI_DEV_CREATE = 0x5501
UI_DEV_DESTROY = 0x5502
UI_DEV_SETUP = 0x405C5503  # _IOW('U', 3, struct uinput_setup 92B)
UI_ABS_SETUP = 0x401C5504  # _IOW('U', 4, struct uinput_abs_setup 28B)

# 해상도(resolution): libinput이 해상도 0인 태블릿은
# "missing tablet capabilities: resolution"으로 무시한다 (2026-12-05 확인).
# 노트9 화면 물리 크기 71mm x 146mm 기준: X 32767/71 = 461, Y 32767/146 = 224.
RES_X = 461
RES_Y = 224

EV_SYN, EV_KEY, EV_ABS = 0, 1, 3
ABS_X, ABS_Y, ABS_PRESSURE, ABS_TILT_X, ABS_TILT_Y = 0, 1, 24, 26, 27
BTN_TOOL_PEN, BTN_TOUCH, BTN_STYLUS = 320, 330, 331

# input_event: tv_sec i64, tv_usec i64, type u16, code u16, value s32 = 24 bytes
EVENT_FMT = "qqHHi"
EVENT_SIZE = struct.calcsize(EVENT_FMT)


def log(msg):
    line = time.strftime("%Y-%m-%d %H:%M:%S") + " " + msg
    print(line, flush=True)
    try:
        with open(LOG_PATH, "a") as f:
            f.write(line + "\n")
    except OSError:
        pass


def find_stylus_node():
    """이름으로 스타일러스 event 노드 찾기 (번호 바뀜에 강함)."""
    try:
        with open("/proc/bus/input/devices") as f:
            name = None
            for line in f:
                if line.startswith("N: Name="):
                    name = line.split("=", 1)[1].strip().strip('"')
                elif line.startswith("H: Handlers=") and name == STYLUS_NAME:
                    m = re.search(r"event\d+", line)
                    if m:
                        return "/dev/input/" + m.group(0)
    except OSError:
        pass
    return None


def create_virtual_tablet():
    """uinput 가상 태블릿 생성. 성공 시 fd 반환, 실패 시 None."""
    try:
        fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
    except OSError as e:
        log(f"uinput open failed: {e}")
        return None
    try:
        for ev in (EV_SYN, EV_KEY, EV_ABS):
            fcntl.ioctl(fd, UI_SET_EVBIT, ev)
        for key in (BTN_TOOL_PEN, BTN_TOUCH, BTN_STYLUS):
            fcntl.ioctl(fd, UI_SET_KEYBIT, key)
        for abs_code in (ABS_X, ABS_Y, ABS_PRESSURE, ABS_TILT_X, ABS_TILT_Y):
            fcntl.ioctl(fd, UI_SET_ABSBIT, abs_code)
        # UI_DEV_SETUP: struct uinput_setup 92B (id 8 + name 80 + ff 4).
        # 해상도는 UI_ABS_SETUP(struct uinput_abs_setup 28B: code u16 + pad 2
        # + input_absinfo 24B)으로 축마다 설정한다. 구 uinput_user_dev에는
        # 해상도 필드가 없다.
        setup = struct.pack(
            "HHHH80sI",
            0x06, 0x1234, 0x5678, 1,  # BUS_VIRTUAL, vendor, product, version
            VIRTUAL_NAME.encode()[:79],
            0,  # ff_effects_max
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        for code, (value, minimum, maximum, fuzz, flat, resolution) in {
            ABS_X: (0, 0, 32767, 0, 0, RES_X),
            ABS_Y: (0, 0, 32767, 0, 0, RES_Y),
            ABS_PRESSURE: (0, 0, 4095, 0, 0, 0),
            ABS_TILT_X: (0, -127, 127, 0, 0, 0),
            ABS_TILT_Y: (0, -127, 127, 0, 0, 0),
        }.items():
            abs_setup = struct.pack(
                "Hxx6i", code, value, minimum, maximum, fuzz, flat, resolution
            )
            fcntl.ioctl(fd, UI_ABS_SETUP, abs_setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)
        return fd
    except OSError as e:
        log(f"uinput setup failed: {e}")
        try:
            os.close(fd)
        except OSError:
            pass
        return None


def main():
    log("pen-relay starting")
    uinput_fd = create_virtual_tablet()
    if uinput_fd is None:
        log("FATAL: cannot create virtual tablet")
        return 1
    log(f"virtual tablet '{VIRTUAL_NAME}' created")

    while True:
        node = find_stylus_node()
        if node is None:
            time.sleep(3)
            continue
        log(f"stylus found: {node}")
        try:
            src = open(node, "rb")
        except OSError as e:
            log(f"cannot open {node}: {e}")
            time.sleep(3)
            continue
        try:
            while True:
                data = src.read(EVENT_SIZE)
                if len(data) < EVENT_SIZE:
                    raise OSError("stylus device gone (short read)")
                _sec, _usec, ev_type, code, value = struct.unpack(EVENT_FMT, data)
                if ev_type not in (EV_KEY, EV_ABS, EV_SYN):
                    continue
                # Krita/Qt6 Wayland 크래시 회피 (2026-12-05): Qt가 태블릿
                # "leave proximity"(TOOL_PEN=0)를 처리하다
                # QPointingDevicePrivate::pointById에서 SEGV로 죽는다
                # (QGuiApplicationPrivate::processTabletLeaveProximityEvent).
                # 그래서 TOOL_PEN=0은 중계하지 않고 가상 태블릿을 계속 근접
                # 상태(TOOL_PEN=1)로 유지한다. 스트로크 종료는 TOUCH=0으로
                # 판단하므로 그리기에는 영향이 없고, 커서는 마지막 위치에 남는다.
                if ev_type == EV_KEY and code == BTN_TOOL_PEN and value == 0:
                    continue
                out = struct.pack(EVENT_FMT, 0, 0, ev_type, code, value)
                try:
                    os.write(uinput_fd, out)
                except OSError as e:
                    log(f"uinput write failed: {e}")
                    raise
        except OSError as e:
            log(f"stylus read error ({node}): {e} — re-discovering in 3s")
            try:
                src.close()
            except OSError:
                pass
            time.sleep(3)
        except KeyboardInterrupt:
            break

    try:
        fcntl.ioctl(uinput_fd, UI_DEV_DESTROY)
    except OSError:
        pass
    os.close(uinput_fd)
    return 0


if __name__ == "__main__":
    sys.exit(main())
