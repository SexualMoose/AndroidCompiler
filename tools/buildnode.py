#!/usr/bin/env python3
"""Sends a Gradle project to the AndroidCompiler build node on a device over adb (Android Debug
Bridge), waits for the build and fetches the result. Works only against a debuggable build of
AndroidCompiler (the fleet store build is one), with "Accept builds from FleetGuardian" switched on.
The interface is described in docs/BUILD-NODE-CONTRACT.md.

  buildnode.py <serial> status | prepare | wait-ready
  buildnode.py <serial> build <project.zip> <key|-> [tasks...]
        submits, waits, then saves the packages and build.log to buildnode-out/<serial>/<key>/
  buildnode.py <serial> poll <id> | log <id> | cancel <id>
  buildnode.py <serial> call <method> [arg|-] [name=value ...]

<serial> is the device name from `adb devices`. Environment: ADB (path to adb), BN_OUT (output
folder), BN_VERBOSE=1 (progress lines), BN_EXTRAS=name=value,... (extra fields for `create`,
for example compileSdk=36).
"""
import json, os, re, subprocess, sys, time
import shutil
ADB = os.environ.get("ADB") or shutil.which("adb") or os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")
AUTH = "content://com.androidcompiler.buildnode"
OUT = os.environ.get("BN_OUT", "buildnode-out")

def adb(serial, *args, stdin=None, binary=False, timeout=600):
    r = subprocess.run([ADB, "-s", serial, *args], stdin=stdin, capture_output=True, timeout=timeout)
    return r.stdout if binary else (r.stdout.decode(errors="replace") + r.stderr.decode(errors="replace"))

def call(serial, method, arg=None, extras=None):
    cmd = ["shell", "content", "call", "--uri", AUTH, "--method", method]
    if arg: cmd += ["--arg", arg]
    for k, v in (extras or {}).items(): cmd += ["--extra", f"{k}:s:{v}"]
    out = adb(serial, *cmd)
    m = re.search(r"json=(\{.*\})(?:, \w+=|\}\])", out, re.S) or re.search(r"json=(\{.*\})", out, re.S)
    if not m: raise SystemExit("bad reply: " + out[:600])
    text = m.group(1)
    # the Bundle print has no quoting; trim trailing bundle text until it parses
    for end in range(len(text), 0, -1):
        if text[end-1] != "}": continue
        try: return json.loads(text[:end])
        except ValueError: pass
    raise SystemExit("unparsable reply: " + out[:600])

def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    serial, cmd, rest = sys.argv[1], sys.argv[2], sys.argv[3:]
    if cmd == "status": print(json.dumps(call(serial, "status"), indent=1)); return
    if cmd == "prepare": print(call(serial, "prepare")); return
    if cmd == "wait-ready":
        t0 = time.time(); call(serial, "prepare")
        while True:
            s = call(serial, "status")
            if s["toolchainReady"]: print(f"ready after {time.time()-t0:.0f}s"); return
            if s["preparing"] is None and s.get("prepareError"): raise SystemExit("prepare failed: " + s["prepareError"])
            if s["preparing"] is None: call(serial, "prepare")
            time.sleep(5)
    if cmd in ("poll", "cancel"): print(json.dumps(call(serial, cmd, rest[0], {"logTail": "3000"}), indent=1)); return
    if cmd == "log":
        sys.stdout.write(adb(serial, "shell", "content", "read", "--uri", f"{AUTH}/jobs/{rest[0]}/log")); return
    if cmd == "call":   # call <method> [arg|-] [k=v ...]
        arg = rest[1] if len(rest) > 1 and rest[1] != "-" else None
        print(json.dumps(call(serial, rest[0], arg, dict(p.split("=", 1) for p in rest[2:])))); return
    if cmd == "upload":
        with open(rest[1], "rb") as f:
            print(adb(serial, "shell", "content", "write", "--uri", f"{AUTH}/jobs/{rest[0]}/input", stdin=f).strip()[:300]); return
    if cmd == "build":
        zip_path, key, tasks = rest[0], rest[1], rest[2:] or ["assembleDebug"]
        ex = {"tasks": ",".join(tasks), "label": key, "includeUnsigned": "true"}
        if key != "-": ex["projectKey"] = key
        for pair in filter(None, os.environ.get("BN_EXTRAS", "").split(",")):
            k, v = pair.split("=", 1); ex[k] = v
        job = call(serial, "create", extras=ex)
        if "id" not in job: raise SystemExit(f"create failed: {job}")
        jid = job["id"]
        with open(zip_path, "rb") as f:
            w = adb(serial, "shell", "content", "write", "--uri", f"{AUTH}/jobs/{jid}/input", stdin=f)
        if w.strip(): print("write:", w.strip()[:300])
        t0 = time.time()
        started = call(serial, "start", jid)
        if "error" in started: raise SystemExit(f"start failed: {started}")
        last = ""
        while True:
            time.sleep(4)
            j = call(serial, "poll", jid)
            line = f'{j["state"]} {j["step"]} {int(j["progress"]*100)}%'
            if line != last and os.environ.get("BN_VERBOSE"): print(f"  [{time.time()-t0:5.0f}s] {line}", flush=True)
            last = line
            if j["state"] in ("SUCCEEDED", "FAILED", "CANCELLED"): break
        secs = time.time() - t0
        dest = os.path.join(OUT, serial, key if key != "-" else "nokey"); os.makedirs(dest, exist_ok=True)
        with open(os.path.join(dest, "build.log"), "w") as f:
            f.write(adb(serial, "shell", "content", "read", "--uri", f"{AUTH}/jobs/{jid}/log"))
        print(f'{serial} {key} {" ".join(tasks)}: {j["state"]} in {secs:.0f}s (device time {(j["finishedAt"]-j["startedAt"])/1000:.0f}s) job {jid}')
        if j["state"] != "SUCCEEDED":
            print("  message:", j["message"][:400])
            for e in j["errors"][:8]: print("  error:", e["step"], (e.get("file") or ""), e["message"][:300])
            sys.exit(1)
        import hashlib
        for a in j["artifacts"]:
            data = adb(serial, "shell", "content", "read", "--uri", f'{AUTH}/jobs/{jid}/artifact/{a["name"]}', binary=True)
            path = os.path.join(dest, a["name"]); open(path, "wb").write(data)
            okk = hashlib.sha256(data).hexdigest() == a["sha256"] and len(data) == a["size"]
            print(f'  {a["name"]} {a["size"]} bytes, checksum {"matches" if okk else "MISMATCH"}')
            if not okk: sys.exit(2)
        print(f'  artifacts: {len(j["artifacts"])}')
        return
    raise SystemExit(__doc__)
main()
