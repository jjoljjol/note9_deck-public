#!/bin/bash
# 전체 스크린샷
mkdir -p ~/Pictures/Note9Deck
FILE=~/Pictures/Note9Deck/full-$(date +%Y%m%d-%H%M%S).png
grim "$FILE"
notify-send "Note9 Deck" "전체 스크린샷 저장: $FILE"
