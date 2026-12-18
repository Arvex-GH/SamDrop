# What SamDrop speaks

A short map of the implementation, file by file, so the next person can pick it up.

## Discovery

`airdrop/MdnsAdvertiser.java` registers a DNS-SD service:

```
service type : _airdrop._tcp
service name : <random 16-hex>            (per session, like Apple's ephemeral IDs)
hostname     : <random uuid>.local        (API 34+, set reflectively; ignored otherwise)
port         : 8770, or 8771..8774 if the port is taken
TXT          : flags=0x3f9 v=1 pk=<hex> phash=<hex> nh=<hex> ov=1 at=<hex>
```

`flags` is the AirDrop capability bitmask. macOS advertises `0x3fb`; SamDrop advertises `0x3f9`,
i.e. the same flags minus DVZip (`0x02`). Advertising DVZip would tell senders to use Apple's
chunked container, and while SamDrop *can* decode it, plain gzip is the more robust path. Senders
skip receivers that do not set `0x80` (discover), so that bit stays on. `pk`, `phash`, `nh` and `at`
are SHA-256-derived hashes of the fake identity; they exist because peers expect the keys to be
present.

## Transport

`airdrop/AirDropServer.java` accepts TLS connections on a `SSLServerSocket`:

* certificate: generated per launch by `proto/SelfSignedCert.java` — 2048-bit RSA, SHA-256,
  subject `C=US, O=Apple Inc., OU=AirDrop, CN=<advertised name>`, extensions `basicConstraints`,
  `keyUsage`, `extKeyUsage`, `subjectAltName` and Apple's AirDrop marker
  `1.2.840.113635.100.6.1.19`. DER is encoded by hand; no BouncyCastle.
* no client certificate is requested (AirDrop peers do not authenticate at TLS level).
* TLS 1.2 and 1.3 only.
* each accepted socket serves up to four keep-alive requests, which is what `/Discover` → `/Ask` →
  `/Upload` needs.

## Endpoints

`airdrop/AirDropEndpoint.java` implements the receive side.

### `POST /Discover`

Request body: binary plist, typically `SenderComputerName`, `SenderModelName`, `SenderRecordData`,
`DeviceSupportFlags`, `TransferVersion`. The body is parsed for the console/notification text.

Response: binary plist with

```
ReceiverComputerName   : "iPhone" (the advertised name)
ReceiverModelName      : "iPhone16,1"
ReceiverMediaCapabilities : {"Version":1}  (no codecs advertised -> senders pick JPEG/H.264)
```

Advertising no media capabilities is intentional: with HEIF/HEVC support claimed, an iPhone would
send formats that Android cannot necessarily display.

### `POST /Ask`

Request body: binary plist with `Files` (each `FileName`, `FileType`, `FileBomPath`) and
`SenderComputerName`. The endpoint blocks the connection, shows a consent prompt (in-app dialog and
a notification with Accept/Decline), and waits up to 90 s.

* accepted → `200` with the same receiver plist, and the connection is marked as consented;
* declined or timed out → `403`.

### `POST /Upload`

Body: an archive, either `Content-Length` framed or chunked. `proto/UploadStream.java` sniffs the
first bytes and picks a decoder:

| First bytes | Encoding |
| --- | --- |
| `1f 8b` | gzip |
| `070701` | raw newc CPIO |
| anything else | DVZip: `[uint32be len][deflate chunk]` repeated |

`proto/Cpio.java` streams entries out: 110-byte header, NUL-padded name (padded so that
`110 + namesize` is 4-byte aligned), 4-byte aligned data, `TRAILER!!!` terminator. Directories are
created, symlinks/devices are skipped, absolute paths are made relative and any entry containing
`..` is dropped. Each file is written straight to disk through a `Sink`, so memory use is constant
regardless of file size.

Files are then registered in `store/TransferStore.java`, which copies them into
`Download/SamDrop` via MediaStore and indexes them for the UI.

## Wire format notes

* Binary plists (`bplist00`) are implemented from scratch in `plist/BinaryPlist.java` — reader and
  writer, with bounded recursion, bounds checks and an object table that deduplicates strings.
* HTTP/1.1 parsing (`net/Http.java`) is intentionally small: request line, headers, fixed-length and
  chunked bodies, `100 Continue`, keep-alive.

## Tests

| Suite | What it proves |
| --- | --- |
| `tools/test-protocol.sh` | bplist round-trip and parsing of `plistlib`-generated fixtures; Java-written plists re-read by `plistlib`; CPIO extraction and path-traversal rejection; gzip and DVZip decoding; certificate generation, signature verification and Apple OID presence |
| `tools/interop-test.sh` | the production TLS server and endpoint, driven by an independent Python sender: Discover/Ask/Upload over one session, separate sessions, chunked + fixed-length bodies, three archive encodings, and a declined Ask |
