#!/bin/sh
# Renders make-hero.py's SVG to hero.jpg with headless Chrome. Run from this folder.
set -e
python3 make-hero.py > hero.svg
google-chrome --headless=new --disable-gpu --hide-scrollbars --window-size=2400,1350 \
  --default-background-color=00000000 --screenshot="$PWD/hero.png" "file://$PWD/hero.svg" 2>/dev/null
magick hero.png -strip -quality 82 hero.jpg
rm hero.png hero.svg
