#!/usr/bin/env bash
# Starts Mosquitto + simulated Zigbee2MQTT / Tasmota / Shelly / ESPHome devices, then runs the Local Hub live test.
# Needs: mosquitto, python3 with paho-mqtt (pip install paho-mqtt).
set -euo pipefail
cd "$(dirname "$0")"
mosquitto -p 1883 -d
python3 fake_lan.py > sim.log 2>&1 &
SIM=$!
trap 'kill $SIM; pkill -x mosquitto || true' EXIT
sleep 2
cd ../..
LOCAL_HUB_LIVE=1 ./gradlew :composeApp:desktopTest --tests '*LocalHubLiveTest*' --rerun -i | grep -E "✓|✗|BUILD"
