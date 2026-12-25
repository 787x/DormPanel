#!/usr/bin/env bash
set -euo pipefail
# Set physical dimensions before boot. Android 9 clamps wm overrides to twice the physical size.
config="${ANDROID_AVD_HOME:-$HOME/.android/avd}/test.avd/config.ini"
sed -i -E '/^(hw.lcd.(width|height|density)|skin.(name|path)|hw.keyboard) *=/d' "$config"
cat >> "$config" <<'EOF'
hw.lcd.width=800
hw.lcd.height=1280
hw.lcd.density=160
skin.name=800x1280
skin.path=_no_skin
hw.keyboard=yes
EOF
