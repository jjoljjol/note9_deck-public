#!/bin/bash
# 영역 스크린샷: slurp로 영역 선택 -> grim
mkdir -p ~/Pictures/Note9Deck
GEOM=$(slurp)
[ -z "$GEOM" ] && exit 0
FILE=~/Pictures/Note9Deck/area-$(date +%Y%m%d-%H%M%S).png
grim -g "$GEOM" "$FILE"
notify-send "Note9 Deck" "영역 스크린샷 저장: $FILE"
