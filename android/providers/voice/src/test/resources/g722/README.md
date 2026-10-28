# G.722 packet-decoding reference

These synthetic tones contain no recorded speech. FFmpeg 9.0.1 independently
encoded 20 ms each of 500, 1500 and 2500 Hz at 16 kHz, then decoded the complete
stream to PCM16 little-endian. Tests retain several decoded packets before
reading them, and repartition the same stream into different packet durations.
Both paths must preserve the complete reference PCM without stale trailing data.

Reproduce from this directory:

```sh
ffmpeg -nostdin -v error -y -f lavfi \
  -i 'aevalsrc=0.25*sin(2*PI*if(lt(t\,0.02)\,500\,if(lt(t\,0.04)\,1500\,2500))*t):s=16000:d=0.06' \
  -c:a g722 -f g722 three-tones.g722
ffmpeg -nostdin -v error -y -f g722 -i three-tones.g722 \
  -c:a pcm_s16le -f s16le three-tones.pcm
```

The encoded fixture is 480 bytes and the reference PCM is 1,920 bytes.
