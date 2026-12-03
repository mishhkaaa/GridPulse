#!/usr/bin/env python3
"""Generates docs/architecture/gridpulse-architecture.svg (hand-laid geometry, no dependencies).  Run: python scripts/dev/gen_architecture_svg.py"""
from pathlib import Path

OUT = Path(__file__).resolve().parents[2] / "docs" / "architecture" / "gridpulse-architecture.svg"
W, H = 1600, 1060
INK, DIM = "#eaf0ff", "#9aa8cf"
AMBER, TEAL, VIOLET, PINK, BLUE, GREEN, ORANGE = "#ffb020", "#22d3bd", "#9b8cff", "#ff5fa2", "#4aa3ff", "#7bd88f", "#ff8a3d"

o = []
a = o.append


def esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def text(x, y, s, size=13, fill=INK, weight=400, anchor="start", opacity=1):
    a(f'<text x="{x}" y="{y}" font-size="{size}" fill="{fill}" font-weight="{weight}" text-anchor="{anchor}" opacity="{opacity}">{esc(s)}</text>')


def pill(x, y, w, h, fill, stroke=None, r=None, sw=1.2, op=1):
    r = h / 2 if r is None else r
    st = f' stroke="{stroke}" stroke-width="{sw}"' if stroke else ""
    a(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" fill="{fill}" fill-opacity="{op}"{st}/>')


def cylinder(x, y, w, h, color, label):
    ry = 6
    a(f'<path d="M{x} {y+ry} v{h-2*ry} a{w/2} {ry} 0 0 0 {w} 0 v-{h-2*ry} a{w/2} {ry} 0 0 0 -{w} 0z" fill="{color}" fill-opacity="0.16" stroke="{color}" stroke-width="1.2"/>')
    a(f'<ellipse cx="{x+w/2}" cy="{y+ry}" rx="{w/2}" ry="{ry}" fill="{color}" fill-opacity="0.30" stroke="{color}" stroke-width="1.2"/>')
    text(x + w / 2, y + h / 2 + 5, label, 11.5, INK, 600, "middle")


a(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}" font-family="Segoe UI, Inter, Arial, sans-serif" role="img" aria-label="GridPulse architecture: clients, gateway, seven microservices, Kafka, PostgreSQL, Redis and observability inside Kubernetes">')
a(f'''<defs>
<linearGradient id="bg" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#070b1a"/><stop offset="0.55" stop-color="#0f1630"/><stop offset="1" stop-color="#160f2e"/></linearGradient>
<linearGradient id="kafka" x1="0" y1="0" x2="1" y2="0"><stop offset="0" stop-color="{PINK}" stop-opacity="0.30"/><stop offset="0.5" stop-color="#b86bff" stop-opacity="0.26"/><stop offset="1" stop-color="{BLUE}" stop-opacity="0.30"/></linearGradient>
<linearGradient id="gw" x1="0" y1="0" x2="1" y2="0"><stop offset="0" stop-color="{VIOLET}" stop-opacity="0.34"/><stop offset="1" stop-color="{BLUE}" stop-opacity="0.22"/></linearGradient>
<radialGradient id="glow1" cx="0.2" cy="0.1" r="0.6"><stop offset="0" stop-color="{VIOLET}" stop-opacity="0.18"/><stop offset="1" stop-color="{VIOLET}" stop-opacity="0"/></radialGradient>
<radialGradient id="glow2" cx="0.85" cy="0.9" r="0.6"><stop offset="0" stop-color="{TEAL}" stop-opacity="0.14"/><stop offset="1" stop-color="{TEAL}" stop-opacity="0"/></radialGradient>
<filter id="blur" x="-20%" y="-20%" width="140%" height="140%"><feGaussianBlur stdDeviation="5"/></filter>
<marker id="arrOrange" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="{ORANGE}"/></marker>
<marker id="arrTeal" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="{TEAL}"/></marker>
<marker id="arrViolet" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="{VIOLET}"/></marker>
<marker id="arrGrey" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="{DIM}"/></marker>
<marker id="arrGreen" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M0 0L10 5L0 10z" fill="{GREEN}"/></marker>
</defs>''')
a(f'<rect width="{W}" height="{H}" fill="url(#bg)"/><rect width="{W}" height="{H}" fill="url(#glow1)"/><rect width="{W}" height="{H}" fill="url(#glow2)"/>')

# ---------------------------------------------------------------- title
text(40, 44, "GridPulse", 30, INK, 800)
text(222, 44, "event-driven EV charging under shared grid capacity", 17, DIM, 400)
text(1560, 44, "7 microservices  |  Kafka  |  JWT at the gateway  |  Kubernetes", 14, DIM, 500, "end")

# ---------------------------------------------------------------- outside clients
def client(x, y, w, title, sub, color):
    pill(x, y, w, 62, color, color, 14, 1.4, 0.10)
    text(x + 18, y + 27, title, 15, INK, 700)
    text(x + 18, y + 47, sub, 12, DIM)

client(60, 82, 270, "Browser", "operator or admin signs in", BLUE)
client(400, 82, 330, "Test, chaos and load tools", "log in via GatewayAuth; kubectl exec for DB checks", DIM)
client(830, 82, 330, "Python simulator (host process)", "plays cars, drivers, charger hardware", GREEN)

# ---------------------------------------------------------------- kubernetes boundary
a(f'<rect x="22" y="168" width="1556" height="872" rx="26" fill="none" stroke="{BLUE}" stroke-width="1.6" stroke-dasharray="9 7" stroke-opacity="0.75"/>')
pill(48, 1026, 720, 28, "#0d1530", BLUE, 14, 1.2, 1)
text(64, 1045, "Kubernetes (Minikube)  |  namespace gridpulse  |  every Service is ClusterIP, nothing exposed", 12.5, "#bcd7ff", 600)

# ---------------------------------------------------------------- edge row
FY = 198
pill(60, FY, 270, 74, BLUE, BLUE, 14, 1.4, 0.12)
text(78, FY + 28, "React control center", 15.5, INK, 700)
text(78, FY + 48, "nginx  |  8 screens  |  login, logout", 12, DIM)
text(78, FY + 65, "token in sessionStorage", 11.5, DIM)

pill(400, FY, 760, 74, "url(#gw)", VIOLET, 16, 1.8, 1)
a(f'<rect x="400" y="{FY}" width="760" height="74" rx="16" fill="none" stroke="{VIOLET}" stroke-width="5" opacity="0.18" filter="url(#blur)"/>')
text(420, FY + 27, "API Gateway :8080", 18, INK, 800)
text(1140, FY + 27, "Spring Cloud Gateway + Spring Security", 12, DIM, 500, "end")
cx = 420
for lab, w in [("JWT + BCrypt", 112), ("OPERATOR / ADMIN", 150), ("401 / 403", 84), ("rate limit", 90), ("circuit breakers", 128), ("correlation id", 118)]:
    pill(cx, FY + 40, w, 24, VIOLET, VIOLET, 12, 1, 0.16)
    text(cx + w / 2, FY + 56, lab, 11.5, INK, 600, "middle")
    cx += w + 8

pill(1250, FY, 270, 74, TEAL, TEAL, 14, 1.4, 0.10)
text(1268, FY + 28, "Eureka :8761", 15.5, INK, 700)
text(1268, FY + 48, "service registry (self-preservation off)", 12, DIM)
text(1268, FY + 65, "leases 5 s renew, 15 s expire", 11.5, DIM)

# arrows outside -> edge
a(f'<path d="M195 144 V{FY}" stroke="{BLUE}" stroke-width="2" fill="none" marker-end="url(#arrViolet)"/>')
pill(205, 150, 128, 20, "#0d1530", BLUE, 10, 1, 1)
text(269, 164, "port-forward 5173", 10.5, "#bcd7ff", 600, "middle")
a(f'<path d="M330 {FY+37} H400" stroke="{VIOLET}" stroke-width="2.2" fill="none" marker-end="url(#arrViolet)"/>')
text(365, FY + 30, "/api", 10.5, DIM, 600, "middle")
a(f'<path d="M565 144 V{FY}" stroke="{DIM}" stroke-width="1.8" fill="none" stroke-dasharray="4 4" marker-end="url(#arrGrey)"/>')
pill(575, 150, 150, 20, "#0d1530", DIM, 10, 1, 1)
text(650, 164, "port-forward 8080", 10.5, "#cdd7f5", 600, "middle")
a(f'<path d="M1000 144 V{FY}" stroke="{GREEN}" stroke-width="2" fill="none" marker-end="url(#arrViolet)"/>')
pill(1010, 150, 176, 20, "#0d1530", GREEN, 10, 1, 1)
text(1098, 164, "REST via port-forward 8080", 10.5, "#c6f3cf", 600, "middle")
a(f'<path d="M1160 {FY+37} H1250" stroke="{TEAL}" stroke-width="1.4" fill="none" stroke-dasharray="3 4" marker-start="url(#arrTeal)" marker-end="url(#arrTeal)"/>')
text(1205, FY + 28, "lookup", 10.5, DIM, 600, "middle")

# ---------------------------------------------------------------- service cards
SY, SH, SW, GAP, X0 = 340, 182, 170, 43, 75
services = [
    ("Vehicle", 8081, "vehicle_db", TEAL, "reference data", "battery, max kW, connector", "priority class"),
    ("Station", 8082, "station_db", TEAL, "stations and chargers", "exclusive charger claims", "heartbeats, liveness"),
    ("Grid Capacity", 8083, "grid_db", AMBER, "THE authority on kW", "reservations, curtailment", "row lock + CHECK"),
    ("Allocation", 8084, "allocation_db", AMBER, "power proposal", "claim, then reserve", "waiting queue"),
    ("Charging Session", 8085, "session_db", AMBER, "session state machine", "8 states, 1 per vehicle", "confirm before CHARGING"),
    ("Metering", 8086, "metering_db", TEAL, "telemetry ingest", "partitioned readings", "progress events"),
    ("Incident + Recovery", 8087, "incident_db", TEAL, "incidents, reconcile", "DLQ replay", "R1-R5 repairs"),
]
centers = []
for i, (name, port, db, col, l1, l2, l3) in enumerate(services):
    x = X0 + i * (SW + GAP)
    c = x + SW / 2
    centers.append(c)
    a(f'<rect x="{x}" y="{SY}" width="{SW}" height="{SH}" rx="18" fill="{col}" fill-opacity="0.09" stroke="{col}" stroke-width="1.7"/>')
    a(f'<rect x="{x}" y="{SY}" width="{SW}" height="34" rx="18" fill="{col}" fill-opacity="0.22"/><rect x="{x}" y="{SY+20}" width="{SW}" height="14" fill="{col}" fill-opacity="0.22"/>')
    text(x + 14, SY + 23, name, 14.5, INK, 800)
    text(x + 14, SY + SH - 9, f"port {port}", 10.5, DIM, 600)
    text(x + 14, SY + 58, l1, 12, INK, 600)
    text(x + 14, SY + 76, l2, 11.5, DIM)
    text(x + 14, SY + 93, l3, 11.5, DIM)
    cylinder(x + 22, SY + 112, SW - 44, 52, BLUE, db)
    # gateway fan-out
    a(f'<path d="M{c} {FY+74} V{SY}" stroke="{VIOLET}" stroke-width="1.3" fill="none" opacity="0.65" marker-end="url(#arrViolet)"/>')

a(f'<rect x="{X0}" y="{SY-23}" width="12" height="12" rx="3" fill="{AMBER}" fill-opacity="0.55"/>')
pill(X0 - 6, SY - 28, 520, 22, "#0b1129", None, 11, 1, 0.94)
a(f'<rect x="{X0}" y="{SY-23}" width="12" height="12" rx="3" fill="{AMBER}" fill-opacity="0.55"/>')
text(X0 + 18, SY - 12, "Person 1: Grid Capacity, Allocation, Charging Session (the transactional core)", 11.5, DIM)
pill(X0 + 554, SY - 28, 432, 22, "#0b1129", None, 11, 1, 0.94)
a(f'<rect x="{X0+560}" y="{SY-23}" width="12" height="12" rx="3" fill="{TEAL}" fill-opacity="0.55"/>')
text(X0 + 578, SY - 12, "Person 2: Vehicle, Station, Metering, Incident and Recovery", 11.5, DIM)

# ---------------------------------------------------------------- synchronous calls (the only three)
def sync(x_from, x_to, lane, label, tag, cx=None, w=164):
    a(f'<path d="M{x_from} {SY+SH} V{lane} H{x_to} V{SY+SH+2}" stroke="{ORANGE}" stroke-width="3" fill="none" stroke-linejoin="round" marker-end="url(#arrOrange)"/>')
    mid = (x_from + x_to) / 2 if cx is None else cx
    pill(mid - w / 2, lane - 11, w, 22, "#1a1020", ORANGE, 11, 1.2, 1)
    text(mid, lane + 4.5, f"{tag}  {label}", 11, "#ffd3b0", 700, "middle")

sync(centers[3] + 14, centers[2] + 20, 548, "reserve kW", "S2", cx=702, w=118)          # Allocation -> Grid
sync(centers[3] + 38, centers[1] + 20, 574, "claim", "S3", cx=704, w=96)      # Allocation -> Station
sync(centers[4] - 6, centers[2] + 44, 600, "confirm", "S4", cx=871, w=120)             # Session -> Grid

# ---------------------------------------------------------------- Kafka bus
KY = 640
a(f'<rect x="60" y="{KY}" width="1480" height="86" rx="22" fill="url(#kafka)" stroke="{PINK}" stroke-width="1.8"/>')
a(f'<rect x="60" y="{KY}" width="1480" height="86" rx="22" fill="none" stroke="{PINK}" stroke-width="6" opacity="0.15" filter="url(#blur)"/>')
text(82, KY + 24, "Apache Kafka 4.2 (KRaft)", 15.5, INK, 800)
text(298, KY + 24, "transactional outbox  |  at-least-once  |  idempotent consumers  |  keyed by sessionId", 12, DIM, 500)
topics = ["vehicle.events", "station.events", "grid.events", "allocation.events", "session.events", "telemetry.raw", "metering.progress", "incident.events"]
tw = 168
for i, t in enumerate(topics):
    x = 76 + i * (tw + 8.5)
    pill(x, KY + 36, tw, 24, PINK, PINK, 12, 1, 0.14)
    text(x + tw / 2, KY + 52, t, 11.5, INK, 600, "middle")
text(76, KY + 76, "8 topics above, each with a .dlq twin (poison messages never block a partition)", 11, DIM)

# event stubs (service <-> Kafka)
stub_x = [c - 34 for c in centers]
for sx in stub_x:
    a(f'<path d="M{sx} {SY+SH} V{KY}" stroke="{TEAL}" stroke-width="1.8" fill="none" stroke-dasharray="5 4" marker-start="url(#arrTeal)" marker-end="url(#arrTeal)"/>')
text(centers[0] - 34 - 6, KY - 16, "events in / out", 10.5, TEAL, 600, "end")

# simulator telemetry
a(f'<path d="M1160 113 H1565 V{KY+43} H1540" stroke="{GREEN}" stroke-width="2.2" fill="none" stroke-dasharray="7 5" marker-end="url(#arrGreen)"/>')
pill(1230, 103, 250, 20, "#0d1530", GREEN, 10, 1, 1)
text(1355, 117, "telemetry: meter.reading.recorded", 10.5, "#c6f3cf", 600, "middle")

# ---------------------------------------------------------------- bottom row: data + observability
BY = 770
# PostgreSQL
a(f'<rect x="60" y="{BY}" width="690" height="150" rx="20" fill="{BLUE}" fill-opacity="0.09" stroke="{BLUE}" stroke-width="1.7"/>')
text(82, BY + 28, "PostgreSQL 17  (one server, persistent volume)", 15.5, INK, 800)
text(82, BY + 48, "seven databases, seven login roles: a role can open only its own database", 12, DIM)
dbs = ["vehicle_db", "station_db", "grid_db", "allocation_db", "session_db", "metering_db", "incident_db"]
roles = ["gp_vehicle", "gp_station", "gp_grid", "gp_allocation", "gp_session", "gp_metering", "gp_incident"]
for i, (d, r) in enumerate(zip(dbs, roles)):
    x = 78 + i * 95
    cylinder(x, BY + 62, 86, 44, BLUE, d.replace("_db", ""))
    text(x + 43, BY + 122, r, 9.5, DIM, 500, "middle")
text(82, BY + 142, "Flyway migrations per service  |  no shared tables  |  no cross-database foreign keys", 11, DIM)

# Redis
a(f'<rect x="780" y="{BY}" width="270" height="150" rx="20" fill="#ff6b6b" fill-opacity="0.08" stroke="#ff6b6b" stroke-width="1.7"/>')
text(800, BY + 28, "Redis 8", 15.5, INK, 800)
text(800, BY + 50, "ephemeral only, never authoritative", 12, DIM)
text(800, BY + 74, "gateway rate-limit buckets", 12, INK, 500)
text(800, BY + 94, "station heartbeats (ZSET)", 12, INK, 500)
text(800, BY + 114, "measured feeder load", 12, INK, 500)
text(800, BY + 138, "loss = no false 'offline', stale gauge", 11, DIM)

# Observability
a(f'<rect x="1080" y="{BY}" width="460" height="150" rx="20" fill="{GREEN}" fill-opacity="0.08" stroke="{GREEN}" stroke-width="1.7"/>')
text(1100, BY + 28, "Observability", 15.5, INK, 800)
text(1100, BY + 48, "metrics, traces, dashboards (Grafana off in the 6 GB node)", 11.5, DIM)
for i, (n, sub) in enumerate([("Prometheus", "scrapes /actuator"), ("Tempo", "OTLP traces :4318"), ("Grafana", "6 dashboards")]):
    x = 1100 + i * 145
    pill(x, BY + 64, 134, 62, GREEN, GREEN, 12, 1.2, 0.14)
    text(x + 67, BY + 90, n, 13.5, INK, 700, "middle")
    text(x + 67, BY + 109, sub, 10.5, DIM, 500, "middle")
text(1100, BY + 142, "one trace id crosses 7 services and the Kafka hops", 11, DIM)

# connectors Kafka -> data row
a(f'<path d="M405 {KY+86} V{BY}" stroke="{BLUE}" stroke-width="1.6" fill="none" stroke-dasharray="3 5" opacity="0.8"/>')
text(415, KY + 106, "each service writes only its own database (JDBC / JPA)", 11, "#bcd7ff", 600)
a(f'<path d="M1290 {KY+86} V{BY}" stroke="{GREEN}" stroke-width="1.6" fill="none" stroke-dasharray="3 5" marker-end="url(#arrGreen)" opacity="0.9"/>')
text(1300, KY + 106, "metrics + OTLP spans from every service", 11, "#c6f3cf", 600)

# ---------------------------------------------------------------- legend
LY = 950
a(f'<rect x="40" y="{LY}" width="1520" height="68" rx="16" fill="#0a1026" fill-opacity="0.8" stroke="{DIM}" stroke-opacity="0.35"/>')
text(60, LY + 24, "How to read it", 13, INK, 800)
a(f'<path d="M60 {LY+44} H110" stroke="{ORANGE}" stroke-width="3" marker-end="url(#arrOrange)"/>')
text(120, LY + 48, "synchronous REST: only 3 (S2 reserve, S3 claim, S4 confirm)", 12, DIM)
a(f'<path d="M520 {LY+44} H570" stroke="{TEAL}" stroke-width="1.8" stroke-dasharray="5 4" marker-end="url(#arrTeal)"/>')
text(580, LY + 48, "events through Kafka (everything else)", 12, DIM)
a(f'<path d="M870 {LY+44} H920" stroke="{VIOLET}" stroke-width="1.4" marker-end="url(#arrViolet)"/>')
text(930, LY + 48, "gateway routing (JWT checked first)", 12, DIM)
a(f'<path d="M1190 {LY+44} H1240" stroke="{GREEN}" stroke-width="2.2" stroke-dasharray="7 5" marker-end="url(#arrGreen)"/>')
text(1250, LY + 48, "device telemetry", 12, DIM)
text(1540, LY + 24, "Only Grid Capacity commits power: committed kW never exceeds capacity (INV-1)", 12, AMBER, 700, "end")

a("</svg>")
OUT.parent.mkdir(parents=True, exist_ok=True)
OUT.write_text("\n".join(o), encoding="utf-8")
print("wrote", OUT, len("\n".join(o)), "bytes")
