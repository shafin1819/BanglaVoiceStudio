"""
Bangla Voice Studio - Colab AI backend (FastAPI + cloudflared tunnel).

Run in Colab (GPU runtime):  !python colab_server.py
It prints a public https://*.trycloudflare.com URL - paste it into the Android app.

Voice pipeline (no XTTS, no Hindi transliteration)
  1. facebook/mms-tts-ben (Hugging Face transformers VitsModel) speaks the Bengali text natively.
  2. OpenVoice V2 ToneColorConverter re-voices that speech with the timbre of the saved reference voice.

Honest limits
- OpenVoice V2 transfers TIMBRE only. MMS-TTS has no emotion or speaker conditioning, so the
  [excited] [shocked] [sad] [angry] [serious] tags are approximated per segment with speaking rate,
  VITS sampling noise, pitch and gain. The emotion in your reference recordings is not copied.
- mms-tts-ben reads Bengali script. Romanized Banglish is converted to Bengali script with a rule-based
  ITRANS mapping, which is approximate: write Bengali script when pronunciation matters.
- The tokenizer drops characters outside its vocabulary (digits, most symbols).
- facebook/mms-tts-* models are CC-BY-NC 4.0 (non-commercial).
- Cloudflare quick tunnels cut requests at ~100s, so all heavy work runs as polled background jobs.
"""
import json
import math
import os
import platform
import re
import shutil
import subprocess
import tempfile
import threading
import traceback
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import List

import numpy as np
import soundfile as sf
from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from indic_transliteration import sanscript
from indic_transliteration.sanscript import transliterate
from pydantic import BaseModel
from scipy.signal import resample_poly

BASE = Path(os.environ.get("BVS_DATA", "/content/bvs_data" if Path("/content").exists() else "./bvs_data"))
VOICES = BASE / "voices"
WORK = BASE / "work"
JOBS_DIR = BASE / "jobs"
MODELS = BASE / "openvoice"
for _p in (VOICES, WORK, JOBS_DIR, MODELS):
    _p.mkdir(parents=True, exist_ok=True)

MAX_VOICES = 20
MIN_SECONDS = 30.0
MAX_REF_SECONDS = 180
SR = 24000  # working sample rate of the whole pipeline
INDEX = VOICES / "index.json"
LOCK = threading.Lock()
MODEL_LOCK = threading.Lock()

MMS_REPO = {"bn": "facebook/mms-tts-ben", "en": "facebook/mms-tts-eng"}
OPENVOICE_REPO = "myshell-ai/OpenVoiceV2"
TAU = 0.3  # OpenVoice tone-color strength parameter (library default)

app = FastAPI(title="Bangla Voice Studio")
app.add_middleware(CORSMiddleware, allow_origins=["*"], allow_methods=["*"], allow_headers=["*"])


# ---------------------------------------------------------------- helpers
def run(cmd):
    p = subprocess.run([str(c) for c in cmd], capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError((p.stderr or p.stdout or "command failed")[-600:])
    return p.stdout


def to_wav(src, dst, sr=SR, ch=1):
    run(["ffmpeg", "-y", "-i", src, "-vn", "-ac", ch, "-ar", sr, "-c:a", "pcm_s16le", dst])


def duration_of(path):
    return float(run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path]).strip())


def ff_filter(wav, flt, sr=SR):
    with tempfile.TemporaryDirectory() as d:
        a = os.path.join(d, "a.wav")
        b = os.path.join(d, "b.wav")
        sf.write(a, wav, sr)
        run(["ffmpeg", "-y", "-i", a, "-af", flt, "-ar", sr, b])
        out, _ = sf.read(b, dtype="float32")
    if out.ndim > 1:
        out = out.mean(axis=1)
    return out.astype(np.float32)


def resample(y, src_sr, dst_sr):
    src_sr, dst_sr = int(src_sr), int(dst_sr)
    if src_sr == dst_sr:
        return y.astype(np.float32)
    g = math.gcd(src_sr, dst_sr)
    return resample_poly(y, dst_sr // g, src_sr // g).astype(np.float32)


def accuracy_for(sec):
    if sec < MIN_SECONDS:
        return 0
    return int(min(100, 55 + (sec - MIN_SECONDS) / 60.0 * 45))


def load_index():
    if INDEX.exists():
        try:
            return json.loads(INDEX.read_text("utf-8"))
        except Exception:
            return []
    return []


def save_index(items):
    INDEX.write_text(json.dumps(items, ensure_ascii=False, indent=1), "utf-8")


def voice_path(vid):
    p = VOICES / f"{vid}.wav"
    if not re.fullmatch(r"[0-9a-f]{10}", vid) or not p.exists():
        raise HTTPException(404, "Voice not found")
    return p


# ---------------------------------------------------------------- jobs
JOBS = {}
EXEC = ThreadPoolExecutor(max_workers=1)  # one GPU job at a time


def prog(jid, p, msg):
    JOBS[jid]["progress"] = float(p)
    JOBS[jid]["message"] = msg


def submit(fn, *args):
    jid = uuid.uuid4().hex[:12]
    JOBS[jid] = {"status": "queued", "progress": 0.0, "message": "Queued", "result": None, "file": None, "error": None}

    def runner():
        j = JOBS[jid]
        j["status"] = "running"
        try:
            fn(jid, *args)
            j["status"] = "done"
            j["progress"] = 1.0
            j["message"] = "Done"
        except Exception as e:
            traceback.print_exc()
            j["status"] = "error"
            j["error"] = (str(e) or e.__class__.__name__)[:500]

    EXEC.submit(runner)
    return jid


# ---------------------------------------------------------------- models
_mms = {}
_conv = None
_whisper = None
_demucs = None
SE_CACHE = {}  # voice id -> OpenVoice speaker embedding of the reference recording


def has_cuda():
    try:
        import torch
        return torch.cuda.is_available()
    except Exception:
        return False


def get_mms(lang):
    """facebook/mms-tts-ben (or -eng) as (tokenizer, VitsModel, device)."""
    repo = MMS_REPO[lang]
    with MODEL_LOCK:
        if repo not in _mms:
            from transformers import AutoTokenizer, VitsModel
            dev = "cuda" if has_cuda() else "cpu"
            tok = AutoTokenizer.from_pretrained(repo)
            model = VitsModel.from_pretrained(repo).to(dev).eval()
            _mms[repo] = (tok, model, dev)
    return _mms[repo]


def get_converter():
    """OpenVoice V2 ToneColorConverter (watermark disabled so the wavmark package is not needed)."""
    global _conv
    with MODEL_LOCK:
        if _conv is None:
            try:
                from huggingface_hub import hf_hub_download
                from openvoice.api import ToneColorConverter
            except ImportError as e:
                raise RuntimeError(
                    "OpenVoice V2 is not installed - run: pip install --no-deps "
                    f"git+https://github.com/myshell-ai/OpenVoice.git ({e})")
            cfg = hf_hub_download(OPENVOICE_REPO, "converter/config.json", local_dir=str(MODELS))
            ckpt = hf_hub_download(OPENVOICE_REPO, "converter/checkpoint.pth", local_dir=str(MODELS))
            conv = ToneColorConverter(cfg, device="cuda:0" if has_cuda() else "cpu", enable_watermark=False)
            conv.load_ckpt(ckpt)
            _conv = conv
    return _conv


def get_whisper():
    global _whisper
    with MODEL_LOCK:
        if _whisper is None:
            from faster_whisper import WhisperModel
            cuda = has_cuda()
            _whisper = WhisperModel(
                os.environ.get("WHISPER_MODEL", "medium"),
                device="cuda" if cuda else "cpu",
                compute_type="float16" if cuda else "int8",
            )
    return _whisper


def target_se(vid):
    if vid not in SE_CACHE:
        SE_CACHE[vid] = get_converter().extract_se([str(voice_path(vid))])
    return SE_CACHE[vid]


def warm(lang):
    get_mms(lang)
    get_converter()


# ---------------------------------------------------------------- text / emotion
BENGALI_RE = re.compile(r"[\u0980-\u09FF]")
TAG_RE = re.compile(r"\[(excited|shocked|sad|angry|laugh|serious|neutral)\]", re.I)
LAUGH = {"en": "ha ha ha ha!", "bn": "হা হা হা হা!"}
# speed = MMS speaking-rate multiplier, noise = VITS sampling noise (more variation), pitch/gain = post shaping
EMO = {
    "neutral": dict(speed=1.00, noise=0.667, pitch=1.00, gain=1.00),
    "excited": dict(speed=1.15, noise=0.80, pitch=1.06, gain=1.10),
    "shocked": dict(speed=1.10, noise=0.85, pitch=1.10, gain=1.10),
    "sad": dict(speed=0.85, noise=0.50, pitch=0.94, gain=0.85),
    "angry": dict(speed=1.10, noise=0.80, pitch=0.95, gain=1.25),
    "serious": dict(speed=0.95, noise=0.50, pitch=0.97, gain=1.00),
    "laugh": dict(speed=1.20, noise=0.90, pitch=1.08, gain=1.10),
}


def prep_text(text, lang):
    """Bengali script passes through unchanged. Latin-script words (Banglish) -> Bengali script via ITRANS."""
    if lang == "en":
        return text
    out = []
    for tok in text.split():
        if BENGALI_RE.search(tok):
            out.append(tok)
        else:
            out.append(transliterate(tok.lower(), sanscript.ITRANS, sanscript.BENGALI))
    return " ".join(out)


def split_text(text, limit=220):
    """Sentence-sized pieces: VITS quality drops on very long inputs."""
    pieces = []
    for sent in re.split(r"(?<=[।.!?\n])\s*", text):
        s = sent.strip()
        while len(s) > limit:
            cut = s.rfind(" ", 0, limit)
            cut = cut if cut > 0 else limit
            pieces.append(s[:cut].strip())
            s = s[cut:].strip()
        if s:
            pieces.append(s)
    return pieces


def parse_emotions(text, lang):
    segs = []
    cur = "neutral"
    for i, tok in enumerate(TAG_RE.split(text)):
        if i % 2 == 1:
            tag = tok.lower()
            if tag == "laugh":
                segs.append(("laugh", LAUGH["en"] if lang == "en" else LAUGH["bn"]))
                cur = "neutral"
            else:
                cur = tag
        elif tok.strip():
            segs.append((cur, tok.strip()))
    return segs


def mms_speak(text, lang, speed, noise):
    """Native speech from MMS-TTS. Returns (float32 waveform or None if nothing speakable, sample rate)."""
    import torch
    tok, model, dev = get_mms(lang)
    model.speaking_rate = float(min(max(speed, 0.5), 2.0))
    model.noise_scale = float(min(max(noise, 0.2), 1.0))
    sr = int(model.config.sampling_rate)
    gap = np.zeros(int(0.15 * sr), dtype=np.float32)
    parts = []
    for piece in split_text(prep_text(text, lang)):
        enc = tok(piece, return_tensors="pt")
        if enc["input_ids"].shape[-1] == 0:
            continue
        enc = {k: v.to(dev) for k, v in enc.items()}
        with torch.no_grad():
            wav = model(**enc).waveform[0].float().cpu().numpy()
        if wav.size and np.all(np.isfinite(wav)):
            parts += [wav.astype(np.float32), gap]
    if not parts:
        return None, sr
    return np.concatenate(parts[:-1]), sr


def pitch_shift(w, p, sr):
    p = min(max(p, 0.6), 1.6)
    if abs(p - 1.0) < 0.01:
        return w
    return ff_filter(w, f"asetrate={int(sr * p)},aresample={sr},atempo={1.0 / p:.5f}", sr)


def clone_timbre(w, sr, vid):
    """OpenVoice V2: keep the content and prosody of w, swap in the timbre of the saved reference voice."""
    conv = get_converter()
    tgt = target_se(vid)
    with tempfile.TemporaryDirectory(dir=BASE) as d:
        src = os.path.join(d, "src.wav")
        sf.write(src, w, sr)
        src_se = conv.extract_se([src])
        out = conv.convert(audio_src_path=src, src_se=src_se, tgt_se=tgt, output_path=None, tau=TAU)
    out = np.nan_to_num(np.asarray(out, dtype=np.float32))
    return np.clip(resample(out, conv.hps.data.sampling_rate, SR), -1.0, 1.0)


def synth(text, vid, lang, speed, noise, pitch=1.0):
    """Bengali text -> MMS-TTS speech -> OpenVoice V2 timbre clone, at SR. None if nothing speakable."""
    w, sr = mms_speak(text, lang, speed, noise)
    if w is None:
        return None
    return clone_timbre(pitch_shift(w, pitch, sr), sr, vid)


# ---------------------------------------------------------------- voices API
@app.get("/health")
def health():
    return {"ok": True, "voices": len(load_index()), "max": MAX_VOICES, "gpu": has_cuda(),
            "engine": "mms-tts-ben + openvoice-v2"}


@app.get("/voices")
def list_voices():
    return load_index()


@app.post("/voices")
def add_voice(name: str = Form(...), denoise: bool = Form(False), files: List[UploadFile] = File(...)):
    with LOCK:
        if len(load_index()) >= MAX_VOICES:
            raise HTTPException(400, f"Voice vault full ({MAX_VOICES}/{MAX_VOICES}). Delete a voice first.")
    vid = uuid.uuid4().hex[:10]
    tmp = Path(tempfile.mkdtemp(dir=BASE))
    try:
        parts = []
        for i, f in enumerate(files):
            raw = tmp / f"raw{i}{Path(f.filename or 'a.bin').suffix or '.bin'}"
            with open(raw, "wb") as out:
                shutil.copyfileobj(f.file, out)
            wav = tmp / f"c{i}.wav"
            try:
                to_wav(raw, wav)
            except RuntimeError:
                raise HTTPException(400, f"Cannot decode audio file: {f.filename}")
            y, _ = sf.read(wav, dtype="float32")
            parts.append(y)
            parts.append(np.zeros(int(0.3 * SR), dtype=np.float32))
        y = np.concatenate(parts)[: MAX_REF_SECONDS * SR]
        seconds = len(y) / SR
        if seconds < MIN_SECONDS:
            raise HTTPException(400, f"Reference audio is {seconds:.0f}s - at least {MIN_SECONDS:.0f}s is required.")
        if denoise:
            import noisereduce as nr
            y = nr.reduce_noise(y=y, sr=SR, prop_decrease=0.85, stationary=False).astype(np.float32)
        peak = float(np.max(np.abs(y)))
        if peak > 0:
            y = y / peak * 0.95
        sf.write(VOICES / f"{vid}.wav", y, SR)
        item = {
            "id": vid,
            "name": (name.strip() or "Voice")[:40],
            "duration": round(seconds, 1),
            "accuracy": accuracy_for(seconds),
        }
        with LOCK:
            items = load_index()
            if len(items) >= MAX_VOICES:
                (VOICES / f"{vid}.wav").unlink(missing_ok=True)
                raise HTTPException(400, f"Voice vault full ({MAX_VOICES}/{MAX_VOICES}).")
            items.append(item)
            save_index(items)
        return item
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


@app.delete("/voices/{vid}")
def delete_voice(vid: str):
    p = voice_path(vid)
    with LOCK:
        save_index([v for v in load_index() if v["id"] != vid])
    SE_CACHE.pop(vid, None)
    p.unlink(missing_ok=True)
    return {"deleted": vid}


@app.get("/voices/{vid}/audio")
def voice_audio(vid: str):
    return FileResponse(voice_path(vid), media_type="audio/wav", filename=f"{vid}.wav")


# ---------------------------------------------------------------- TTS
class TTSReq(BaseModel):
    voice_id: str
    text: str
    speed: float = 1.0
    pitch: float = 1.0
    language: str = "bn"


def run_tts(jid, voice_id, text, speed, pitch, lang):
    voice_path(voice_id)
    segs = parse_emotions(text, lang)
    if not segs:
        raise ValueError("Text is empty")
    prog(jid, 0.02, "Loading MMS-TTS and OpenVoice V2 (first run downloads the models)")
    warm(lang)
    gap = np.zeros(int(0.12 * SR), dtype=np.float32)
    chunks = []
    for i, (emo, t) in enumerate(segs):
        prog(jid, 0.10 + 0.80 * i / len(segs), f"Speaking part {i + 1}/{len(segs)} [{emo}]")
        e = EMO[emo]
        w = synth(t, voice_id, lang, speed * e["speed"], e["noise"], pitch * e["pitch"])
        if w is None:
            continue
        chunks += [np.clip(w * e["gain"], -1.0, 1.0).astype(np.float32), gap]
    if not chunks:
        raise ValueError("Nothing speakable in this text - use Bengali script or simple Banglish words")
    prog(jid, 0.93, "Encoding MP3")
    wav_out = JOBS_DIR / f"{jid}.wav"
    sf.write(wav_out, np.concatenate(chunks), SR)
    mp3 = JOBS_DIR / f"{jid}.mp3"
    run(["ffmpeg", "-y", "-i", wav_out, "-codec:a", "libmp3lame", "-q:a", "2", mp3])
    wav_out.unlink(missing_ok=True)
    JOBS[jid]["file"] = str(mp3)


@app.post("/tts")
def tts_endpoint(req: TTSReq):
    voice_path(req.voice_id)
    if not req.text.strip():
        raise HTTPException(400, "Text is empty")
    lang = "en" if req.language == "en" else "bn"
    return {"job_id": submit(run_tts, req.voice_id, req.text, min(max(req.speed, 0.5), 1.5), min(max(req.pitch, 0.7), 1.3), lang)}


# ---------------------------------------------------------------- dubbing
def separate_bg(aud, out):
    """Demucs: everything except vocals = background SFX/music. Falls back to center-channel removal."""
    global _demucs
    try:
        import torch
        from demucs.apply import apply_model
        from demucs.pretrained import get_model
        dev = "cuda" if torch.cuda.is_available() else "cpu"
        with MODEL_LOCK:
            if _demucs is None:
                _demucs = get_model("htdemucs").eval()
        model = _demucs.to(dev)
        y, sr = sf.read(str(aud), dtype="float32", always_2d=True)
        wav = torch.from_numpy(y.T.copy())
        ref = wav.mean(0)
        mean, std = ref.mean(), ref.std() + 1e-8
        wav = (wav - mean) / std
        with torch.no_grad():
            src = apply_model(model, wav[None].to(dev), device=dev, split=True, overlap=0.25, progress=False)[0]
        src = src.cpu() * std + mean
        bg = (src.sum(0) - src[model.sources.index("vocals")]).numpy().T
        sf.write(str(out), np.clip(bg, -1.0, 1.0), sr)
        model.cpu()
        if dev == "cuda":
            torch.cuda.empty_cache()
    except Exception:
        traceback.print_exc()
        print("Demucs failed - using center-channel removal fallback", flush=True)
        run(["ffmpeg", "-y", "-i", aud, "-af", "pan=stereo|c0=c0-c1|c1=c1-c0", "-ar", 44100, out])


def run_analyze(jid, dub_id):
    d = WORK / dub_id
    aud = d / "audio.wav"
    prog(jid, 0.03, "Extracting audio")
    run(["ffmpeg", "-y", "-i", d / "input.mp4", "-vn", "-ac", 2, "-ar", 44100, "-c:a", "pcm_s16le", aud])
    prog(jid, 0.08, "Loading Whisper and transcribing English speech")
    model = get_whisper()
    it, _ = model.transcribe(str(aud), language="en", vad_filter=True, beam_size=5)
    segs = []
    for s in it:
        t = s.text.strip()
        if t:
            segs.append({"start": round(float(s.start), 2), "end": round(float(s.end), 2), "en": t, "bn": ""})
    from deep_translator import GoogleTranslator
    tr = GoogleTranslator(source="en", target="bn")
    for i, s in enumerate(segs):
        prog(jid, 0.40 + 0.30 * i / max(1, len(segs)), f"Translating to Bengali {i + 1}/{len(segs)}")
        for _ in range(2):
            try:
                s["bn"] = tr.translate(s["en"]) or ""
                break
            except Exception:
                continue
    prog(jid, 0.72, "Separating vocals from background SFX (Demucs)")
    separate_bg(aud, d / "bg.wav")
    JOBS[jid]["result"] = {"dub_id": dub_id, "segments": segs}


class Seg(BaseModel):
    start: float
    end: float
    en: str = ""
    bn: str = ""


class DubReq(BaseModel):
    dub_id: str
    segments: List[Seg]
    voice_id: str
    voice_volume: float = 1.0
    bg_volume: float = 0.6


def run_render(jid, req):
    d = WORK / req.dub_id
    vid, bg = d / "input.mp4", d / "bg.wav"
    voice_path(req.voice_id)
    total = duration_of(vid)
    prog(jid, 0.02, "Loading MMS-TTS and OpenVoice V2")
    warm("bn")
    track = np.zeros(int((total + 2) * SR), dtype=np.float32)
    segs = sorted([s for s in req.segments if s.bn.strip()], key=lambda s: s.start)
    for i, s in enumerate(segs):
        prog(jid, 0.05 + 0.80 * i / max(1, len(segs)), f"Speaking Bengali line {i + 1}/{len(segs)}")
        a = int(max(0.0, s.start) * SR)
        if a >= len(track):
            continue
        w = synth(s.bn.strip(), req.voice_id, "bn", 1.0, EMO["neutral"]["noise"])
        if w is None:
            continue
        nxt = segs[i + 1].start if i + 1 < len(segs) else total + 1.5
        avail = max(0.4, nxt - s.start)
        dur = len(w) / SR
        if dur > avail:
            w = ff_filter(w, f"atempo={min(dur / avail, 1.6):.4f}")
        w = w[: int(avail * SR)].copy()
        n = min(len(w), int(0.03 * SR))
        if n > 0:
            w[-n:] *= np.linspace(1.0, 0.0, n, dtype=np.float32)
        end = min(len(track), a + len(w))
        track[a:end] += w[: end - a]
    track = np.clip(track, -1.0, 1.0)
    prog(jid, 0.90, "Mixing voice, background and video (ffmpeg)")
    vo = d / "voice.wav"
    sf.write(vo, track, SR)
    out = JOBS_DIR / f"{jid}.mp4"
    vv, bv = max(0.0, req.voice_volume), max(0.0, req.bg_volume)
    flt = (
        f"[1:a]volume={bv:.3f}[b];"
        f"[2:a]aresample=44100,pan=stereo|c0=c0|c1=c0,volume={vv:.3f}[v];"
        "[b][v]amix=inputs=2:duration=first:dropout_transition=0,volume=2,alimiter=limit=0.95[a]"
    )
    run(["ffmpeg", "-y", "-i", vid, "-i", bg, "-i", vo, "-filter_complex", flt, "-map", "0:v:0", "-map", "[a]",
         "-c:v", "copy", "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", "-shortest", out])
    JOBS[jid]["file"] = str(out)


@app.post("/dub/analyze")
def dub_analyze(video: UploadFile = File(...)):
    dub_id = uuid.uuid4().hex[:10]
    d = WORK / dub_id
    d.mkdir(parents=True)
    with open(d / "input.mp4", "wb") as f:
        shutil.copyfileobj(video.file, f)
    return {"job_id": submit(run_analyze, dub_id)}


@app.post("/dub/render")
def dub_render(req: DubReq):
    if not re.fullmatch(r"[0-9a-f]{10}", req.dub_id) or not (WORK / req.dub_id / "bg.wav").exists():
        raise HTTPException(404, "Dubbing session not found - analyze the video again")
    voice_path(req.voice_id)
    return {"job_id": submit(run_render, req)}


# ---------------------------------------------------------------- jobs API
@app.get("/jobs/{jid}")
def job_status(jid: str):
    j = JOBS.get(jid)
    if not j:
        raise HTTPException(404, "Unknown job")
    return {k: j[k] for k in ("status", "progress", "message", "result", "error")}


@app.get("/jobs/{jid}/file")
def job_file(jid: str):
    j = JOBS.get(jid)
    if not j or not j.get("file") or not Path(j["file"]).exists():
        raise HTTPException(404, "No file for this job")
    p = Path(j["file"])
    mt = {".mp3": "audio/mpeg", ".mp4": "video/mp4", ".wav": "audio/wav"}.get(p.suffix, "application/octet-stream")
    return FileResponse(p, media_type=mt, filename=p.name)


# ---------------------------------------------------------------- cloudflared tunnel
def start_tunnel(port):
    exe = shutil.which("cloudflared")
    if not exe:
        arch = "arm64" if platform.machine().lower() in ("aarch64", "arm64") else "amd64"
        exe = str(BASE / "cloudflared")
        if not Path(exe).exists():
            print("Downloading cloudflared...", flush=True)
            urllib.request.urlretrieve(
                f"https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-{arch}", exe)
            os.chmod(exe, 0o755)
    proc = subprocess.Popen(
        [exe, "tunnel", "--url", f"http://127.0.0.1:{port}", "--no-autoupdate"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    found = threading.Event()

    def pump():
        for line in proc.stdout:
            m = re.search(r"https://[a-z0-9-]+\.trycloudflare\.com", line)
            if m and not found.is_set():
                found.set()
                bar = "=" * 64
                print(f"\n{bar}\n  PUBLIC URL (paste into the Android app):\n\n  {m.group(0)}\n{bar}\n", flush=True)

    threading.Thread(target=pump, daemon=True).start()
    if not found.wait(60):
        print("Tunnel URL not detected yet - check the cloudflared output above.", flush=True)


if __name__ == "__main__":
    import uvicorn

    port = int(os.environ.get("PORT", "8000"))
    start_tunnel(port)
    uvicorn.run(app, host="0.0.0.0", port=port, log_level="info")
