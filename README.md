# SamDrop

**An AirDrop receiver for Android that introduces itself as an iPhone.**

SamDrop runs an AirDrop endpoint on your Samsung phone — the same protocol stack `sharingd` speaks on
port 8770: Bonjour advertisement of `_airdrop._tcp`, a TLS listener with a device-generated
certificate, binary-plist `/Discover` and `/Ask` handling, and `/Upload` decoding for CPIO, gzip and
DVZip bodies. Files land in `Download/SamDrop` and in the app.

> **Read this before installing.** The app does everything it can from userspace, but it cannot
> create Apple's **AWDL** radio link — that is firmware-level, and there is no public API for it on
> Android. So an iPhone will only find SamDrop when it browses Bonjour over ordinary Wi-Fi, which
> modern iOS does not do for AirDrop. See [docs/LIMITATIONS.md](docs/LIMITATIONS.md) for the
> unvarnished version, and use the built-in browser fallback if you just want files off the iPhone.

---

## What it actually does

| Layer | Implementation |
| --- | --- |
| Discovery | `NsdManager` advertises `_airdrop._tcp` with an AirDrop TXT record (`flags`, `pk`, `phash`, `nh`, `ov`, `at`) and a per-session UUID hostname on API 34+ |
| Identity | Advertises a name and an Apple model string (`iPhone16,1` by default), returns them in `/Discover` |
| Transport | TLS 1.2/1.3 on port 8770 (falls back to 8771-8774), self-signed 2048-bit RSA certificate generated on-device, no client certificate — exactly how AirDrop peers authenticate |
| Protocol | `POST /Discover`, `POST /Ask` (with a consent prompt), `POST /Upload`; binary plist (`bplist00`) bodies; keep-alive connections; `Expect: 100-continue` |
| Files | `newc` CPIO extraction, streaming, with gzip and DVZip (Apple's 4-byte-length chunked deflate) support; paths sanitised, no traversal |
| Fallback | A local web page so an iPhone can push files over plain Wi-Fi when discovery fails |

## Install

Grab `SamDrop-1.0.0.apk` from the [Releases](../../releases) page and install it on the phone
(Android 10 / API 29 or newer — Samsung One UI is fine). You will be asked for notification
permission, which the consent prompt uses.

## Using it

1. Open SamDrop. The switch is already on; the card shows **Discoverable**, the model string it
   claims, and the port.
2. Keep both devices on the same Wi-Fi network.
3. On the Apple device, choose SamDrop in the share sheet. Accept the prompt on the phone.
4. Received files appear in the list and in `Download/SamDrop`.

If the Apple device never lists SamDrop, use **Browser fallback**: the card shows a URL such as
`http://192.168.1.42:8080`. Open it in Safari on the iPhone and push the photos from there. That path
needs no Apple-specific protocol and reliably works.

The identity card lets you change the advertised name and model string; the receiver restarts with
the new identity. The console card at the bottom is a live protocol log — it is the fastest way to
see whether a peer reached `/Discover` or `/Ask`.

## Building

The repository builds without Gradle, using nothing but the Android SDK command-line tools:

```bash
export ANDROID_JAR=$ANDROID_HOME/platforms/android-34/android.jar
export BUILD_TOOLS=$ANDROID_HOME/build-tools/34.0.0
bash tools/build-apk.sh
# -> dist/SamDrop-1.0.0.apk (aapt2 -> javac -> d8 -> zipalign -> apksigner)
```

See [docs/BUILDING.md](docs/BUILDING.md) for details, signing keys and CI.

## Testing

Two independent test layers, both runnable without a device:

```bash
bash tools/test-protocol.sh   # 41 checks: bplist codec, CPIO, gzip/DVZip, DER certificate
bash tools/interop-test.sh    # 23 checks: real TLS receiver vs. an independent Python sender
```

The interop suite starts the production `AirDropServer` + `AirDropEndpoint` on the JVM and drives it
with a Python client that speaks the AirDrop wire format (`/Discover` → `/Ask` → `/Upload`, including
Ask+Upload on one TLS session, chunked and fixed-length bodies, raw/gzip/DVZip archives, and a
declined consent returning `403`). Golden plists are cross-checked against Python's `plistlib` in
both directions.

## Privacy

* The TLS key pair is generated on the phone, per launch, and never leaves it.
* No analytics, no network calls of its own, no permissions beyond networking, the foreground
  service, and notifications.
* Received files stay in app storage plus your own `Download/SamDrop` folder.

## Known limits

* No AWDL, therefore no iPhone-to-Samsung AirDrop discovery in practice (see
  [docs/LIMITATIONS.md](docs/LIMITATIONS.md)).
* Contacts-Only mode will not work: that requires an Apple-signed identity certificate.
* u1/UWB proximity ("hold the phones together") is not reproducible in software.

## License

MIT — see [LICENSE](LICENSE).
