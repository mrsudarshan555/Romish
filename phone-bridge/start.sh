#!/data/data/com.termux/files/usr/bin/bash
# Starts the Roamies brain for the phone app. Run it in Termux, then open the Roamies app.
cd "$(dirname "$0")"
command -v node >/dev/null || { echo "Install Node first:  pkg install nodejs"; exit 1; }
[ -d sidecar/node_modules ] || { echo "First run: installing the brain's packages (a few minutes)..."; (cd sidecar && npm ci --omit=dev --ignore-scripts) || exit 1; }
termux-wake-lock 2>/dev/null
exec node bridge.mjs
