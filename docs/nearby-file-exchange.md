# Nearby files in private chats

Both phones need compatible BitChat builds. For iPhone ↔ Android transfers,
connect them to the same local Wi-Fi network and enable Bluetooth. Internet
access is optional. Keep BitChat open during the exchange.

1. Open the peer's private chat and choose **Send nearby file**.
2. Select a file in the system picker. The recipient sees its name and size
   and can accept or decline.
3. After the transfer verifies, the recipient chooses a save location. The
   sender's receipt confirms verification on the other phone.

Offers and receipts use the private Noise session. LocalSwarm advertises a
generic protected share, and the receiver checks the swarm ID, manifest layout,
and size against the offer. The recipient verifies every encryption record
before export. The file name, keys, and share code travel inside the private
chat control frames. The LAN advertisement exposes the swarm ID and encrypted
size. Original files and exported copies are managed by the system picker.

## Wire format

The phone client requires authenticated capability bit 11 on the current
Noise session. Private control payload `0x23` starts with version 1, a one-byte
kind (offer 1, accepted 2, cancel 3, received 4) and a 16-byte UUID. Only the
offer has a body. In order it contains two 64-byte lowercase hexadecimal
strings (swarm ID and share secret), a 32-byte key, an eight-byte big-endian
plaintext length, a one-byte UTF-8 filename length and the filename. The
plaintext limit is 4 GiB. The generic share is named `Nearby file` and
contains only `payload.bin`. Encrypted records cover up to 256 KiB each,
including one authenticated record for empty input. See
`NearbyFileProtocolTest` for the acceptance vector and envelope checks.

## Device checks

Run the same checks in each direction using synthetic files.

- Decline an offer. Check that retries do not reopen it.
- Accept and save an empty file and a file larger than one encryption record.
  Compare the saved bytes with the original.
- Start an exchange, interrupt Wi-Fi, and restore it. Confirm the transfer
  resumes or reports a failure and the recipient cannot save partial output.
- Interrupt Bluetooth just before verification. Confirm a receipt can arrive
  after the link recovers while both apps stay open.
- Switch conversations while the picker is open. Check the intended peer
  remains bound to the selection. Test cancellation and a failed export.
- Block the peer or use the app's panic wipe during a transfer. Check that the
  transfer ends and private staging files are removed.

## Adversarial review

| Scenario | Current behavior | Evidence |
| --- | --- | --- |
| A cached capability or an unrelated contact presents an offer | Android requires a capability proof from the Noise session that decrypted the control. Pending transfers are bound to the full peer identity and the offer UUID. | Source review and authenticated peer state tests. |
| A sender repeats an offer after a decline | Both clients remember recently seen offer IDs per peer and suppress duplicates. The bounded history is in memory. | Swift coordinator smoke test and source review. |
| DNS-SD presents the wrong swarm, manifest, or file size | The receiver checks the authenticated offer against a protected swarm and validates its manifest before staging the payload. The Android client tries other matching endpoints if a candidate fails. | Go loopback test rejects mismatched layouts before writing and verifies the matching payload. |
| A payload is truncated, altered, or delivered to the wrong recipient | The file envelope authenticates its header and every record. The verified output is the only file passed to export. | Swift and Kotlin tests, including corruption across both loopback directions. |
| Wi-Fi stalls or a control frame is lost | iOS keeps a running Wi-Fi transfer until the engine reports failure before trying its Bluetooth fallback. Both clients retry offers, acceptance, and verified receipts for bounded periods. | Source review. Radio interruption and reconnection need paired-device verification. |
| The user cancels, blocks the peer, or wipes the app | The clients cancel the operations and remove private staging files as outstanding I/O finishes. A copy saved through the file picker is managed by its destination. | Swift coordinator and Go cancellation tests. Android picker cancellation and panic during native I/O need device verification. |

Cross-platform data transfer uses the shared local network. Bluetooth-only
transfer requires two Apple BitChat clients. Both apps keep one nearby transfer
active at a time, and pending offers and unsaved transfers are session state.
An access point that isolates clients can block discovery or QUIC. A LAN
observer can see the protected swarm's identifier and encrypted size.

## Additional adversarial findings

- **High, fixed in source.** A sender could withdraw and replace an iOS offer
  while an earlier Accept action was pending. Android also used a sender-chosen
  identifier for delayed permission and picker callbacks. Both now check a
  locally generated operation ID. A Swift regression covers replacement by the
  same peer. Android permission and rotation behavior needs a device check.
- **Medium, partially mitigated.** Repeated unsolicited offers could block
  navigation on Android. The invitation is now nonmodal. Fresh IDs can still
  occupy the single pending slot. Blocking the peer or declining frees it.
- **Medium, residual.** The sender starts a protected listener and sends the
  access secret in the offer. Acceptance gates the official receiving app's
  download. A modified recipient already has the credentials and can fetch
  without pressing Accept. Sending constitutes consent to disclose that file
  to that peer. Cancellation cannot revoke bytes already obtained.
- **Medium, residual.** A receipt represents a peer's claim of verification.
  It proves neither durable storage nor an honest recipient. A modified peer
  can acknowledge without downloading. Losing all receipts can leave the
  sender reporting a timeout even after successful export.
- **Privacy.** The Go engine can log endpoint, staging path, size and swarm
  metadata locally. Crash cleanup occurs at a later startup. An export provider
  can retain partial output if deletion fails. Never assume panic wipe can
  erase an exported file or a recipient's copy.
- **Build isolation.** The Android staging script checks the reviewed source
  digest. CI requires a read token for the pinned private engine repository. Only trusted workflows should receive access to private
  source. The release replica comparison and Apple app build remain unverified.

## Validation boundary

Swift and Kotlin production codecs were exercised in both directions with the
Go mobile transport on loopback for 0, 262144 and 2097165 bytes. The checks
covered control encoding, a rejected manifest, exact recovered bytes and
rejection after flipping the final authentication byte. This bypassed live
Noise routing, DNS-SD and Apple's Network.framework. Run the device checks
above before release, including a withdrawn offer followed immediately by a
different offer while the permission dialog is open.
