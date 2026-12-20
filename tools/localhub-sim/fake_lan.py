"""Simulated LAN: Zigbee2MQTT bridge, HA-discovery plug, Tasmota (MQTT), Shelly Gen2, Tasmota HTTP, ESPHome web_server,
and an ONVIF / MJPEG / snapshot IP camera on :8084 (user admin / password cam123 for ONVIF WS-Security),
a V720 camera on :6123, and LawMate PV cameras: Novatek on :8085 (events on TCP :3333) and HiSilicon on :8086.
Native integrations (plain HTTP, the apps are pointed here with options.scheme=http): a Philips Hue bridge on :8087
(link-button pairing, CLIP v2 resources, PUT, SSE /eventstream/clip/v2; GET /sim/press-link, /sim/button, /sim/state),
a Sonos player on :8088 (device description + AVTransport / RenderingControl / ZoneGroupTopology SOAP; GET /sim/state),
and Open-Meteo + an iCal feed on :8089 (/v1/forecast, /feed.ics)."""
import json, threading, time, sys, io, base64, hashlib, re, datetime, os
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


# ---- IP camera on :8084: /snapshot.jpg, /video (MJPEG), /onvif/device_service (ONVIF SOAP, WS-Security digest-checked),
# /digest/snapshot.jpg + /digest/video (HTTP Digest auth), /redirect/snapshot.jpg (302)
CAM_USER, CAM_PASS = "admin", "cam123"
# 8x8 grey baseline JPEG fallback when Pillow is missing.
TINY_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////"
    "2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAAIAAgDASIAAhEBAxEB/8QAFQAB"
    "AQAAAAAAAAAAAAAAAAAAAAP/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFAEBAAAAAAAAAAAAAAAAAAAAAP/EABQRAQAAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/AKAA/9k=")
try:
    from PIL import Image, ImageDraw
    def jpeg(n):
        img = Image.new("RGB", (320, 180), (20 + (n * 7) % 200, 40, 90))
        d = ImageDraw.Draw(img); d.rectangle([10 + (n * 9) % 260, 60, 60 + (n * 9) % 260, 120], fill=(255, 200, 40))
        d.text((10, 10), "HomeCore cam #%d %s" % (n, time.strftime("%H:%M:%S")), fill=(255, 255, 255))
        b = io.BytesIO(); img.save(b, "JPEG", quality=70); return b.getvalue()
except Exception:
    def jpeg(n): return TINY_JPEG

ONVIF_NS = 'xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tds="http://www.onvif.org/ver10/device/wsdl" xmlns:trt="http://www.onvif.org/ver10/media/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema"'
def soap(body): return ('<?xml version="1.0" encoding="UTF-8"?><s:Envelope %s><s:Body>%s</s:Body></s:Envelope>' % (ONVIF_NS, body)).encode()
def fault(reason): return soap('<s:Fault><s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>ter:NotAuthorized</s:Value></s:Subcode></s:Code><s:Reason><s:Text xml:lang="en">%s</s:Text></s:Reason></s:Fault>' % reason)

def digest_ok(body):
    def tag(name):
        m = re.search(r"<(?:\w+:)?%s[^>]*>([^<]*)</(?:\w+:)?%s>" % (name, name), body); return m.group(1) if m else None
    user, pw, nonce, created = tag("Username"), tag("Password"), tag("Nonce"), tag("Created")
    if None in (user, pw, nonce, created): return False
    expect = base64.b64encode(hashlib.sha1(base64.b64decode(nonce) + created.encode() + CAM_PASS.encode()).digest()).decode()
    return user == CAM_USER and pw == expect

DIGEST_REALM = "homecore-cam"
DIGEST_NONCES = set()

def md5(t): return hashlib.md5(t.encode()).hexdigest()

def digest_header_ok(header, method):
    """RFC 2617 check (MD5, qop=auth) of an `Authorization: Digest ...` header against admin/cam123."""
    if not header or not header.lower().startswith("digest "): return False
    p = {k.lower(): (q if q else v) for k, q, v in re.findall(r'(\w+)=(?:"([^"]*)"|([^\s,]*))', header[7:])}
    if p.get("username") != CAM_USER or p.get("realm") != DIGEST_REALM or p.get("nonce") not in DIGEST_NONCES or p.get("qop") != "auth": return False
    ha1 = md5("%s:%s:%s" % (CAM_USER, DIGEST_REALM, CAM_PASS)); ha2 = md5("%s:%s" % (method, p.get("uri", "")))
    return p.get("response") == md5("%s:%s:%s:%s:auth:%s" % (ha1, p["nonce"], p.get("nc"), p.get("cnonce"), ha2))

class Camera(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def digest_gate(self):
        """True when the request carries valid Digest credentials; otherwise answers 401 + challenge (Basic is rejected)."""
        if digest_header_ok(self.headers.get("Authorization"), "GET"): return True
        nonce = os.urandom(12).hex(); DIGEST_NONCES.add(nonce)
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Digest realm="%s", qop="auth", nonce="%s", opaque="homecore", algorithm=MD5' % (DIGEST_REALM, nonce))
        self.send_header("Content-Length", "0"); self.end_headers()
        return False
    def send(self, code, ctype, b):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        if self.path == "/redirect/snapshot.jpg":
            self.send_response(302); self.send_header("Location", "/snapshot.jpg"); self.send_header("Content-Length", "0"); self.end_headers(); return
        if self.path.startswith("/digest/") and not self.digest_gate(): return
        if self.path in ("/snapshot.jpg", "/digest/snapshot.jpg"): return self.send(200, "image/jpeg", jpeg(int(time.time())))
        if self.path in ("/video", "/digest/video"):
            self.send_response(200); self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame"); self.end_headers()
            n = 0
            try:
                while True:
                    f = jpeg(n); n += 1
                    self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(f) + f + b"\r\n"); self.wfile.flush()
                    time.sleep(0.2)
            except Exception: return
        self.send(404, "text/plain", b"not found")
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode("utf-8", "replace")
        if self.path != "/onvif/device_service": return self.send(404, "text/plain", b"")
        op = re.search(r"<(?:\w+:)?(Get\w+)[\s/>]", body.split("Body", 1)[-1])
        op = op.group(1) if op else "?"
        print("CAMERA ONVIF <-", op, flush=True)
        x = "application/soap+xml; charset=utf-8"
        if op == "GetSystemDateAndTime":
            t = datetime.datetime.now(datetime.timezone.utc)
            return self.send(200, x, soap("<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime><tt:DateTimeType>NTP</tt:DateTimeType><tt:UTCDateTime>"
                "<tt:Time><tt:Hour>%d</tt:Hour><tt:Minute>%d</tt:Minute><tt:Second>%d</tt:Second></tt:Time><tt:Date><tt:Year>%d</tt:Year><tt:Month>%d</tt:Month><tt:Day>%d</tt:Day></tt:Date>"
                "</tt:UTCDateTime></tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>" % (t.hour, t.minute, t.second, t.year, t.month, t.day)))
        if not digest_ok(body): return self.send(400, x, fault("Sender not Authorized"))
        if op == "GetCapabilities":
            return self.send(200, x, soap("<tds:GetCapabilitiesResponse><tds:Capabilities><tt:Media><tt:XAddr>http://127.0.0.1:8084/onvif/device_service</tt:XAddr></tt:Media></tds:Capabilities></tds:GetCapabilitiesResponse>"))
        if op == "GetProfiles":
            return self.send(200, x, soap('<trt:GetProfilesResponse><trt:Profiles token="main" fixed="true"><tt:Name>MainStream</tt:Name>'
                '<tt:VideoEncoderConfiguration token="v0"><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>1920</tt:Width><tt:Height>1080</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration>'
                '<tt:AudioEncoderConfiguration token="a0"><tt:Encoding>G711</tt:Encoding></tt:AudioEncoderConfiguration></trt:Profiles>'
                '<trt:Profiles token="sub"><tt:Name>SubStream</tt:Name><tt:VideoEncoderConfiguration token="v1"><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>640</tt:Width><tt:Height>360</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration></trt:Profiles>'
                '</trt:GetProfilesResponse>'))
        if op == "GetStreamUri":
            return self.send(200, x, soap("<trt:GetStreamUriResponse><trt:MediaUri><tt:Uri>rtsp://127.0.0.1:8554/live?profile=main&amp;x=1</tt:Uri></trt:MediaUri></trt:GetStreamUriResponse>"))
        if op == "GetSnapshotUri":
            return self.send(200, x, soap("<trt:GetSnapshotUriResponse><trt:MediaUri><tt:Uri>http://127.0.0.1:8084/snapshot.jpg</tt:Uri></trt:MediaUri></trt:GetSnapshotUriResponse>"))
        self.send(400, x, fault("Unsupported " + op))

for port, h in ((8081, Shelly), (8082, Tasmota), (8083, EspHome), (8084, Camera)):
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", port), h).serve_forever, daemon=True).start()
# ---- ONVIF WS-Discovery responder (multicast 239.255.255.250:3702) advertising the camera above
import socket, struct
def ws_discovery():
    try:
        sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        sk.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sk.bind(("", 3702))
        for iface in ("127.0.0.1", "0.0.0.0"):
            try: sk.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, struct.pack("4s4s", socket.inet_aton("239.255.255.250"), socket.inet_aton(iface)))
            except OSError: pass
    except OSError as e:
        print("ws-discovery disabled:", e, flush=True); return
    while True:
        data, addr = sk.recvfrom(65535)
        if b"Probe" not in data or b"ProbeMatches" in data: continue
        rel = re.search(rb"MessageID>([^<]+)<", data); rel = rel.group(1).decode() if rel else ""
        print("WS-DISCOVERY <- probe from", addr, flush=True)
        reply = ('<?xml version="1.0" encoding="UTF-8"?><s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery">'
                 '<s:Header><a:RelatesTo>%s</a:RelatesTo><a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</a:Action></s:Header><s:Body><d:ProbeMatches><d:ProbeMatch>'
                 '<a:EndpointReference><a:Address>urn:uuid:homecore-fake-cam</a:Address></a:EndpointReference><d:Types>dn:NetworkVideoTransmitter</d:Types>'
                 '<d:Scopes>onvif://www.onvif.org/name/Sim%%20Camera onvif://www.onvif.org/hardware/FakeCam-1</d:Scopes>'
                 '<d:XAddrs>http://127.0.0.1:8084/onvif/device_service</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion></d:ProbeMatch></d:ProbeMatches></s:Body></s:Envelope>') % rel
        sk.sendto(reply.encode(), addr)
threading.Thread(target=ws_discovery, daemon=True).start()

# ---- Naxclow V720 / A9 camera in AP mode on 127.0.0.1:6123 (real camera: 192.168.169.1:6123), per intx82/a9-v720
# v720_ap.py + its live-tcp capture. 20-byte header <LHBB8sL (len, cmd, msgFlag, dealFlag, fwdId, pkgId) + payload.
# 114 -> devId JSON; 115 -> empty 115; 501 connect; 502/{code:4} base info; 502/{code:3} start, {code:0} stop live;
# 100 heartbeat echoed. Live = cmd 1 JPEG in 1004-byte chunks (msgFlag 0), last chunk + 00 <u32 LE size>; cmd 4 = 800 B A-law.
V720_HOST, V720_PORT = os.environ.get("V720_SIM_HOST", "127.0.0.1"), int(os.environ.get("V720_SIM_PORT", "6123"))
V720_ID = "22000C013F96"
V720_STATE = {"IrLed": 0, "mirrorFlip": 0, "sdCardReco": 1, "speedGrade": 1, "moveAlert": 0, "moveGrade": 2, "sdMoveMode": 1,
              "instLed": 1, "ledEI": 0, "motorStatus": 1}
# 502/{code:N, <field>} settings the camera stores and echoes back (docs/protocols/v720-features.md); reply = same code + field.
V720_SETTINGS = {201: "speedGrade", 203: "sdMoveMode", 205: "moveAlert", 206: "moveGrade", 210: "instLed", 220: "ledEI", 213: "pirAlert",
                 214: "lightGrade", 215: "pirGrade", 243: "irLighting", 256: "camInvertedDev", 244: "humanOsd", 248: "tracker", 222: "camId",
                 251: "setSpkVol"}
V720_TALK = {"frames": 0, "bytes": 0, "bad": 0, "last": ""}   # talk-back (cmd 4 from the app): header check + byte count
V720_SEEN = []                                                # every 502 content the app sent (last 200), for tests via code 9000

def v720_pkt(cmd, payload=b"", flag=0, fwd=b"\0" * 8, pkg_id=0, deal=0):
    return struct.pack("<LHBB8sL", len(payload), cmd, flag, deal, fwd, pkg_id) + payload

# ---- V720 SD card (AP mode), as in intx82 v720_ap.py + the vendor app in docs/live-tcp.pcapng: plain JSON requests
# 400 dates -> 401; 402 date -> 403 {fileSize: xml len} + cmd 8 XML catalogue (minBin bit m = minute m); 404 -> 405 size/name;
# 406 -> 407 then cmd 7 chunks (msgFlag 240, dealFlag 155, fwd = devId[:8], 4096 B); 408 -> 409. Replies carry fwd devId[:8].
V720_SD = {20260105: {16: [36, 37, 38]}, 20260104: {9: [0]}}

def v720_sd_avi(frames=60, fps=10):
    """Small deterministic MJPEG AVI (TINY_JPEG frames) served for every SD file."""
    def ck(fcc, data):
        return fcc + struct.pack("<L", len(data)) + data + (b"\0" if len(data) % 2 else b"")
    def lst(kind, data):
        return b"LIST" + struct.pack("<L", len(data) + 4) + kind + data
    f = TINY_JPEG
    avih = struct.pack("<14L", 1000000 // fps, len(f) * fps, 0, 0x10, frames, 0, 1, len(f), 8, 8, 0, 0, 0, 0)
    strh = b"vidsMJPG" + struct.pack("<LHHLLLLLLLLhhhh", 0, 0, 0, 0, 1, fps, 0, frames, len(f), 0xFFFFFFFF, 0, 0, 0, 8, 8)
    strf = struct.pack("<LllHH4sLllLL", 40, 8, 8, 1, 24, b"MJPG", 8 * 8 * 3, 0, 0, 0, 0)
    hdrl = lst(b"hdrl", ck(b"avih", avih) + lst(b"strl", ck(b"strh", strh) + ck(b"strf", strf)))
    movi_chunks, idx, off = b"", b"", 4
    for _ in range(frames):
        c = ck(b"00dc", f)
        idx += b"00dc" + struct.pack("<LLL", 0x10, off, len(f)); off += len(c); movi_chunks += c
    body = hdrl + lst(b"movi", movi_chunks) + ck(b"idx1", idx)
    return b"RIFF" + struct.pack("<L", len(body) + 4) + b"AVI " + body
V720_SD_FILE = v720_sd_avi()

def v720_sd_xml(date):
    opts = "".join('\n        <option hours="%d" minBin="%d"/>' % (h, sum(1 << m for m in mins)) for h, mins in sorted(V720_SD.get(date, {}).items()))
    return ('<?xml version="1.0" encoding="utf-8"?>\n<video>\n    <catalogue date="%d" hNumb="%d">%s\n    </catalogue>\n</video>'
            % (date, len(V720_SD.get(date, {})), opts))

def v720_json(obj):
    return v720_pkt(0, json.dumps(obj).encode())

def alaw_encode(sample):
    # ITU-T G.711 linear (16-bit) -> A-law
    seg_end = (0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF, 0x3FFF, 0x7FFF)
    pcm = sample >> 3
    if pcm >= 0: mask = 0xD5
    else: mask = 0x55; pcm = -pcm - 1
    seg = 0
    while seg < 8 and pcm > (seg_end[seg] >> 3): seg += 1
    if seg >= 8: return 0x7F ^ mask
    aval = seg << 4
    aval |= (pcm >> 1) & 0x0F if seg < 2 else (pcm >> seg) & 0x0F
    return aval ^ mask

import math
V720_TONE = bytes(alaw_encode(int(8000 * math.sin(2 * math.pi * 440 * i / 8000))) for i in range(800))

def v720_client(sk, addr):
    import socket as _s
    sk.setsockopt(_s.IPPROTO_TCP, _s.TCP_NODELAY, 1)
    lock = threading.Lock()
    live = {"on": False, "video": True, "audio": True}
    alive = {"on": True}
    def send(b):
        with lock: sk.sendall(b)
    def streamer():
        n, pid = 0, 0
        while alive["on"]:
            if live["on"]:
                try:
                    if live["video"]:
                        frame = jpeg(n); n += 1
                        data = frame + b"\0" + struct.pack("<L", len(frame))
                        for i in range(0, len(data), 1004):
                            pid += 1; send(v720_pkt(1, data[i:i + 1004], pkg_id=pid))
                    if live["audio"]:
                        pid += 1; send(v720_pkt(4, V720_TONE, pkg_id=pid))
                    if n % 5 == 0: send(v720_pkt(10, struct.pack("<hhh", 120, -240, 16384)))  # G-sensor sample
                except OSError:
                    return
            time.sleep(0.1)
    threading.Thread(target=streamer, daemon=True).start()
    buf = b""
    try:
        while True:
            d = sk.recv(4096)
            if not d: break
            buf += d
            while len(buf) >= 20:
                ln, cmd, flag, deal, fwd, pid = struct.unpack("<LHBB8sL", buf[:20])
                if len(buf) < 20 + ln: break
                payload, buf = buf[20:20 + ln], buf[20 + ln:]
                if cmd == 114:
                    send(v720_pkt(114, json.dumps({"devId": V720_ID, "devName": "mini_camera", "devModel": "JX-E8", "battery": 88}).encode()))
                elif cmd == 115:
                    send(v720_pkt(115))
                elif cmd == 100:
                    send(v720_pkt(100, fwd=b"00000000"))
                elif cmd == 4:
                    # Talk-back from the app: exactly 640 A-law bytes, msgFlag 0, dealFlag 0, forwardId "00000000", pkgId 0.
                    ok = ln == 640 and flag == 0 and deal == 0 and fwd == b"00000000" and pid == 0
                    V720_TALK["frames"] += 1; V720_TALK["bytes"] += len(payload); V720_TALK["bad"] += 0 if ok else 1
                    V720_TALK["last"] = "len=%d flag=%d deal=%d fwd=%r pkg=%d" % (ln, flag, deal, fwd, pid)
                    if V720_TALK["frames"] % 25 == 1: print("V720 talk-back frames=%d bytes=%d bad=%d" % (V720_TALK["frames"], V720_TALK["bytes"], V720_TALK["bad"]), flush=True)
                elif cmd == 0:
                    j = json.loads(payload.decode())
                    print("V720 <-", j, flush=True)
                    fwd8 = V720_ID[:8].encode()
                    def sd_reply(obj): send(v720_pkt(0, json.dumps(obj).encode(), fwd=fwd8))
                    code0 = j.get("code")
                    if code0 == 9000:   # sim-only test hook (not a camera code): report what the sim received
                        send(v720_json({"code": 9001, "talk": dict(V720_TALK), "seen": V720_SEEN[-50:]}))
                    elif code0 == 501:
                        send(v720_json({"code": 501, "target": V720_ID, "status": 200}))
                    elif code0 == 400:
                        sd_reply({"code": 401, "status": 200, "dateNum": len(V720_SD), "devId": V720_ID, "forwardId": V720_ID, "dates": sorted(V720_SD)})
                    elif code0 == 402:
                        xml = v720_sd_xml(int(j.get("date", 0))).encode()
                        sd_reply({"code": 403, "status": 200, "date": j.get("date"), "fileSize": len(xml), "devId": V720_ID, "forwardId": V720_ID})
                        send(v720_pkt(8, xml, fwd=fwd8))
                    elif code0 in (404, 406):
                        d, h, m = int(j.get("date", 0)), int(j.get("hours", -1)), int(j.get("minute", -1))
                        exists = m in V720_SD.get(d, {}).get(h, [])
                        if code0 == 404:
                            sd_reply({"code": 405, "status": 200, "date": d, "hours": h, "minute": m, "devId": V720_ID, "forwardId": V720_ID,
                                      "fileSize": len(V720_SD_FILE) if exists else -1, "fileName": "%d%02d%02d" % (d, h, m)})
                        else:
                            sd_reply({"code": 407, "status": 200 if exists else 500})
                            if exists:
                                print("V720 SD download %d/%02d/%02d.avi (%d B)" % (d, h, m, len(V720_SD_FILE)), flush=True)
                                for k, i in enumerate(range(0, len(V720_SD_FILE), 4096)):
                                    send(v720_pkt(7, V720_SD_FILE[i:i + 4096], flag=240, deal=155, fwd=fwd8, pkg_id=k + 1))
                    elif code0 == 408:
                        sd_reply({"code": 409, "fileName": "", "devId": V720_ID, "forwardId": V720_ID})
                    elif code0 == 502:
                        ct = j.get("content", {}); code = ct.get("code")
                        V720_SEEN.append(ct); del V720_SEEN[:-200]
                        if code == 4:
                            send(v720_json({"code": 502, "target": V720_ID, "content": dict(code=4, devPower=88, wifiName="NAXCLOW",
                                sdDevStatus=1, version="202212011602", **V720_STATE)}))
                        elif code == 218:
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 218, "sdDevStatus": 1}}))
                        elif code == 209: V720_STATE["sdCardReco"] = int(ct.get("sdCardReco", 0))
                        elif code in (1, 2, 3): live.update(on=True, audio=code != 2, video=code != 1)
                        elif code == 0: live["on"] = False
                        elif code == 202: V720_STATE["IrLed"] = int(ct.get("IrLed", 0))
                        elif code == 216: V720_STATE["mirrorFlip"] = int(ct.get("mirrorFlip", 0))
                        elif code == 299: break
                        elif code in V720_SETTINGS:
                            f = V720_SETTINGS[code]; V720_STATE[f] = int(ct.get(f, 0))
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": code, f: V720_STATE[f]}}))
                        elif code == 212:    # PTZ: motorState 0 stop, 1 right, 2 left, 3 up, 4 down
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 212, "motorState": int(ct.get("motorState", 0))}}))
                        elif code == 211:    # Wi-Fi scan: one SSID[,rssi] per line, base64 (real format unverified)
                            import base64
                            lst = "HomeNet,-40\nCafe Free,-70\nGuest 5G,-85"
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 211, "scanWifiBase64": base64.b64encode(lst.encode()).decode()}}))
                        elif code == 223:
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 223, "devPower": 87}}))
                        elif code in (204, 207, 208, 221, 224, 245):
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": code, "status": 200}}))
    except (OSError, ValueError):
        pass
    finally:
        alive["on"] = False
        sk.close()

def v720_server():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((V720_HOST, V720_PORT)); srv.listen(8)
    except OSError as e:
        print("v720 sim disabled:", e, flush=True); return
    while True:
        cl, addr = srv.accept()
        threading.Thread(target=v720_client, args=(cl, addr), daemon=True).start()
threading.Thread(target=v720_server, daemon=True).start()

# ---- LawMate PV cameras (PV Cam Viewer). Novatek on :8085 (+ events TCP :3333), HiSilicon on :8086. Loopback only.
NVT_HOST = os.environ.get("PV_SIM_HOST", "127.0.0.1")
NVT_PORT, NVT_EVENT_PORT = int(os.environ.get("NVT_SIM_PORT", "8085")), int(os.environ.get("NVT_EVENT_PORT", "3333"))
HISI_PORT = int(os.environ.get("HISI_SIM_PORT", "8086"))

def fake_mov(seed, n=24000):
    """Small deterministic 'MOV' (ftyp header + pseudo-random payload) so downloads can be compared byte for byte."""
    head = b"\x00\x00\x00\x14ftypqt  \x00\x00\x02\x00qt  "
    body = bytes(((i * 31 + seed * 17) ^ (i >> 3)) & 0xFF for i in range(n))
    return head + body

nvt_lock = threading.Lock()
def nvt_seed():
    return {"recording": False, "rec_start": 0.0, "mode": 1, "settings": {2002: 0, 2006: 0, 2007: 0, 2008: 0, 2019: 0, 2020: 1, 3029: 0, 3031: 1, 3033: 1, 3034: 0},
           "date": None, "time": None, "battery": 1, "seq": 3,
           "files": {  # FPATH -> [bytes, time, attr]
               "A:\\CARDV\\MOVIE\\2025_0101_120000_001.MOV": [fake_mov(1), "2025/01/01 12:00:00", 32],
               "A:\\CARDV\\MOVIE\\2025_0101_121000_002.MOV": [fake_mov(2, 30000), "2025/01/01 12:10:00", 33],
               "A:\\CARDV\\PHOTO\\2025_0101_121500_003.JPG": [TINY_JPEG, "2025/01/01 12:15:00", 32],
           }}
nvt = nvt_seed()
nvt_listeners = []

def nvt_push(code):
    msg = ('<?xml version="1.0" encoding="UTF-8" ?>\n<Function>\n<Cmd>3020</Cmd>\n<Status>%d</Status>\n</Function>\n' % code).encode()
    for sk in list(nvt_listeners):
        try: sk.sendall(msg)
        except OSError:
            try: nvt_listeners.remove(sk)
            except ValueError: pass
    print("NVT event ->", code, "to", len(nvt_listeners), flush=True)

def nvt_new_file(folder, ext, data):
    nvt["seq"] += 1
    t = time.localtime()
    name = time.strftime("%Y_%m%d_%H%M%S", t) + "_%03d.%s" % (nvt["seq"], ext)
    nvt["files"]["A:\\CARDV\\%s\\%s" % (folder, name)] = [data, time.strftime("%Y/%m/%d %H:%M:%S", t), 32]

def nvt_set_recording(on, push=True):
    if on and not nvt["recording"]:
        nvt["recording"], nvt["rec_start"] = True, time.time()
        if push: nvt_push(1)
    elif not on and nvt["recording"]:
        nvt["recording"] = False
        nvt_new_file("MOVIE", "MOV", fake_mov(nvt["seq"] + 10, 20000))
        if push: nvt_push(2)

class NovatekCam(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, ctype, b):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def xml(self, cmd, status=0, value=None, string=None):
        x = '<?xml version="1.0" encoding="UTF-8" ?>\n<Function>\n<Cmd>%d</Cmd>\n<Status>%d</Status>\n' % (cmd, status)
        if value is not None: x += "<Value>%d</Value>\n" % value
        if string is not None: x += "<String>%s</String>\n" % string
        self.send(200, "text/xml", (x + "</Function>\n").encode())
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == "/sim/reset":  # tests start from the seeded card
            with nvt_lock: nvt.clear(); nvt.update(nvt_seed())
            return self.send(200, "text/plain", b"ok")
        if u.path == "/sim/button":  # someone pressed the cup's button
            with nvt_lock: nvt_set_recording(not nvt["recording"])
            return self.send(200, "text/plain", b"ok")
        if u.path != "/" and q.get("custom") == ["1"] and q.get("cmd") == ["4001"]:  # thumbnail
            fp = "A:" + u.path.replace("/", "\\")
            return self.send(200, "image/jpeg", TINY_JPEG) if fp in nvt["files"] else self.send(404, "text/plain", b"")
        if u.path.startswith("/CARDV/"):
            fp = "A:" + u.path.replace("/", "\\")
            f = nvt["files"].get(fp)
            return self.send(200, "application/octet-stream", f[0]) if f else self.send(404, "text/plain", b"not found")
        if u.path != "/" or q.get("custom") != ["1"] or "cmd" not in q:
            return self.send(404, "text/plain", b"")
        cmd = int(q["cmd"][0]); par = int(q["par"][0]) if "par" in q else None; st = q.get("str", [None])[0]
        print("NVT <-", cmd, par, st, flush=True)
        with nvt_lock:
            S = nvt["settings"]
            if cmd == 3012: return self.xml(cmd, string="PV-CC10W_V1.0_20250101")
            if cmd == 3016: return self.xml(cmd)
            if cmd == 3019: return self.xml(cmd, value=nvt["battery"])
            if cmd == 3017: return self.xml(cmd, value=7_500_000_000 - sum(len(f[0]) for f in nvt["files"].values()))
            if cmd == 3028: return self.xml(cmd, value=31_000_000_000)
            if cmd == 2009: return self.xml(cmd, value=1)
            if cmd == 2024: return self.xml(cmd, value=2 if nvt["recording"] else 0)
            if cmd == 2016: return self.xml(cmd, value=int(time.time() - nvt["rec_start"]) if nvt["recording"] else 0)
            if cmd == 2001:
                if par == 1 and nvt["mode"] != 1: return self.xml(cmd, -1)
                nvt_set_recording(par == 1); return self.xml(cmd)
            if cmd == 3001: nvt["mode"] = par; return self.xml(cmd)
            if cmd == 1001:
                if nvt["mode"] != 0: return self.xml(cmd, -1)
                nvt_new_file("PHOTO", "JPG", jpeg(nvt["seq"])); return self.xml(cmd)
            if cmd in (2002, 2006, 2007, 2008, 2019, 2020, 3029, 3031, 3033, 3034):
                if nvt["recording"] and cmd in (2002, 2019): return self.xml(cmd, -1)
                S[cmd] = par; return self.xml(cmd)
            if cmd == 3014:
                body = '<?xml version="1.0" encoding="UTF-8" ?>\n<Function>\n<Cmd>3014</Cmd>\n<Status>0</Status>\n' + "".join(
                    "<Cmd>%d</Cmd>\n<Status>%d</Status>\n" % (k, v) for k, v in S.items()) + "</Function>\n"
                return self.send(200, "text/xml", body.encode())
            if cmd == 3005: nvt["date"] = st; return self.xml(cmd)
            if cmd == 3006: nvt["time"] = st; return self.xml(cmd)
            if cmd == 3010: nvt["files"].clear(); return self.xml(cmd)
            if cmd == 3015:
                if nvt["recording"]: return self.xml(cmd, -256)  # firmware does not list while recording
                files = "".join("<File>\n<NAME>%s</NAME>\n<FPATH>%s</FPATH>\n<SIZE>%d</SIZE>\n<TIMECODE>0</TIMECODE>\n<TIME>%s</TIME>\n<ATTR>%d</ATTR>\n</File>\n"
                                % (fp.split("\\")[-1], fp, len(f[0]), f[1], f[2]) for fp, f in nvt["files"].items())
                return self.send(200, "text/xml", ('<?xml version="1.0" encoding="UTF-8" ?>\n<LIST>\n<ALLFile>\n' + files + "</ALLFile>\n</LIST>\n").encode())
            if cmd == 4003:
                if st in nvt["files"] and not nvt["files"][st][2] & 1: del nvt["files"][st]; return self.xml(cmd)
                return self.xml(cmd, -1)
        return self.xml(cmd, -256)

def nvt_events():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((NVT_HOST, NVT_EVENT_PORT)); srv.listen(8)
    except OSError as e:
        print("nvt event sim disabled:", e, flush=True); return
    while True:
        cl, _ = srv.accept(); nvt_listeners.append(cl); print("NVT event client", len(nvt_listeners), flush=True)

# HiSilicon "hisnet" CGI camera (PV-WT20W).
def hisi_seed():
    return {"recording": False, "rec_start": 0.0, "audio": 1, "osd": 1, "led": 1, "mediamode": "1080P30", "time": None, "clients": set(),
            "files": {"sd/VIDEO/2025_0102_090000.MP4": [fake_mov(7, 26000), "2025/01/02 09:00:00", "0"],
                      "sd/VIDEO/2025_0102_091000.MP4": [fake_mov(8, 18000), "2025/01/02 09:10:00", "1"],
                      "sd/PHOTO/2025_0102_091500.JPG": [TINY_JPEG, "2025/01/02 09:15:00", "0"]}, "seq": 0}

hisi = hisi_seed()

class HisiCam(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, b, ctype="text/plain"):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def vars(self, **kv): self.send(200, "".join('var %s="%s";\r\n' % (k, v) for k, v in kv.items()).encode())
    def ok(self): self.send(200, b"Success")
    def fail(self, code=-222): self.send(200, ('var SvrFuncResult="%d";\r\n' % code).encode())
    def do_GET(self):
        u = urlparse(self.path); raw = u.query
        q = {}
        for part in raw.split("&"):
            if part.startswith("-") and "=" in part: k, v = part[1:].split("=", 1); q[k] = v
        if u.path == "/sim/reset": hisi.clear(); hisi.update(hisi_seed()); return self.send(200, b"ok")
        if not u.path.startswith("/cgi-bin/hisnet/"):
            p = u.path.lstrip("/")
            if p.endswith(".THM") and any(f.rsplit(".", 1)[0] == p[:-4] for f in hisi["files"]): return self.send(200, TINY_JPEG, "image/jpeg")
            f = hisi["files"].get(p)
            return self.send(200, f[0], "application/octet-stream") if f else self.send(404, b"not found")
        cgi = u.path.rsplit("/", 1)[1]
        print("HISI <-", cgi, q, flush=True)
        h = hisi
        if cgi == "getdeviceattr.cgi": return self.vars(model="PV-WT20W", type="DV", softversion="PV-WT20W_V2.1.0")
        if cgi == "client.cgi": (h["clients"].add if q.get("operation") == "register" else h["clients"].discard)(q.get("ip")); return self.ok()
        if cgi == "getbatterycapacity.cgi": return self.vars(capacity=76, charge=0, ac=0)
        if cgi == "getsdstatus.cgi": return self.vars(sdstatus=1, sdfreespace=12000, sdtotalspace=30000)
        if cgi == "getworkstate.cgi": return self.vars(workmode="NORM_REC", running="true" if h["recording"] else "false")
        if cgi == "getrectime.cgi": return self.vars(rectime=int(time.time() - h["rec_start"]) if h["recording"] else 0)
        if cgi == "workmodecmd.cgi":
            if q.get("cmd") == "trigger":
                h["seq"] += 1; h["files"]["sd/PHOTO/2025_0102_1000%02d.JPG" % h["seq"]] = [jpeg(h["seq"]), time.strftime("%Y/%m/%d %H:%M:%S"), "0"]; return self.ok()
            if q.get("cmd") == "start": h["recording"], h["rec_start"] = True, time.time(); return self.ok()
            if q.get("cmd") == "stop":
                if h["recording"]:
                    h["seq"] += 1; h["files"]["sd/VIDEO/2025_0102_1100%02d.MP4" % h["seq"]] = [fake_mov(40 + h["seq"], 15000), time.strftime("%Y/%m/%d %H:%M:%S"), "0"]
                h["recording"] = False; return self.ok()
        if cgi == "getcommparam.cgi" and q.get("type") == "AUDIO": return self.vars(value=h["audio"])
        if cgi == "setcommparam.cgi" and q.get("type") == "AUDIO": h["audio"] = int(q["value"]); return self.ok()
        if cgi == "getcamparam.cgi" and q.get("type") == "MEDIAMODE": return self.vars(value=h["mediamode"])
        if cgi == "getcamparam.cgi" and q.get("type") == "OSD": return self.vars(value=h["osd"])
        if cgi == "setcamparam.cgi" and q.get("type") == "MEDIAMODE": h["mediamode"] = q["value"]; return self.ok()
        if cgi == "setcamparam.cgi" and q.get("type") == "OSD": h["osd"] = int(q["value"]); return self.ok()
        if cgi == "getled.cgi": return self.vars(ledCtrol=h["led"])
        if cgi == "setled.cgi": h["led"] = int(q["value"]); return self.ok()
        if cgi == "setsystime.cgi": h["time"] = q.get("time"); return self.ok()
        if cgi == "sdcommand.cgi": h["files"].clear(); return self.ok()
        if cgi == "getdirfilecount.cgi": return self.vars(count=sum(1 for f in h["files"] if f.split("/")[1] == q.get("dir")))
        if cgi == "getdirfilelist.cgi":
            names = [f for f in h["files"] if f.split("/")[1] == q.get("dir")]
            return self.send(200, (";".join(names) + ";").encode())
        if cgi == "getfileinfo.cgi":
            f = h["files"].get(q.get("name"))
            return self.vars(create=f[1], size=len(f[0]), u8Flag=f[2]) if f else self.fail()
        if cgi == "deletefile.cgi":
            f = h["files"].get(q.get("name"))
            if f and f[2] != "1": del h["files"][q["name"]]; return self.ok()
            return self.fail()
        self.fail(-1)

# ---------------------------------------------------------------- Philips Hue bridge (CLIP v2) on :8087
HUE_PORT = int(os.environ.get("HUE_SIM_PORT", "8087"))
HUE_KEY = "simhuekey0123456789"
hue_lock = threading.Lock()
hue = {"linked": False, "listeners": [], "puts": [],
       "light": {"id": "11111111-aaaa-bbbb-cccc-000000000001", "type": "light", "owner": {"rid": "d0000000-0000-0000-0000-000000000001", "rtype": "device"},
                 "on": {"on": False}, "dimming": {"brightness": 50.0},
                 "color_temperature": {"mirek": 366, "mirek_valid": True, "mirek_schema": {"mirek_minimum": 153, "mirek_maximum": 500}},
                 "color": {"xy": {"x": 0.4, "y": 0.4}}}}
def hue_resources():
    return [
        {"id": "d0000000-0000-0000-0000-000000000001", "type": "device", "metadata": {"name": "Sim Lamp"}, "product_data": {"manufacturer_name": "Signify", "product_name": "Hue color lamp"}},
        hue["light"],
        {"id": "d0000000-0000-0000-0000-000000000002", "type": "device", "metadata": {"name": "Sim Dimmer"}},
        {"id": "b0000000-0000-0000-0000-000000000001", "type": "button", "owner": {"rid": "d0000000-0000-0000-0000-000000000002", "rtype": "device"},
         "metadata": {"control_id": 1}, "button": {"last_event": "initial_press"}},
        {"id": "d0000000-0000-0000-0000-000000000003", "type": "device", "metadata": {"name": "Sim Motion"}},
        {"id": "e0000000-0000-0000-0000-000000000001", "type": "motion", "owner": {"rid": "d0000000-0000-0000-0000-000000000003", "rtype": "device"}, "motion": {"motion": False, "motion_valid": True}},
        {"id": "e0000000-0000-0000-0000-000000000002", "type": "temperature", "owner": {"rid": "d0000000-0000-0000-0000-000000000003", "rtype": "device"}, "temperature": {"temperature": 20.5, "temperature_valid": True}},
    ]
def hue_push(data):
    ev = json.dumps([{"id": "evt", "type": "update", "creationtime": "2026-01-01T00:00:00Z", "data": data}])
    for q in list(hue["listeners"]): q.append("data: " + ev + "\n\n")
def deep(a, b):
    for k, v in b.items():
        if isinstance(v, dict) and isinstance(a.get(k), dict): deep(a[k], v)
        else: a[k] = v
class HueBridge(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def send_json(self, o, code=200):
        b = json.dumps(o).encode(); self.send_response(code); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def authed(self):
        if self.headers.get("hue-application-key") == HUE_KEY: return True
        self.send_json({"errors": [{"description": "unauthorized user"}]}, 403); return False
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == "/api/config": return self.send_json({"name": "Sim Hue Bridge", "bridgeid": "001788FFFE5111AB", "modelid": "BSB002", "swversion": "1962097030", "apiversion": "1.60.0"})
        if u.path == "/sim/press-link": hue["linked"] = True; return self.send_json({"ok": True})
        if u.path == "/sim/reset":
            hue["linked"] = False; hue["puts"].clear(); hue["light"]["on"]["on"] = False; return self.send_json({"ok": True})
        if u.path == "/sim/state": return self.send_json({"light": hue["light"], "puts": hue["puts"], "listeners": len(hue["listeners"])})
        if u.path == "/sim/button":
            hue_push([{"id": "b0000000-0000-0000-0000-000000000001", "type": "button", "button": {"button_report": {"event": q.get("event", ["short_release"])[0]}}}]); return self.send_json({"ok": True})
        if u.path == "/sim/motion":
            hue_push([{"id": "e0000000-0000-0000-0000-000000000001", "type": "motion", "motion": {"motion": q.get("on", ["1"])[0] == "1", "motion_valid": True}}]); return self.send_json({"ok": True})
        if u.path == "/clip/v2/resource":
            if self.authed(): self.send_json({"errors": [], "data": hue_resources()})
            return
        if u.path == "/eventstream/clip/v2":
            if not self.authed(): return
            self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.send_header("Cache-Control", "no-cache"); self.send_header("Connection", "close"); self.end_headers()
            box = []; hue["listeners"].append(box)
            try:
                self.wfile.write(b": hi\n\n"); self.wfile.flush()
                while True:
                    while box: self.wfile.write(box.pop(0).encode()); self.wfile.flush()
                    time.sleep(0.05)
            except Exception: pass
            finally:
                if box in hue["listeners"]: hue["listeners"].remove(box)
            self.close_connection = True; return
        self.send_json({}, 404)
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0); body = self.rfile.read(n).decode() if n else ""
        if urlparse(self.path).path == "/api":
            if not hue["linked"]: return self.send_json([{"error": {"type": 101, "address": "", "description": "link button not pressed"}}])
            return self.send_json([{"success": {"username": HUE_KEY, "clientkey": "SIMCLIENTKEY"}}])
        self.send_json({}, 404)
    def do_PUT(self):
        n = int(self.headers.get("Content-Length") or 0); body = json.loads(self.rfile.read(n).decode() or "{}")
        if not self.authed(): return
        parts = urlparse(self.path).path.strip("/").split("/")
        if parts[:3] == ["clip", "v2", "resource"] and len(parts) == 5 and parts[3] == "light" and parts[4] == hue["light"]["id"]:
            print("HUE <- PUT", json.dumps(body), flush=True)
            hue["puts"].append(body); deep(hue["light"], body)
            if "color" in body: hue["light"]["color_temperature"]["mirek_valid"] = False
            hue_push([dict(body, id=hue["light"]["id"], type="light")])
            return self.send_json({"errors": [], "data": [{"rid": hue["light"]["id"], "rtype": "light"}]})
        self.send_json({"errors": [{"description": "not found"}]}, 404)
class ThreadingHue(ThreadingHTTPServer): daemon_threads = True

# ---------------------------------------------------------------- Sonos player on :8088
SONOS_PORT = int(os.environ.get("SONOS_SIM_PORT", "8088"))
sonos = {"state": "STOPPED", "volume": 20, "mute": 0, "uri": "", "calls": []}
def sonos_resp(action, service, **kv):
    inner = "".join("<%s>%s</%s>" % (k, v, k) for k, v in kv.items())
    return ('<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>'
            '<u:%sResponse xmlns:u="%s">%s</u:%sResponse></s:Body></s:Envelope>' % (action, service, inner, action)).encode()
def esc(t): return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")
class SonosPlayer(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send_body(self, code, ctype, b):
        self.send_response(code); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/xml/device_description.xml":
            return self.send_body(200, "text/xml", b'<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device><deviceType>urn:schemas-upnp-org:device:ZonePlayer:1</deviceType><friendlyName>127.0.0.1 - Sonos One</friendlyName><modelName>Sonos One</modelName><modelNumber>S18</modelNumber><softwareVersion>70.3-35220</softwareVersion><roomName>Sim Room</roomName><UDN>uuid:RINCON_SIM0000001400</UDN></device></root>')
        if path == "/sim/state": return self.send_body(200, "application/json", json.dumps(sonos).encode())
        if path == "/sim/reset": sonos.update(state="STOPPED", volume=20, mute=0, uri="", calls=[]); return self.send_body(200, "application/json", b"{}")
        self.send_body(404, "text/plain", b"")
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0); body = self.rfile.read(n).decode()
        action_h = (self.headers.get("SOAPACTION") or "").strip('"'); svc, _, action = action_h.partition("#")
        def arg(name):
            m = re.search("<%s>(.*?)</%s>" % (name, name), body, re.S); return m.group(1) if m else ""
        sonos["calls"].append(action + ("" if not arg("DesiredVolume") else "=" + arg("DesiredVolume")))
        print("SONOS <-", action, body[:120], flush=True)
        r = None
        if action == "GetTransportInfo": r = sonos_resp(action, svc, CurrentTransportState=sonos["state"], CurrentTransportStatus="OK", CurrentSpeed="1")
        elif action == "GetPositionInfo":
            didl = '<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="1"><dc:title>Sim Song</dc:title><dc:creator>Sim Band</dc:creator></item></DIDL-Lite>'
            r = sonos_resp(action, svc, Track=1, TrackDuration="0:03:00", TrackMetaData=esc(didl), TrackURI=esc(sonos["uri"]), RelTime="0:00:05")
        elif action == "GetMediaInfo": r = sonos_resp(action, svc, CurrentURI=esc(sonos["uri"]), NrTracks=1)
        elif action == "GetVolume": r = sonos_resp(action, svc, CurrentVolume=sonos["volume"])
        elif action == "GetMute": r = sonos_resp(action, svc, CurrentMute=sonos["mute"])
        elif action == "GetZoneGroupState":
            zg = '<ZoneGroups><ZoneGroup Coordinator="RINCON_SIM0000001400" ID="RINCON_SIM0000001400:1"><ZoneGroupMember UUID="RINCON_SIM0000001400" Location="http://127.0.0.1:%d/xml/device_description.xml" ZoneName="Sim Room"/></ZoneGroup></ZoneGroups>' % SONOS_PORT
            r = sonos_resp(action, svc, ZoneGroupState=esc(zg))
        elif action == "SetVolume": sonos["volume"] = int(arg("DesiredVolume")); r = sonos_resp(action, svc)
        elif action == "SetMute": sonos["mute"] = int(arg("DesiredMute")); r = sonos_resp(action, svc)
        elif action == "Play": sonos["state"] = "PLAYING"; r = sonos_resp(action, svc)
        elif action == "Pause": sonos["state"] = "PAUSED_PLAYBACK"; r = sonos_resp(action, svc)
        elif action == "Stop": sonos["state"] = "STOPPED"; r = sonos_resp(action, svc)
        elif action == "SetAVTransportURI": sonos["uri"] = arg("CurrentURI").replace("&amp;", "&"); r = sonos_resp(action, svc)
        elif action: r = sonos_resp(action, svc)
        if r is None: return self.send_body(500, "text/xml", b"")
        self.send_body(200, "text/xml", r)

# ---------------------------------------------------------------- Open-Meteo + iCal feed on :8089
WX_PORT = int(os.environ.get("WX_SIM_PORT", "8089"))
def ics_feed():
    now = datetime.datetime.now(datetime.timezone.utc)
    def f(d): return d.strftime("%Y%m%dT%H%M%SZ")
    cur_s, cur_e = now - datetime.timedelta(minutes=30), now + datetime.timedelta(minutes=30)
    nxt_s, nxt_e = now + datetime.timedelta(hours=3), now + datetime.timedelta(hours=4)
    day = (now + datetime.timedelta(days=1)).replace(hour=7, minute=0, second=0, microsecond=0)
    ev = lambda uid, s, e, name, extra="": "BEGIN:VEVENT\r\nUID:%s\r\nDTSTAMP:%s\r\nDTSTART:%s\r\nDTEND:%s\r\nSUMMARY:%s\r\n%sEND:VEVENT\r\n" % (uid, f(now), f(s), f(e), name, extra)
    return ("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//sim//EN\r\n" + ev("cur@sim", cur_s, cur_e, "Sim Meeting") + ev("next@sim", nxt_s, nxt_e, "Sim Dinner") +
            ev("daily@sim", day, day + datetime.timedelta(minutes=15), "Sim Standup", "RRULE:FREQ=DAILY;COUNT=5\r\n") + "END:VCALENDAR\r\n").encode()
class WxHandler(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send_body(self, ctype, b):
        self.send_response(200); self.send_header("Content-Type", ctype); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == "/v1/forecast":
            print("WX <-", u.query[:80], flush=True)
            today = datetime.date.today()
            hours = [(datetime.datetime.now().replace(minute=0, second=0, microsecond=0) + datetime.timedelta(hours=i)).strftime("%Y-%m-%dT%H:%M") for i in range(6)]
            days = [(today + datetime.timedelta(days=i)).isoformat() for i in range(3)]
            body = {"latitude": float(q.get("latitude", ["0"])[0]), "longitude": float(q.get("longitude", ["0"])[0]), "timezone": "GMT", "utc_offset_seconds": 0,
                    "current": {"time": hours[0], "temperature_2m": 18.5, "relative_humidity_2m": 60, "apparent_temperature": 17.0, "is_day": 1, "precipitation": 0.0, "weather_code": 2, "cloud_cover": 40, "pressure_msl": 1015.0, "wind_speed_10m": 9.0, "wind_direction_10m": 270, "wind_gusts_10m": 18.0},
                    "hourly": {"time": hours, "temperature_2m": [18 + i for i in range(6)], "weather_code": [2] * 6, "is_day": [1] * 6, "precipitation_probability": [10] * 6},
                    "daily": {"time": days, "weather_code": [2, 61, 3], "temperature_2m_max": [21.0, 19.0, 18.0], "temperature_2m_min": [11.0, 10.0, 9.0], "sunrise": [d + "T06:00" for d in days], "sunset": [d + "T19:00" for d in days]}}
            return self.send_body("application/json", json.dumps(body).encode())
        if u.path == "/feed.ics": return self.send_body("text/calendar", ics_feed())
        self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers()

for port, handler in ((HUE_PORT, HueBridge), (SONOS_PORT, SonosPlayer), (WX_PORT, WxHandler)):
    try:
        threading.Thread(target=(ThreadingHue if handler is HueBridge else ThreadingHTTPServer)(("127.0.0.1", port), handler).serve_forever, daemon=True).start()
    except OSError as e:
        print("native sim on", port, "disabled:", e, flush=True)

for port, handler in ((NVT_PORT, NovatekCam), (HISI_PORT, HisiCam)):
    try:
        threading.Thread(target=ThreadingHTTPServer((NVT_HOST, port), handler).serve_forever, daemon=True).start()
    except OSError as e:
        print("pv sim on", port, "disabled:", e, flush=True)
threading.Thread(target=nvt_events, daemon=True).start()
print("http sims ready", flush=True)
while True: time.sleep(3600)
