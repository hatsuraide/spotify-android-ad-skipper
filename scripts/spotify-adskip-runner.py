#!/usr/bin/env python3
"""Attach the Spotify ad-skip Frida script to a running Spotify and stay attached.

Keeps the session alive (frida CLI exits when stdin closes), streams script
messages to stdout, and re-attaches if the app restarts.
"""
import os
import sys
import time
from pathlib import Path

import frida

HOST = os.environ.get("FRIDA_HOST", "127.0.0.1:27042")
PROCESS = "Spotify"
SCRIPT = os.environ.get(
    "ADSKIP_SCRIPT",
    str(Path(__file__).with_name("spotify-adskip-frida.js")),
)


def on_message(message, data):
    if message.get("type") == "log":
        level = message["payload"]["level"]
        text = message["payload"]["message"]
        print(f"[{level}] {text}", flush=True)
    else:
        print(f"[msg] {message}", flush=True)


def main():
    with open(SCRIPT, "r", encoding="utf-8") as fh:
        source = fh.read()

    while True:
        try:
            device = frida.get_device_manager().add_remote_device(HOST)
            session = device.attach(PROCESS)
            script = session.create_script(source, runtime="v8")
            script.on("message", on_message)
            script.load()
            print(f"[runner] attached to {PROCESS}", flush=True)
            while True:
                time.sleep(2)
                if session.is_detached:
                    print("[runner] session detached", flush=True)
                    break
        except KeyboardInterrupt:
            return 0
        except Exception as exc:  # app not up yet, or server restarting
            print(f"[runner] waiting: {exc}", flush=True)
            time.sleep(3)


if __name__ == "__main__":
    sys.exit(main())
