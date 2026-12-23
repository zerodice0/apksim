#!/usr/bin/env python3
"""An H.264 frame stream at a bit rate far too small for the screen (`stream 80 h264 100`), over --control, on a Mac
running the test app: VideoToolbox's low-latency rate control then drops frames, which must not be taken for failures
(native/h264enc.m, FrameStream). Checks that the Shader tab's stream goes on with delta frames (an encoder started over
after each drop gives keyframe after keyframe), that `key` still brings a keyframe, and, where ffmpeg is installed, that
the stream ends on the screen as it then is within 5 s (a dropped last frame is encoded again, and by a new encoder if
the rate control keeps dropping it).

    h264-drop-check.py PORT

Where the encoder drops nothing (Linux: OpenH264 and x264 are set not to) the first check says so and is skipped.
Exits 1 if any check fails. Standard library, and ffmpeg for the last check."""
import os, shutil, socket, struct, subprocess, sys, tempfile, threading, time

PORT = int(sys.argv[1])
KBPS = 100
fails = 0


def check(ok, what):
    global fails
    print(("ok  " if ok else "FAIL"), what, flush=True)
    fails += not ok


def cmd(line):
    with socket.create_connection(("127.0.0.1", PORT), timeout=60) as s:
        s.sendall((line + "\n").encode())
        return s.makefile("rb").readline().decode().strip()


def tap_text(text):
    """Taps it once it is on screen (the app may still be starting)."""
    end = time.time() + 60
    while True:
        out = cmd("tap-text " + text)
        if "tapped" in out:
            return
        if time.time() > end:
            sys.exit(f"tap-text {text}: {out}")
        time.sleep(0.5)


def app_frames():
    """Frames the app presented since the last call (`frames`)."""
    out = cmd("frames")
    return int(out.split("frames=", 1)[1].split()[0])


class Stream:
    def __init__(self):
        self.s = socket.create_connection(("127.0.0.1", PORT), timeout=60)
        f = self.s.makefile("rb")
        self.s.sendall(f"stream 80 h264 {KBPS}\n".encode())
        answer = f.readline().decode().strip()
        if answer != "ok stream h264":
            sys.exit("no H.264 stream here: " + answer)
        self.frames = []  # (keyframe, access unit)
        threading.Thread(target=self.read, args=(f,), daemon=True).start()

    def read(self, f):
        try:
            while True:
                head = f.read(4)
                if len(head) < 4:
                    return
                body = f.read(struct.unpack(">i", head)[0])
                self.frames.append((body[20] == 1, body[21:]))
        except OSError:
            pass


def thumbnail(data, *source):
    """The last picture ffmpeg decodes from data, as 64 x 128 full-range grey pixels."""
    out = subprocess.run(["ffmpeg", "-v", "error", *source, "-i", "pipe:0", "-vf",
                          "scale=64:128:flags=area:out_range=full,format=gray", "-f", "rawvideo", "pipe:1"],
                         input=data, stdout=subprocess.PIPE, check=True).stdout
    return out[-64 * 128:]


tap_text("Shader")
time.sleep(1)
stream = Stream()
time.sleep(2)
app_frames()
n0 = len(stream.frames)
time.sleep(5)
drawn, sent = app_frames(), stream.frames[n0:]
keys = sum(k for k, _ in sent)
if len(sent) > drawn * 3 // 4:
    print(f"skipped: the encoder dropped (next to) nothing here ({len(sent)} frames sent of {drawn} drawn)")
else:
    check(len(sent) >= 5 and keys == 0,
          f"at {KBPS} kbps frames are dropped and the rest are delta frames ({len(sent)} sent of {drawn} drawn, {keys} keyframes)")

n0 = len(stream.frames)
stream.s.sendall(b"key\n")
end = time.time() + 3
while not any(k for k, _ in stream.frames[n0:]) and time.time() < end:
    time.sleep(0.05)
check(any(k for k, _ in stream.frames[n0:]), "`key` brings a keyframe while frames are being dropped")

if not shutil.which("ffmpeg"):
    print("skipped: no ffmpeg to decode the stream with")
else:
    # From the busy Shader tab to a screen that stays, then all of it changed at once, over an empty budget.
    tap_text("Trips")
    time.sleep(0.1)
    cmd("appearance dark")
    time.sleep(5)
    fd, path = tempfile.mkstemp(suffix=".png")
    os.close(fd)
    try:
        answer = cmd("shot " + path)
        with open(path, "rb") as f:
            png = f.read()
    finally:
        os.remove(path)
    if not png:
        sys.exit("shot: " + answer)
    screen = thumbnail(png, "-f", "png_pipe")
    last = thumbnail(b"".join(unit for _, unit in list(stream.frames)), "-f", "h264")
    off = sum(abs(a - b) for a, b in zip(screen, last)) / len(screen)
    check(off < 16, f"the stream ends on the screen as it is (mean difference {off:.1f} of 255)")
    cmd("appearance light")

stream.s.close()
sys.exit(1 if fails else 0)
