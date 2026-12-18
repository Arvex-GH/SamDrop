"""Generates golden binary-plist fixtures with Python's plistlib (an independent, well-tested
implementation) and verifies the plist that the Java writer produces. Used by test-protocol.sh."""

import json
import plistlib
import sys


def make_fixtures(directory):
    discover = {
        "SenderComputerName": "Bens iPhone",
        "SenderModelName": "iPhone16,1",
        "SenderID": "8A1B2C3D-0000-4000-8000-ABCDEF012345",
        "TransferVersion": 1,
        "DeviceSupportFlags": 0x2F,
        "SenderRecordData": b"\x30\x82\x01\x0a\x02\x01\x01hello",
        "Platform": "iOS",
        "SupportedFormats": ["public.jpeg", "public.heic", "public.mpeg-4"],
        "Nested": {"Deep": {"Deeper": [1, 2, 3, True, False]}},
        "Unicode": "Ünïcode — 名前",
    }
    with open(f"{directory}/discover.plist", "wb") as fh:
        plistlib.dump(discover, fh, fmt=plistlib.FMT_BINARY)

    ask = {
        "SenderComputerName": "Bens iPhone",
        "SenderModelName": "iPhone16,1",
        "FileIcon": b"\x89PNG\r\n\x1a\nfake",
        "Files": [
            {"FileName": "IMG_4821.HEIC", "FileType": "public.heic", "FileBomPath": "./IMG_4821.HEIC",
             "FileIsDirectory": False, "ConvertMediaFormats": 0},
            {"FileName": "IMG_4822.JPG", "FileType": "public.jpeg", "FileBomPath": "./IMG_4822.JPG",
             "FileIsDirectory": False, "ConvertMediaFormats": 0},
        ],
        "Items": [
            {"FileName": "IMG_4821.HEIC", "FileType": "public.heic"},
            {"FileName": "IMG_4822.JPG", "FileType": "public.jpeg"},
        ],
        "TotalBytes": 5242880,
    }
    with open(f"{directory}/ask.plist", "wb") as fh:
        plistlib.dump(ask, fh, fmt=plistlib.FMT_BINARY)

    with open(f"{directory}/expected.json", "w") as fh:
        json.dump({"files": [f["FileName"] for f in ask["Files"]],
                   "sender": ask["SenderComputerName"],
                   "unicode": discover["Unicode"]}, fh)


def check_java_output(path):
    with open(path, "rb") as fh:
        data = plistlib.load(fh)
    assert data["ReceiverComputerName"] == "iPhone", data
    assert data["ReceiverModelName"] == "iPhone16,1", data
    assert data["ReceiverMediaCapabilities"] == b'{"Version":1}', data
    assert data["Version"] == 7 and data["Ok"] is True and data["Ratio"] == 0.25, data
    assert data["List"] == ["a", "b", "c"], data
    assert data["Unicode"] == "Grüße 日本", data
    assert data["Blob"] == b"\x00\x01\x02\xff", data
    print("[python] java-written plist parses correctly with plistlib")


if __name__ == "__main__":
    if sys.argv[1] == "fixtures":
        make_fixtures(sys.argv[2])
    elif sys.argv[1] == "check":
        check_java_output(sys.argv[2])
