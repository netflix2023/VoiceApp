import argparse
import asyncio
import json
import math
import queue
import struct
import time
import wave
from pathlib import Path

import websockets

from voice.protocol import (
    BYTES_PER_SAMPLE,
    CHANNELS,
    FRAME_BYTES,
    FRAME_MS,
    FRAME_SAMPLES,
    SAMPLE_RATE,
)


def read_wav_chunks(wav_path: Path) -> list[bytes]:
    """Read a 16 kHz mono 16-bit WAV file into exact 1,024-byte (32 ms) PCM frames."""
    with wave.open(str(wav_path), "rb") as wf:
        if wf.getframerate() != SAMPLE_RATE:
            raise ValueError(f"Expected {SAMPLE_RATE} Hz WAV, got {wf.getframerate()} Hz")
        if wf.getnchannels() != CHANNELS:
            raise ValueError(f"Expected {CHANNELS} channel WAV, got {wf.getnchannels()}")
        if wf.getsampwidth() != BYTES_PER_SAMPLE:
            raise ValueError(f"Expected 16-bit PCM WAV, got {wf.getsampwidth() * 8}-bit")
        raw = wf.readframes(wf.getnframes())

    chunks: list[bytes] = []
    for offset in range(0, len(raw), FRAME_BYTES):
        chunk = raw[offset : offset + FRAME_BYTES]
        if len(chunk) < FRAME_BYTES:
            chunk = chunk + b"\x00" * (FRAME_BYTES - len(chunk))
        chunks.append(chunk)
    return chunks


def write_wav_pcm(out_path: Path, pcm_data: bytes) -> None:
    """Save 16 kHz mono 16-bit PCM bytes to a WAV file."""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_path), "wb") as wf:
        wf.setnchannels(CHANNELS)
        wf.setsampwidth(BYTES_PER_SAMPLE)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm_data)


def make_barge_in_burst(freq_hz: float = 520.0) -> bytes:
    """Generate one synthetic 32 ms speech burst PCM frame for barge-in testing."""
    samples = [
        int(14000 * math.sin(2.0 * math.pi * freq_hz * i / SAMPLE_RATE))
        for i in range(FRAME_SAMPLES)
    ]
    return struct.pack(f"<{FRAME_SAMPLES}h", *samples)


def _connect_headers(token: str | None) -> dict[str, str]:
    if not token:
        return {}
    return {"Authorization": f"Bearer {token}"}


async def run_loopback(
    wav_path: Path,
    url: str,
    barge_in_ms: int | None,
    voice_id: str,
    out_path: Path,
    timeout_secs: float = 5.0,
    token: str | None = None,
) -> dict[str, object]:
    """Stream WAV frames to /ws/voice, capture TTS PCM + events, and optionally barge in."""
    chunks = read_wav_chunks(wav_path)
    received_pcm = bytearray()
    events: list[dict[str, object]] = []
    first_tts_at: float | None = None
    barge_in_sent = False
    clear_audio_seen = False

    start_ts = time.perf_counter()

    async with websockets.connect(
        url,
        additional_headers=_connect_headers(token),
        open_timeout=60,
    ) as ws:
        await ws.send(
            json.dumps(
                {
                    "type": "WAKE_TRIGGERED",
                    "id": "loopback-wake",
                    "payload": {"voice_id": voice_id, "mode": "conversation"},
                }
            )
        )
        print(f"[tx] WAKE_TRIGGERED (voice={voice_id})")

        async def receiver() -> None:
            nonlocal first_tts_at, barge_in_sent, clear_audio_seen
            while True:
                try:
                    msg = await asyncio.wait_for(ws.recv(), timeout=timeout_secs)
                except (asyncio.TimeoutError, websockets.ConnectionClosed):
                    break

                if isinstance(msg, bytes):
                    if first_tts_at is None:
                        first_tts_at = time.perf_counter()
                        ttfb_ms = (first_tts_at - start_ts) * 1000.0
                        print(f"[rx] first TTS audio ({len(msg)} B) @ {ttfb_ms:.1f} ms")
                    received_pcm.extend(msg)
                    if (
                        barge_in_ms is not None
                        and not barge_in_sent
                        and (time.perf_counter() - first_tts_at) * 1000.0 >= barge_in_ms
                    ):
                        barge_in_sent = True
                        await ws.send(
                            json.dumps({"type": "BARGE_IN", "id": "loopback-barge"})
                        )
                        await ws.send(make_barge_in_burst())
                        print(f"[tx] BARGE_IN + 32ms burst @ +{barge_in_ms} ms TTS")
                else:
                    parsed = json.loads(msg)
                    events.append(parsed)
                    evt_type = parsed.get("type")
                    print(f"[rx] event={evt_type} payload={parsed.get('payload')}")
                    if evt_type in {"audio.stop", "CLEAR_AUDIO"}:
                        clear_audio_seen = True

        recv_task = asyncio.create_task(receiver())

        for chunk in chunks:
            await ws.send(chunk)
            await asyncio.sleep(FRAME_MS / 1000.0)
        print(f"[tx] streamed {len(chunks)} PCM frames ({len(chunks) * FRAME_MS} ms)")

        await ws.send(json.dumps({"type": "END_OF_UTTERANCE", "id": "loopback-eou"}))
        print("[tx] END_OF_UTTERANCE")

        await asyncio.sleep(min(timeout_secs, 3.0))
        await ws.send(json.dumps({"type": "SESSION_END", "id": "loopback-end"}))
        await recv_task

    write_wav_pcm(out_path, bytes(received_pcm))
    elapsed_ms = (time.perf_counter() - start_ts) * 1000.0
    summary: dict[str, object] = {
        "frames_sent": len(chunks),
        "tts_bytes_received": len(received_pcm),
        "events_received": len(events),
        "barge_in_sent": barge_in_sent,
        "clear_audio_seen": clear_audio_seen,
        "elapsed_ms": round(elapsed_ms, 1),
        "out_wav": str(out_path),
    }
    print(f"[summary] {summary}")
    return summary


async def run_live_mic(
    url: str,
    voice_id: str,
    token: str | None = None,
) -> None:
    """Capture 16 kHz mono PCM from local microphone and play TTS audio to speakers."""
    import sounddevice as sd

    mic_queue: queue.Queue[bytes] = queue.Queue()
    playback_buffer = bytearray()

    def on_mic(indata: bytes, _frames: int, _time_info: object, status: object) -> None:
        if status:
            print(f"[mic] {status}")
        mic_queue.put(bytes(indata))

    def on_speaker(outdata: bytearray, frames: int, _time_info: object, _status: object) -> None:
        needed = frames * BYTES_PER_SAMPLE
        available = len(playback_buffer)
        if available >= needed:
            outdata[:] = playback_buffer[:needed]
            del playback_buffer[:needed]
        else:
            outdata[:available] = playback_buffer
            outdata[available:] = b"\x00" * (needed - available)
            playback_buffer.clear()

    async with websockets.connect(
        url,
        additional_headers=_connect_headers(token),
        open_timeout=60,
    ) as ws:
        await ws.send(
            json.dumps(
                {
                    "type": "WAKE_TRIGGERED",
                    "id": "live-mic-wake",
                    "payload": {"voice_id": voice_id, "mode": "conversation"},
                }
            )
        )
        print(f"[live-mic] connected to {url} (voice={voice_id}). Speak now; Ctrl+C to quit.")

        with (
            sd.RawInputStream(
                samplerate=SAMPLE_RATE,
                blocksize=FRAME_SAMPLES,
                channels=CHANNELS,
                dtype="int16",
                callback=on_mic,
            ),
            sd.RawOutputStream(
                samplerate=SAMPLE_RATE,
                blocksize=FRAME_SAMPLES,
                channels=CHANNELS,
                dtype="int16",
                callback=on_speaker,
            ),
        ):
            async def sender() -> None:
                while True:
                    chunk = await asyncio.to_thread(mic_queue.get)
                    await ws.send(chunk)

            async def receiver() -> None:
                async for msg in ws:
                    if isinstance(msg, bytes):
                        playback_buffer.extend(msg)
                    else:
                        parsed = json.loads(msg)
                        evt_type = parsed.get("type")
                        print(f"[rx] event={evt_type} payload={parsed.get('payload')}")
                        if evt_type in {"audio.stop", "CLEAR_AUDIO"}:
                            playback_buffer.clear()

            await asyncio.gather(sender(), receiver())


def main() -> None:
    parser = argparse.ArgumentParser(
        description="VoiceApp Phase 2 WAV loopback & live-mic CLI"
    )
    parser.add_argument("--wav", type=Path, help="Input 16kHz mono WAV (unless --live-mic)")
    parser.add_argument(
        "--live-mic",
        action="store_true",
        help="Stream live PC microphone input and play TTS output to speakers",
    )
    parser.add_argument(
        "--url", default="ws://127.0.0.1:8000/ws/voice", help="WebSocket endpoint URL"
    )
    parser.add_argument("--token", default=None, help="Optional VOICEAPP_TOKEN bearer secret")
    parser.add_argument(
        "--barge-in-ms",
        type=int,
        default=800,
        help="Inject synthetic barge-in N ms after first TTS chunk (-1 to disable)",
    )
    parser.add_argument("--voice", default="assistant", help="Voice profile ID")
    parser.add_argument(
        "--out", default=Path(".tmp/out.wav"), type=Path, help="Output WAV path"
    )
    args = parser.parse_args()

    if args.live_mic:
        try:
            asyncio.run(run_live_mic(url=args.url, voice_id=args.voice, token=args.token))
        except KeyboardInterrupt:
            print("\n[live-mic] stopped.")
        return

    if args.wav is None:
        parser.error("either --wav or --live-mic is required")

    barge_ms = None if args.barge_in_ms < 0 else args.barge_in_ms
    asyncio.run(
        run_loopback(
            wav_path=args.wav,
            url=args.url,
            barge_in_ms=barge_ms,
            voice_id=args.voice,
            out_path=args.out,
            token=args.token,
        )
    )


if __name__ == "__main__":
    main()
