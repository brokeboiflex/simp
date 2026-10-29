SIP, SRTP, RTP framing, codecs and DTMF are adapted from
https://github.com/pulpoff/gsm2sip at `378cdce2faf1f9881888428570e8c0626ee3fd6f` (MIT).

The root/Magisk audio engine and SMS/UI code are not included. SIMP implements
its own Shizuku broker, call lifecycle and media bridge. Package names and user
agent are changed. See LICENSE.gsm2sip for the complete attribution.

SIMP also keeps RTP CSRC/extension headers clear under SRTP as required by
RFC 3711, rejects malformed header lengths, and tests against the independent
libSRTP AES-CM/HMAC-SHA1 vector. SIP re-INVITE answers reuse the allocated
media port and key; PBX direct media and mid-call codec/key changes are unsupported.

G.722 byte decoding returns a separate array of the exact decoded length for
each packet. The upstream reusable array could overwrite audio retained by
SIMP's asynchronous playback queue and retain stale samples after shorter
packets. Packet ownership and varying durations are checked against independent
FFmpeg-generated PCM fixtures.

The SIP receive loop waits for the monitor to rebuild a dropped TLS stream
instead of exiting. Upstream it exited while the network was down, so
registration never recovered after the network returned.

SDP answers list only offered formats under the offer's payload numbers
(RFC 3264 §6.1). Upstream always answered `9 8 0 101`, so a PBX offering
telephone-event as another number sent DTMF that the phone discarded.

The MIT notice is also bundled in voice APKs at `assets/licenses/gsm2sip.txt`.
