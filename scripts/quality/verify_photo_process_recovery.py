"""Run after installing :core:data:assembleDebugAndroidTest on the selected local emulator."""
import argparse
import collections
import http.server
import json
import pathlib
import subprocess
import threading
import time

PACKAGE = "com.ytone.longcare.core.data.test"
TEST = "com.ytone.longcare.data.repository.OrderPhotoProcessRecoveryTest#recover"
END = "/V1/Service/EndOrder"
BIND = "/V1/Service/UpUserStartImg"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    if not args.device.startswith("emulator-"):
        parser.error("Select a local emulator for this process-termination test")
    args.output.mkdir(parents=True, exist_ok=True)
    adb = [args.adb, "-s", args.device]
    release = threading.Event()
    requests = []
    lock = threading.Lock()

    class Peer(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            params = json.loads(body["ParamJsonString"])
            order = params["orderid"]
            with lock:
                requests.append((order, self.path))
            if order == 4101:
                release.wait(60)
            reply = b'{"resultCode":1000,"resultMsg":"ok","data":{"trueServiceTime":12}}'
            try:
                self.send_response(200)
                self.send_header("Content-Length", str(len(reply)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(reply)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def log_message(self, _format, *_args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Peer)
    port = str(server.server_port)
    threading.Thread(target=server.serve_forever, daemon=True).start()

    def marker(name):
        result = subprocess.run(adb + ["shell", "run-as", PACKAGE, "cat", f"files/{name}"],
                                capture_output=True, text=True, timeout=8)
        value = result.stdout.strip()
        return int(value) if result.returncode == 0 and value.isdigit() else None

    def instrument(stage):
        return adb + ["shell", "am", "instrument", "-w", "-e", "class", TEST,
                      "-e", "photoStage", stage, "-e", "photoPort", port,
                      PACKAGE + "/androidx.test.runner.AndroidJUnitRunner"]

    subprocess.run(adb + ["reverse", f"tcp:{port}", f"tcp:{port}"], check=True)
    try:
        with (args.output / "process-send.log").open("w") as log:
            writer = subprocess.Popen(instrument("send"), stdout=log, stderr=log)
            try:
                deadline = time.monotonic() + 55
                while writer.poll() is None and time.monotonic() < deadline:
                    first = marker("photo-ready-pid")
                    with lock:
                        received = collections.Counter(requests)
                    if first and received == {(4101, END): 1, (4101, BIND): 1}:
                        break
                    time.sleep(0.15)
                else:
                    raise RuntimeError("The writer did not reach the queued/sent boundary; see process-send.log")
                subprocess.run(adb + ["shell", "am", "force-stop", PACKAGE], check=True)
                writer.wait(timeout=12)
            finally:
                release.set()
                if writer.poll() is None:
                    subprocess.run(adb + ["shell", "am", "force-stop", PACKAGE], check=True)
                    writer.wait(timeout=12)
        recovered = subprocess.run(instrument("recover"), capture_output=True, text=True, timeout=65, check=True)
        (args.output / "process-recover.log").write_text(recovered.stdout + recovered.stderr)
        second = marker("photo-recovered-pid")
        if not second or second == first or "OK (1 test)" not in recovered.stdout:
            raise RuntimeError("Cold recovery did not pass in a new process; see process-recover.log")
        with lock:
            if collections.Counter(requests) != {(4101, END): 1, (4101, BIND): 1, (4102, END): 1, (4102, BIND): 1}:
                raise RuntimeError(f"Unexpected business requests: {requests}")
            result = {"device": args.device, "original_pid": first, "recovered_pid": second,
                      "before_kill": list(received.elements()), "all_requests": list(requests)}
        (args.output / "process-recovery.json").write_text(json.dumps(result, indent=2) + "\n")
        print(json.dumps(result))
    finally:
        release.set()
        server.shutdown()
        server.server_close()
        (args.output / "process-http.json").write_text(json.dumps(requests) + "\n")
        subprocess.run(adb + ["reverse", "--remove", f"tcp:{port}"], check=True)


if __name__ == "__main__":
    main()
