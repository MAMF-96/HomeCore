"""Simulated LAN: Zigbee2MQTT bridge, HA-discovery plug, Tasmota (MQTT), Shelly Gen2, Tasmota HTTP, ESPHome web_server."""
import json, threading, time, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
import paho.mqtt.client as mqtt

BROKER = ("127.0.0.1", 1883)
c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="fake-lan")

z2m = {"Kitchen Bulb": {"state": "OFF", "brightness": 254, "color_temp": 250},
       "Hall Sensor": {"temperature": 22.5, "humidity": 41, "battery": 87}}
plug = {"on": False}
tas = {"POWER": "OFF"}

def pub(t, p, retain=False):
    c.publish(t, p if isinstance(p, str) else json.dumps(p), retain=retain)

def on_connect(cl, u, f, rc, props=None):
    cl.subscribe([("zigbee2mqtt/+/set", 0), ("zigbee2mqtt/+/get", 0), ("esp/plug/set", 0), ("cmnd/tasmota_A1/#", 0)])
    pub("zigbee2mqtt/bridge/devices", [
        {"type": "Coordinator", "friendly_name": "Coordinator", "ieee_address": "0x0"},
        {"type": "Router", "friendly_name": "Kitchen Bulb", "ieee_address": "0xbulb",
         "definition": {"model": "LED1545G12", "exposes": [{"type": "light", "features": [
             {"type": "binary", "property": "state"}, {"type": "numeric", "property": "brightness", "value_max": 254},
             {"type": "numeric", "property": "color_temp"}]}]}},
        {"type": "EndDevice", "friendly_name": "Hall Sensor", "ieee_address": "0xsens",
         "definition": {"model": "WSDCGQ11LM", "exposes": [
             {"type": "numeric", "property": "temperature"}, {"type": "numeric", "property": "humidity"},
             {"type": "numeric", "property": "battery"}]}},
    ], retain=True)
    pub("zigbee2mqtt/Hall Sensor", z2m["Hall Sensor"], retain=True)
    pub("homeassistant/switch/esp_plug/relay/config", {
        "~": "esp/plug", "name": "Relay", "uniq_id": "espplug_relay", "stat_t": "~/state", "cmd_t": "~/set",
        "avty_t": "~/status", "dev": {"ids": ["espplug"], "name": "Desk Plug"}}, retain=True)
    pub("homeassistant/sensor/esp_plug/power/config", {
        "~": "esp/plug", "name": "Power", "uniq_id": "espplug_power", "stat_t": "~/power", "dev_cla": "power",
        "unit_of_meas": "W", "dev": {"ids": ["espplug"], "name": "Desk Plug"}}, retain=True)
    pub("esp/plug/status", "online", retain=True)
    pub("esp/plug/state", "OFF", retain=True)
    pub("tasmota/discovery/A1B2C3/config", {"ip": "10.0.0.9", "dn": "Tasmota", "fn": ["Fan Socket", None], "t": "tasmota_A1",
        "ft": "%prefix%/%topic%/", "rl": [1, 0, 0], "lt_st": 0, "mac": "A1B2C3"}, retain=True)
    pub("tele/tasmota_A1/LWT", "Online", retain=True)
    print("mqtt sim ready", flush=True)

def on_message(cl, u, m):
    t, p = m.topic, m.payload.decode()
    print("MQTT <-", t, p, flush=True)
    if t.startswith("zigbee2mqtt/") and t.endswith("/set"):
        name = t.split("/")[1]
        z2m[name].update(json.loads(p)); pub(f"zigbee2mqtt/{name}", z2m[name])
    elif t.startswith("zigbee2mqtt/") and t.endswith("/get"):
        name = t.split("/")[1]; pub(f"zigbee2mqtt/{name}", z2m[name])
    elif t == "esp/plug/set":
        plug["on"] = p == "ON"; pub("esp/plug/state", p); pub("esp/plug/power", "61.5" if plug["on"] else "0")
    elif t == "cmnd/tasmota_A1/POWER":
        if p: tas["POWER"] = p.upper()
        pub("stat/tasmota_A1/RESULT", {"POWER": tas["POWER"]})
    elif t == "cmnd/tasmota_A1/STATE":
        pub("tele/tasmota_A1/STATE", {"POWER": tas["POWER"]})

c.on_connect = on_connect; c.on_message = on_message
c.connect(*BROKER); c.loop_start()

# ---- Shelly Plus 1PM (Gen2) on :8081
shelly = {"output": False}
class Shelly(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def j(self, o):
        b = json.dumps(o).encode(); self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == "/shelly": return self.j({"id": "shellyplus1pm-a8032ab", "gen": 2, "app": "Plus1PM", "name": "Garage Door"})
        if u.path == "/rpc/Shelly.GetConfig": return self.j({"switch:0": {"name": "Garage Light"}})
        if u.path == "/rpc/Shelly.GetStatus": return self.j({"switch:0": {"output": shelly["output"], "apower": 12.0 if shelly["output"] else 0},
                                                             "temperature:0": {"tC": 31.2}})
        if u.path == "/rpc/Switch.Set":
            print("SHELLY <-", u.query, flush=True); shelly["output"] = q["on"][0] == "true"; return self.j({"was_on": not shelly["output"]})
        self.send_response(404); self.end_headers()

# ---- Tasmota dimmer on :8082
tdim = {"POWER": "OFF", "Dimmer": 40}
class Tasmota(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path != "/cm": self.send_response(404); self.end_headers(); return
        cmd = q.get("cmnd", [""])[0]; print("TASMOTA <-", cmd, flush=True)
        for part in cmd.replace("Backlog ", "").split(";"):
            part = part.strip()
            if part.upper().startswith("POWER") and " " in part: tdim["POWER"] = part.split(" ")[1].upper()
            if part.startswith("Dimmer "): tdim["Dimmer"] = int(part.split(" ")[1]); tdim["POWER"] = "ON"
        o = {"Status": {"DeviceName": "Tasmota", "FriendlyName": ["Porch Dimmer"]}, "StatusSTS": dict(tdim), "StatusSNS": {}} if cmd.startswith("Status") else dict(tdim)
        b = json.dumps(o).encode(); self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)

# ---- ESPHome web_server v2 on :8083
esp = {"light": {"state": "OFF", "brightness": 128}}
listeners = []
def esp_state():
    return {"id": "light-bedside_lamp", "state": esp["light"]["state"], "brightness": esp["light"]["brightness"]}
class EspHome(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path == "/":
            b = b"<html><head><title>bedroom-node</title></head><body><esp-app></esp-app><script src='https://oi.esphome.io/v2/www.js'></script></body></html>"
            self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b); return
        if self.path == "/events":
            self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.send_header("Cache-Control", "no-cache"); self.end_headers()
            def send(ev, data):
                self.wfile.write(f"event: {ev}\ndata: {json.dumps(data)}\n\n".encode()); self.wfile.flush()
            send("ping", {"title": "Bedroom Node"})
            send("state", esp_state())
            send("state", {"id": "sensor-bedroom_temperature", "value": 23.4, "state": "23.4 °C"})
            send("state", {"id": "sensor-bedroom_humidity", "value": 48, "state": "48 %"})
            listeners.append(send)
            try:
                while True: time.sleep(10); send("ping", {})
            except Exception: listeners.remove(send)
            return
        self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers()
    def do_POST(self):
        u = urlparse(self.path); q = parse_qs(u.query); print("ESPHOME <-", self.path, flush=True)
        parts = u.path.strip("/").split("/")
        if parts[0] == "light":
            esp["light"]["state"] = "ON" if parts[2] == "turn_on" else "OFF"
            if "brightness" in q: esp["light"]["brightness"] = int(q["brightness"][0])
            for l in list(listeners):
                try: l("state", esp_state())
                except Exception: pass
        self.send_response(200); self.send_header("Content-Length", "0"); self.end_headers()

for port, h in ((8081, Shelly), (8082, Tasmota), (8083, EspHome)):
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", port), h).serve_forever, daemon=True).start()
print("http sims ready", flush=True)
while True: time.sleep(3600)
