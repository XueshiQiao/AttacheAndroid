#!/usr/bin/env python3
"""A stand-in for the cloud storage, for emulator-check.sh: keeps objects in
memory and answers PUT, GET (with a range) and DELETE on 127.0.0.1.

    stand-in-cloud.py <folder>

writes its port to <folder>/port and a line per request to <folder>/log.
While <folder>/cut exists a download is dropped after 2.5 MB and carrying on
is refused: a storage that fails half-way.
"""
import http.server
import pathlib
import sys

folder = pathlib.Path(sys.argv[1])
objects = {}


class Cloud(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def note(self, status):
        with open(folder / "log", "a") as log:
            log.write(f"{self.command} {self.path.split('?')[0]} {self.headers.get('Range', '-')} {status}\n")

    def reply(self, status, body=b"", most=None):
        self.note(status)
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body[:most])
        self.close_connection = True

    def do_PUT(self):
        objects[self.path.split("?")[0]] = self.rfile.read(int(self.headers["Content-Length"]))
        self.reply(200)

    def do_DELETE(self):
        objects.pop(self.path.split("?")[0], None)
        self.reply(204)

    def do_GET(self):
        body = objects.get(self.path.split("?")[0])
        start = int(self.headers.get("Range", "bytes=0-")[6:-1])
        cut = (folder / "cut").exists()
        if body is None:
            self.reply(404)
        elif start == 0:
            self.reply(200, body, 2_500_000 if cut else None)
        elif cut:
            self.reply(503)
        else:
            self.reply(206, body[start:])

    def log_message(self, *args):
        pass


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Cloud)
(folder / "port").write_text(str(server.server_port))
server.serve_forever()
