# Why an iPhone will probably not see this phone (and what does work)

This document is deliberately blunt. The app is real, the protocol is real, but one part of AirDrop
is out of reach from an unrooted Android app.

## The three layers of AirDrop

1. **BLE advertising.** A device that is "receiving" broadcasts a small BLE payload
   (Apple manufacturer ID `0x004C`, type `0x05`) derived from a hash of the owner's identity.
2. **AWDL** (Apple Wireless Direct Link). Once two devices recognise each other, they form Apple's
   proprietary peer-to-peer Wi-Fi network on a virtual `awdl0` interface and use IPv6 link-local
   addresses. All discovery (`_airdrop._tcp`) and all transfer traffic happens there.
3. **sharingd's HTTP API** over TLS on port 8770: `/Discover`, `/Ask`, `/Upload`.

Layers 1 and 3 can be implemented in userspace; layer 2 cannot. AWDL requires the Wi-Fi firmware to
schedule time slots on a specific channel and to run the AWDL state machine. That exists on Apple's
chipsets and, in recent hardware, on some Android phones through Google's own deal with Apple
(Quick Share's AirDrop compatibility). It is not exposed to third-party apps, and no amount of
socket programming substitutes for it.

## What that means in practice

| Sender | Result |
| --- | --- |
| iPhone, AirDrop set to *Everyone* | Normally discovers peers only over AWDL/LAN-via-AWDL. Expect **not** to see SamDrop. Occasionally works when iOS browses Bonjour over infrastructure Wi-Fi, so it is worth one try. |
| Mac, AirDrop *Everyone* | Works if Bonjour is allowed on all interfaces: `defaults write com.apple.NetworkBrowser BrowseAllInterfaces -bool true` then `killall Finder sharingd`. Without that, macOS also restricts AirDrop to AWDL. |
| Any OpenDrop-style peer, Raspberry Pi, Linux box | Works. It is a normal AirDrop receiver on the LAN. |
| Browser (Safari, Chrome) | **Always works** via the built-in fallback page. |

## What is certainly not possible

* **"Hold the phone against the iPhone and it transfers."** That is UWB/U1 ranging plus AWDL
  hand-off. Software cannot emulate the radio.
* **Contacts Only.** The sender validates an Apple-issued identity certificate chain; a self-signed
  certificate is rejected by design.
* **Appearing in the iOS share sheet as a Mac.** Even when discovery succeeds, the sender decides
  what to display based on the certificate and the plist model string; a self-signed peer is shown as
  an unknown device.

## So why build it?

Because the receive path is genuinely useful when discovery works: a Mac on the same LAN with
`BrowseAllInterfaces` enabled, a Linux/OWL box, another copy of this app, or any future Android
phone whose firmware exposes AWDL-compatible discovery. And because the fallback page is a
legitimate, dependency-free way to get photos off an iPhone — which is usually the actual goal.

## Legal / ethical note

AirDrop interoperability has been documented publicly for years (OpenDrop, OWL, and more recent
clean-room implementations). SamDrop only receives files and only from senders who deliberately
select it; it never advertises itself as a different person's device, never impersonates an Apple ID,
and asks for consent before accepting an upload.
