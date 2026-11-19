#!/usr/bin/env python3
"""In-game smoke test for one Stonecutter target, e.g. `tools/smoke.py 1.21.4-neoforge`.

Starts the target's dev server (RCON on), joins it with the target's dev client, summons bees in front of the
player, hurts one and hands the player a flower, then captures the game window (only that window, via xwd) and
checks both logs for mixin or startup errors. Needs X11 (xwd, wmctrl) and ffmpeg. Gradle must run on Java 25+.

With --disabled, the server runs with Beeings turned off: any bubble then comes from the client's local
fallback, and the client must not log the server announcement.

Writes build/smoke/<target>[-disabled].png and .txt; exits non-zero if anything failed.
"""
import os
import re
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PORT, RCON_PORT, PASSWORD = 25570, 25575, "beeings-smoke"
PLAYER = "Smoke"
ERRORS = re.compile(r"(Mixin apply|InvalidInjectionException|InvalidMixinException|MixinTransformerError|"
                    r"Critical injection failure|NoSuchMethodError|NoClassDefFoundError: net/minecraft|"
                    r"Exception in thread|Crash report|crash-reports|Failed to load|mixin.*\[ERROR|"
                    r"Encountered an unexpected exception|VerifyError|does not specify \"minVersion\")", re.IGNORECASE)


class Rcon:
    def __init__(self, port, password):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=10)
        self.id = 0
        self._send(3, password)

    def _send(self, kind, body):
        self.id += 1
        data = struct.pack("<ii", self.id, kind) + body.encode() + b"\0\0"
        self.sock.sendall(struct.pack("<i", len(data)) + data)
        size = struct.unpack("<i", self._read(4))[0]
        payload = self._read(size)
        return payload[8:-2].decode(errors="replace")

    def _read(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("RCON closed")
            buf += chunk
        return buf

    def cmd(self, command):
        return self._send(2, command)


def wait_for(path, pattern, timeout, proc=None):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if path.exists() and re.search(pattern, path.read_text(errors="replace")):
            return True
        if proc is not None and proc.poll() is not None:
            return False
        time.sleep(2)
    return False


def kill_tree(proc):
    if proc.poll() is None:
        subprocess.run(["pkill", "-TERM", "-P", str(proc.pid)])
        proc.terminate()
        try:
            proc.wait(30)
        except subprocess.TimeoutExpired:
            subprocess.run(["pkill", "-KILL", "-P", str(proc.pid)])
            proc.kill()


def game_window(game_dir):
    """The X window owned by the game process running in game_dir (matched by PID, never by title)."""
    pids = set()
    for proc in Path("/proc").iterdir():
        if proc.name.isdigit():
            try:
                if Path(os.readlink(proc / "cwd")) == game_dir and "java" in (proc / "comm").read_text():
                    pids.add(proc.name)
            except OSError:
                pass
    out = subprocess.run(["wmctrl", "-l", "-p"], capture_output=True, text=True).stdout
    for line in out.splitlines():
        fields = line.split()
        if len(fields) > 2 and fields[2] in pids:
            return fields[0]
    return None


def main():
    target = sys.argv[1]
    disabled = "--disabled" in sys.argv[2:]
    wait = int(sys.argv[sys.argv.index("--wait") + 1]) if "--wait" in sys.argv else 5
    version, loader = target.rsplit("-", 1)
    name = target + ("-disabled" if disabled else "")
    out_dir = ROOT / "build" / "smoke"
    out_dir.mkdir(parents=True, exist_ok=True)
    server_dir = ROOT / "run" / f"{loader}-{version}-server"
    client_dir = ROOT / "run" / f"{loader}-{version}"
    server_dir.mkdir(parents=True, exist_ok=True)
    client_dir.mkdir(parents=True, exist_ok=True)
    for stale in ("world", "logs/latest.log"):
        subprocess.run(["rm", "-rf", str(server_dir / stale)])
    (server_dir / "eula.txt").write_text("eula=true\n")
    (server_dir / "config").mkdir(exist_ok=True)
    (server_dir / "config" / "beeings.json").write_text('{ "enabled": %s }\n' % ("false" if disabled else "true"))
    (server_dir / "server.properties").write_text("\n".join([
        "online-mode=false", f"server-port={PORT}", "enable-rcon=true", f"rcon.port={RCON_PORT}",
        f"rcon.password={PASSWORD}", "level-type=minecraft\\:flat", "gamemode=creative", "spawn-protection=0",
        "pause-when-empty-seconds=0", "generate-structures=false", "motd=Beeings smoke", "spawn-monsters=false",
        "server-ip=127.0.0.1", "white-list=false", "enforce-whitelist=false"]) + "\n")
    options = client_dir / "options.txt"
    keep = options.read_text().splitlines() if options.exists() else []
    keep = [l for l in keep if not l.split(":")[0] in {"onboardAccessibility", "skipMultiplayerWarning",
                                                      "pauseOnLostFocus", "tutorialStep", "joinedFirstServer",
                                                      "narrator", "soundCategory_master"}]
    options.write_text("\n".join(keep + ["onboardAccessibility:false", "skipMultiplayerWarning:true",
                                         "pauseOnLostFocus:false", "tutorialStep:none", "joinedFirstServer:true",
                                         "narrator:0", "soundCategory_master:0.0"]) + "\n")

    env = dict(os.environ)
    gradle = [str(ROOT / "gradlew"), "--console=plain"]
    report, ok = [], True
    server_log = server_dir / "logs" / "latest.log"
    server = subprocess.Popen(gradle + [f":{target}:runServer"], cwd=ROOT, env=env,
                              stdout=open(out_dir / f"{name}-server.out", "w"), stderr=subprocess.STDOUT)
    client = None
    try:
        if not wait_for(server_log, r"Done \(", 600, server):
            report.append("server did not start")
            ok = False
            return
        rcon = Rcon(RCON_PORT, PASSWORD)
        for c in ["time set noon", "weather clear 100000", "forceload add -16 -16 16 16"]:
            rcon.cmd(c)
        client = subprocess.Popen(gradle + [f":{target}:runClient",
                                            f"-PclientArgs=--quickPlayMultiplayer 127.0.0.1:{PORT} --username {PLAYER}"],
                                  cwd=ROOT, env=env, stdout=open(out_dir / f"{name}-client.out", "w"),
                                  stderr=subprocess.STDOUT)
        if not wait_for(server_log, rf"{PLAYER}.*(joined the game|logged in)", 600, client):
            report.append("client did not join")
            ok = False
            return
        time.sleep(8)
        for c in [f"tp {PLAYER} 0 -59 -5 0 10", "time set noon",
                  f"execute at {PLAYER} run summon minecraft:bee ~-1.5 ~1.2 ~4 {{NoAI:1b}}",
                  f"execute at {PLAYER} run summon minecraft:bee ~1.5 ~1.2 ~4 {{NoAI:1b}}",
                  f"execute at {PLAYER} run summon minecraft:bee ~0 ~1.8 ~6 {{NoAI:1b}}"]:
            report.append(f"> {c}: {rcon.cmd(c).strip()}")
        time.sleep(3)
        report.append(f"> damage: {rcon.cmd(f'damage @e[type=minecraft:bee,limit=1,sort=nearest] 1 minecraft:player_attack by {PLAYER}').strip()}")
        report.append(f"> flower: {rcon.cmd(f'item replace entity {PLAYER} weapon.mainhand with minecraft:poppy').strip()}")
        # Bubbles last a few seconds, and local (fallback) ones appear sooner than server ones, so take a few shots.
        window = None
        for shot, delay in enumerate((2, 2, wait)):
            time.sleep(delay)
            window = window or game_window(client_dir.resolve())
            if not window:
                continue
            xwd = out_dir / f"{name}.xwd"
            png = out_dir / (f"{name}.png" if shot == 0 else f"{name}-{shot}.png")
            subprocess.run(["xwd", "-silent", "-id", window, "-out", str(xwd)], check=False)
            subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", str(xwd), "-pix_fmt", "rgb24", str(png)],
                           check=False)
            xwd.unlink(missing_ok=True)
            report.append(f"screenshot: {png.relative_to(ROOT)}")
        if not window:
            report.append("no game window found for a screenshot")
        rcon.cmd("stop")
    except Exception as e:  # report and clean up
        report.append(f"smoke driver error: {e!r}")
        ok = False
    finally:
        if client is not None:
            kill_tree(client)
        try:
            server.wait(60)
        except subprocess.TimeoutExpired:
            kill_tree(server)
        client_log = client_dir / "logs" / "latest.log"
        for side, log in (("server", server_log), ("client", client_log)):
            text = log.read_text(errors="replace") if log.exists() else ""
            hits = [l for l in text.splitlines() if ERRORS.search(l)]
            if hits:
                ok = False
                report.append(f"{side} log problems:")
                report.extend("  " + h[:300] for h in hits[:15])
            report.append(f"{side} log: {log.relative_to(ROOT)} ({len(text.splitlines())} lines)")
        client_text = client_log.read_text(errors="replace") if client_log.exists() else ""
        announced = "Server runs Beeings" in client_text
        report.append(f"server announced Beeings to the client: {announced} (expected {not disabled})")
        if announced == disabled:
            ok = False
        report.insert(0, f"{name}: {'OK' if ok else 'FAILED'}")
        (out_dir / f"{name}.txt").write_text("\n".join(report) + "\n")
        print("\n".join(report))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
