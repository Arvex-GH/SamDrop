#!/usr/bin/env python3
"""Independent AirDrop sender used to exercise the real SamDrop receiver over TLS.

It speaks the same wire format an Apple device does: binary plists for /Discover and /Ask,
and a cpio archive (raw, gzip or DVZip-framed) for /Upload. Passing this test means the
Java receiver interoperates with a separate implementation of the protocol.
"""

import gzip
import http.client
import os
import plistlib
import socket
import ssl
import sys
import zlib

HOST_CANDIDATES = ["127.0.0.1", "::1"]
checks = [0, 0]


def check(name, condition, detail=""):
    checks[0] += 1
    if condition:
        print(f"  ok   {name}")
    else:
        checks[1] += 1
        print(f"  FAIL {name} {detail}")


def plist_bytes(value):
    return plistlib.dumps(value, fmt=plistlib.FMT_BINARY)


def newc(files):
    out = bytearray()

    def header(ino, name_size, data_size, mode):
        fields = [ino, mode, 0, 0, 1, 0, data_size, 0, 0, 0, 0, name_size, 0]
        out.extend(b"070701")
        for f in fields:
            out.extend(b"%08x" % f)

    def pad_name(name_size):
        rem = (110 + name_size) % 4
        out.extend(b"\0" * ((4 - rem) % 4))

    for index, (name, data) in enumerate(files, start=1):
        raw = name.encode() + b"\0"
        header(index, len(raw), len(data), 0o100644)
        out.extend(raw)
        pad_name(len(raw))
        out.extend(data)
        out.extend(b"\0" * ((4 - len(data) % 4) % 4))

    trailer = b"TRAILER!!!\0"
    header(0, len(trailer), 0, 0)
    out.extend(trailer)
    pad_name(len(trailer))
    return bytes(out)


def dvzip(payload, chunk=4096):
    out = bytearray()
    for start in range(0, len(payload), chunk):
        piece = payload[start:start + chunk]
        compressed = zlib.compress(piece)
        out.extend(len(compressed).to_bytes(4, "big"))
        out.extend(compressed)
    return bytes(out)


def connect(port):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    last = None
    for host in HOST_CANDIDATES:
        try:
            conn = http.client.HTTPSConnection(host, port, context=context, timeout=15)
            conn.connect()
            return conn
        except OSError as exc:  # try the other address family
            last = exc
    raise SystemExit(f"could not connect to the receiver: {last}")


def post(port, path, body, headers, chunked=False):
    conn = connect(port)
    try:
        if chunked:
            pieces = [body[i:i + 8192] for i in range(0, len(body), 8192)]
            conn.request("POST", path, body=iter(pieces), headers=headers, encode_chunked=True)
        else:
            conn.request("POST", path, body=body, headers=headers)
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


def main():
    port = int(sys.argv[1])
    incoming = sys.argv[2] if len(sys.argv) > 2 else None
    expect_reject = "--reject" in sys.argv

    sender = {
        "SenderComputerName": "Bens iPhone",
        "SenderModelName": "iPhone16,1",
        "TransferVersion": 1,
        "DeviceSupportFlags": 0x2F,
        "SenderRecordData": b"\x30\x82\x01\x0a\x02\x01\x01",
        "Platform": "iOS",
    }

    print("[client] /Discover")
    status, body = post(port, "/Discover", plist_bytes(sender),
                        {"Content-Type": "application/octet-stream"})
    check("Discover returns 200", status == 200, f"got {status}")
    if status == 200:
        answer = plistlib.loads(body)
        check("receiver name is the fake iPhone", answer.get("ReceiverComputerName") == "iPhone", answer)
        check("receiver model is an Apple model", answer.get("ReceiverModelName") == "iPhone16,1", answer)
        check("media capabilities present", b"Version" in answer.get("ReceiverMediaCapabilities", b""), answer)
    else:
        answer = {}

    print("[client] /Ask")
    ask = {
        "SenderComputerName": "Bens iPhone",
        "SenderModelName": "iPhone16,1",
        "Files": [
            {"FileName": "IMG_4821.JPG", "FileType": "public.jpeg", "FileBomPath": "./IMG_4821.JPG",
             "FileIsDirectory": False},
            {"FileName": "IMG_4822.HEIC", "FileType": "public.heic", "FileBomPath": "./IMG_4822.HEIC",
             "FileIsDirectory": False},
        ],
        "TotalBytes": 1234,
    }
    status, body = post(port, "/Ask", plist_bytes(ask), {"Content-Type": "application/octet-stream"})
    if expect_reject:
        check("Ask is declined with 403", status == 403, f"got {status}")
        print(f"[client] {checks[0] - checks[1]}/{checks[0]} checks passed")
        return 0 if checks[1] == 0 else 1
    check("Ask accepted with 200", status == 200, f"got {status}")
    if status == 200:
        reply = plistlib.loads(body)
        check("Ask reply names the receiver", reply.get("ReceiverComputerName") == "iPhone", reply)

    files = [
        ("IMG_4821.JPG", b"JPEGDATA" + bytes(range(256)) * 4),
        ("notes.txt", b"hello from the python sender\n"),
    ]
    archive = newc(files)

    print("[client] /Upload raw cpio (chunked)")
    status, _ = post(port, "/Upload", archive,
                     {"Content-Type": "application/x-cpio"}, chunked=True)
    check("raw cpio upload accepted", status == 200, f"got {status}")

    print("[client] /Upload gzip cpio (content-length)")
    status, _ = post(port, "/Upload", gzip.compress(newc([("gzipped.txt", b"gzip payload" * 50)])),
                     {"Content-Type": "application/x-dvzip"})
    check("gzip upload accepted", status == 200, f"got {status}")

    print("[client] /Upload DVZip framed cpio (chunked)")
    status, _ = post(port, "/Upload", dvzip(newc([("dvzip.bin", os.urandom(9000))])),
                     {"Content-Type": "application/x-dvzip"}, chunked=True)
    check("DVZip upload accepted", status == 200, f"got {status}")

    print("[client] /Ask + /Upload on the SAME TLS connection (what sharingd does)")
    conn = connect(port)
    try:
        conn.request("POST", "/Ask", body=plist_bytes(ask),
                     headers={"Content-Type": "application/octet-stream"})
        response = conn.getresponse()
        same_status = response.status
        response.read()
        check("same-connection Ask accepted", same_status == 200, f"got {same_status}")

        same_archive = newc([("same-session.txt", b"ask and upload share one TLS session")])
        pieces = [same_archive[i:i + 4096] for i in range(0, len(same_archive), 4096)]
        conn.request("POST", "/Upload", body=iter(pieces),
                     headers={"Content-Type": "application/x-cpio"}, encode_chunked=True)
        response = conn.getresponse()
        check("same-connection Upload accepted", response.status == 200, f"got {response.status}")
        response.read()
    finally:
        conn.close()

    if incoming:
        names = sorted(os.listdir(incoming))
        check("same-session file landed", "same-session.txt" in names, names)
        check("first file landed", "IMG_4821.JPG" in names, names)
        check("second file landed", "notes.txt" in names, names)
        check("gzip file landed", "gzipped.txt" in names, names)
        check("dvzip file landed", "dvzip.bin" in names, names)
        size = os.path.getsize(os.path.join(incoming, "IMG_4821.JPG"))
        check("file content size matches", size == len(files[0][1]), f"{size} != {len(files[0][1])}")
        if "gzipped.txt" in names:
            check("gzip payload intact",
                  open(os.path.join(incoming, "gzipped.txt"), "rb").read() == b"gzip payload" * 50)

    print(f"[client] {checks[0] - checks[1]}/{checks[0]} checks passed")
    return 0 if checks[1] == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
