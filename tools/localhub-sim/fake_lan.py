"""Simulated LAN: Zigbee2MQTT bridge, HA-discovery plug, Tasmota (MQTT), Shelly Gen2, Tasmota HTTP, ESPHome web_server,
and an ONVIF / MJPEG / snapshot IP camera on :8084 (user admin / password cam123 for ONVIF WS-Security)."""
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
V720_STATE = {"IrLed": 0, "mirrorFlip": 0, "sdCardReco": 1}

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
    live = {"on": False}
    alive = {"on": True}
    def send(b):
        with lock: sk.sendall(b)
    def streamer():
        n, pid = 0, 0
        while alive["on"]:
            if live["on"]:
                try:
                    frame = jpeg(n); n += 1
                    data = frame + b"\0" + struct.pack("<L", len(frame))
                    for i in range(0, len(data), 1004):
                        pid += 1; send(v720_pkt(1, data[i:i + 1004], pkg_id=pid))
                    pid += 1; send(v720_pkt(4, V720_TONE, pkg_id=pid))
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
                elif cmd == 0:
                    j = json.loads(payload.decode())
                    print("V720 <-", j, flush=True)
                    fwd8 = V720_ID[:8].encode()
                    def sd_reply(obj): send(v720_pkt(0, json.dumps(obj).encode(), fwd=fwd8))
                    code0 = j.get("code")
                    if code0 == 501:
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
                        if code == 4:
                            send(v720_json({"code": 502, "target": V720_ID, "content": dict(code=4, devPower=88, speedGrade=1, wifiName="NAXCLOW",
                                sdDevStatus=1, version="202212011602", **V720_STATE)}))
                        elif code == 218:
                            send(v720_json({"code": 502, "target": V720_ID, "content": {"code": 218, "sdDevStatus": 1}}))
                        elif code == 209: V720_STATE["sdCardReco"] = int(ct.get("sdCardReco", 0))
                        elif code == 3: live["on"] = True
                        elif code == 0: live["on"] = False
                        elif code == 202: V720_STATE["IrLed"] = int(ct.get("IrLed", 0))
                        elif code == 216: V720_STATE["mirrorFlip"] = int(ct.get("mirrorFlip", 0))
                        elif code == 299: break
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
print("http sims ready", flush=True)
while True: time.sleep(3600)
