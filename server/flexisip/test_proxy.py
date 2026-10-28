#!/usr/bin/env python3
"""Synthetic peers only. Run inside the isolated test network, never against a phone."""
import base64
import hashlib
import json
from pathlib import Path
import re
import socket
import ssl
import time
import uuid

CONFIG = Path("/etc/flexisip")
ACCOUNTS = json.loads((CONFIG / "accounts.json").read_text())
HOST = ACCOUNTS["host"]
assert HOST == "flexisip.test", "This test must never target a live gateway"
URI = f"sip:{HOST}:5061"
CONTEXT = ssl.create_default_context(cafile=str(CONFIG / "tls/fullchain.pem"))


class Message:
    def __init__(self, wire):
        head, self.body = wire.split("\r\n\r\n", 1)
        self.start, *lines = head.split("\r\n")
        self.headers = []
        for line in lines:
            if line[:1].isspace():
                k, v = self.headers.pop()
                self.headers.append((k, v + " " + line.strip()))
            else:
                k, v = line.split(":", 1)
                self.headers.append((k.lower(), v.strip()))

    def all(self, key):
        return [v for k, v in self.headers if k == key]

    def get(self, key):
        return self.all(key)[0] if self.all(key) else ""

    @property
    def code(self):
        return int(self.start.split()[1]) if self.start.startswith("SIP/") else 0


class Peer:
    def __init__(self, account):
        self.user, self.password = account["username"], account["password"]
        deadline = time.monotonic() + 10
        while True:
            try:
                connection = socket.create_connection((HOST, 5061), timeout=5)
                break
            except (ConnectionRefusedError, socket.gaierror):
                if time.monotonic() >= deadline:
                    raise
                time.sleep(0.25)
        self.socket = CONTEXT.wrap_socket(connection, server_hostname=HOST)
        self.ip, self.port = self.socket.getsockname()
        self.buffer = b""
        self.media = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.media.bind((self.ip, 0))
        self.media.settimeout(5)
        self.contact = f"<sip:{self.user}@{self.ip}:{self.port};transport=tls>"

    def send(self, start, headers, body=""):
        wire = start + "\r\n" + "".join(f"{k}: {v}\r\n" for k, v in headers)
        wire += f"Content-Length: {len(body.encode())}\r\n\r\n" + body
        self.socket.sendall(wire.encode())
        return Message(wire)

    def receive(self, predicate):
        while True:
            self.buffer = self.buffer.lstrip(b"\r\n")
            if b"\r\n\r\n" in self.buffer:
                head, body = self.buffer.split(b"\r\n\r\n", 1)
                size = int(re.search(rb"(?im)^content-length:\s*(\d+)", head)[1])
                if len(body) >= size:
                    wire = head + b"\r\n\r\n" + body[:size]
                    self.buffer = body[size:]
                    message = Message(wire.decode())
                    if predicate(message):
                        return message
                    if message.start.startswith("OPTIONS "):
                        self.reply(message, 200, "OK")
                    continue
            data = self.socket.recv(65536)
            if not data:
                raise AssertionError("TLS connection closed")
            self.buffer += data

    def response(self, code=None):
        result = self.receive(lambda m: m.code >= 200)
        if code is not None:
            assert result.code == code, f"Expected {code}, got {result.start}"
        return result

    def request(self, method, target, *, to=None, call_id=None, seq=1, auth=None, body="", extra=()):
        headers = [
            ("Via", f"SIP/2.0/TLS {self.ip}:{self.port};branch=z9hG4bK{uuid.uuid4().hex};rport"),
            ("Max-Forwards", "70"), ("From", f"<sip:{self.user}@{HOST}>;tag={self.user}"),
            ("To", to or f"<{target}>"), ("Call-ID", call_id or uuid.uuid4().hex),
            ("CSeq", f"{seq} {method}"), ("Contact", self.contact),
        ]
        if method == "REGISTER":
            headers.append(("Expires", "3600"))
        if auth:
            headers.append(auth)
        if body:
            headers.append(("Content-Type", "application/sdp"))
        return self.send(f"{method} {target} SIP/2.0", headers + list(extra), body)

    def authorization(self, challenge, method, uri, password=None):
        proxy = challenge.code == 407
        raw = challenge.get("proxy-authenticate" if proxy else "www-authenticate")
        p = dict((m[1].lower(), m[2] or m[3]) for m in re.finditer(r'(\w+)=(?:"([^"]*)"|([^,\s]+))', raw))
        algorithm = p.get("algorithm", "MD5")
        digest = lambda x: hashlib.new(algorithm.lower().replace("-", ""), x.encode()).hexdigest()
        cnonce, nc = uuid.uuid4().hex, "00000001"
        ha1 = digest(f'{self.user}:{p["realm"]}:{password or self.password}')
        ha2 = digest(f"{method}:{uri}")
        response = digest(f'{ha1}:{p["nonce"]}:{nc}:{cnonce}:auth:{ha2}')
        return ("Proxy-Authorization" if proxy else "Authorization",
                f'Digest username="{self.user}", realm="{p["realm"]}", nonce="{p["nonce"]}", '
                f'uri="{uri}", algorithm={algorithm}, response="{response}", qop=auth, nc={nc}, cnonce="{cnonce}", opaque="{p["opaque"]}"')

    def register(self, wrong=False):
        request = self.request("REGISTER", URI, to=f"<sip:{self.user}@{HOST}>")
        challenge = self.response(401)
        auth = self.authorization(challenge, "REGISTER", URI, "incorrect-password" if wrong else None)
        self.request("REGISTER", URI, to=request.get("to"), call_id=request.get("call-id"), seq=2, auth=auth)
        self.response(403 if wrong else 200)

    def transaction_ack(self, request, response):
        headers = [(k, request.get(k)) for k in ("via", "from", "call-id")]
        headers += [("To", response.get("to")), ("CSeq", request.get("cseq").split()[0] + " ACK"), ("Max-Forwards", "70")]
        self.send("ACK " + request.start.split()[1] + " SIP/2.0", headers)

    def invite(self, target, to=None, extra=()):
        request = self.request("INVITE", target, to=to, body=self.sdp(), extra=extra)
        challenge = self.response(407)
        self.transaction_ack(request, challenge)
        auth = self.authorization(challenge, "INVITE", target)
        return self.request("INVITE", target, to=to, call_id=request.get("call-id"), seq=2, auth=auth, body=self.sdp(), extra=extra)

    def reply(self, request, code, reason, body=""):
        headers = [("Via", value) for value in request.all("via")]
        headers += [("Record-Route", value) for value in request.all("record-route")]
        headers += [(k, request.get(k)) for k in ("from", "call-id", "cseq")]
        to = request.get("to")
        headers += [("To", to if ";tag=" in to else to + ";tag=" + self.user), ("Contact", self.contact)]
        if body:
            headers.append(("Content-Type", "application/sdp"))
        return self.send(f"SIP/2.0 {code} {reason}", headers, body)

    def sdp(self):
        # Public libsrtp test-vector key, used only by synthetic peers.
        key = base64.b64encode(bytes.fromhex("e1f97a0d3e018be0d64fa32c06de41390ec675ad498afeebb6960b3aabe6")).decode()
        return (f"v=0\r\no=test 1 1 IN IP4 {self.ip}\r\ns=test\r\nc=IN IP4 {self.ip}\r\nt=0 0\r\n"
                f"m=audio {self.media.getsockname()[1]} RTP/SAVP 8\r\na=rtpmap:8 PCMA/8000\r\n"
                f"a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:{key}\r\na=sendrecv\r\n")


def media_address(message):
    return (re.search(r"c=IN IP4 (\S+)", message.body)[1], int(re.search(r"m=audio (\d+)", message.body)[1]))


def run():
    phone, operator = Peer(ACCOUNTS["phone"]), Peer(ACCOUNTS["operator"])
    phone.register()
    operator.register()
    Peer(ACCOUNTS["operator"]).register(wrong=True)
    print("PASS: TLS, SHA-256 digest registration, wrong-password rejection", flush=True)
    operator.socket.sendall(b"\r\n\r\n")
    operator.request("OPTIONS", URI)
    operator.response(200)
    print("PASS: SIP framing after TLS CRLF keepalive", flush=True)

    outsider = Peer(ACCOUNTS["operator"])
    outsider.request("INVITE", "sip:destination@foreign.invalid", body=outsider.sdp())
    try:
        outsider.response()
        raise AssertionError("Foreign domain was processed")
    except socket.timeout:
        pass
    outsider.socket.close()
    outsider.media.close()
    print("PASS: foreign-domain request discarded", flush=True)

    target = f"sip:+48123456789@{HOST}"
    first = operator.invite(target)
    redirect = operator.response(302)
    operator.transaction_ack(first, redirect)
    assert f"sip:simp@{HOST}" in redirect.get("contact")
    request = operator.invite(f"sip:simp@{HOST}", to=f"<{target}>")
    incoming = phone.receive(lambda m: m.start.startswith("INVITE "))
    assert "+48123456789" in incoming.get("to")
    assert len(incoming.all("via")) == 2
    assert "RTP/SAVP" in incoming.body and "a=crypto:1 AES_CM_128_HMAC_SHA1_80" in incoming.body
    phone.reply(incoming, 180, "Ringing")
    phone.reply(incoming, 200, "OK", phone.sdp())
    answered = operator.response(200)
    contact = answered.get("contact").split("<", 1)[1].split(">", 1)[0]
    routes = [("Route", v) for v in reversed(answered.all("record-route"))]
    headers = [("From", request.get("from")), ("To", answered.get("to")), ("Call-ID", request.get("call-id")),
               ("CSeq", "2 ACK"), ("Via", f"SIP/2.0/TLS {operator.ip}:{operator.port};branch=z9hG4bK{uuid.uuid4().hex}"), ("Max-Forwards", "70")]
    operator.send(f"ACK {contact} SIP/2.0", headers + routes)
    phone.receive(lambda m: m.start.startswith("ACK "))
    print("PASS: E.164 redirect, original number retained, proxy response and ACK routing", flush=True)

    packet = bytes.fromhex("800f1234decafbadcafebabe4e55dc4ce79978d88ca4d215949d2402b78d6acc99ea179b8dbb")
    for _ in range(3):
        operator.media.sendto(packet, media_address(answered))
        phone.media.sendto(packet, media_address(incoming))
    assert phone.media.recvfrom(2048)[0] == packet
    assert operator.media.recvfrom(2048)[0] == packet
    print("PASS: SRTP vector relayed unchanged in both directions", flush=True)

    headers = [(k, "3 BYE" if k == "CSeq" else v) for k, v in headers]
    operator.send(f"BYE {contact} SIP/2.0", headers + routes)
    bye = phone.receive(lambda m: m.start.startswith("BYE "))
    phone.reply(bye, 200, "OK")
    operator.response(200)
    print("PASS: BYE and final response through proxy", flush=True)

    request = phone.invite(f"sip:1000@{HOST}", extra=[("P-Asserted-Identity", f"<sip:+48123456789@{HOST}>")])
    incoming = operator.receive(lambda m: m.start.startswith("INVITE "))
    assert "+48123456789" in incoming.get("p-asserted-identity")
    operator.reply(incoming, 180, "Ringing")
    phone.receive(lambda m: m.code == 180)
    headers = [(k, v) for k, v in request.headers if k not in ("content-length", "content-type", "proxy-authorization", "cseq")]
    headers.append(("CSeq", "2 CANCEL"))
    phone.send(f"CANCEL sip:1000@{HOST} SIP/2.0", headers)
    cancel = operator.receive(lambda m: m.start.startswith("CANCEL "))
    operator.reply(cancel, 200, "OK")
    operator.reply(incoming, 487, "Request Terminated")
    final = phone.receive(lambda m: m.code == 487)
    phone.transaction_ack(request, final)
    print("PASS: phone-to-operator routing, caller ID, early-call CANCEL", flush=True)


if __name__ == "__main__":
    run()
