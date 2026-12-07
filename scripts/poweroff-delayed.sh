#!/bin/bash
# 오작동 방지: 3초 유예 후 종료. 3초 안에 다시 누르면 취소 (간단 버전: notify 후 3초 대기)
notify-send "Note9 Deck" "3초 후 종료합니다. 취소하려면 터미널에서 pkill -f poweroff-delayed.sh"
sleep 3
systemctl poweroff
