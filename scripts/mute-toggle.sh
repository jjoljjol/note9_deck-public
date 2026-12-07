#!/bin/bash
wpctl set-mute @DEFAULT_AUDIO_SINK@ toggle
STATE=$(wpctl get-volume @DEFAULT_AUDIO_SINK@)
notify-send "Note9 Deck" "오디오: $STATE"
# TODO Phase2: GATT로 뮤트 상태를 폰에 피드백
