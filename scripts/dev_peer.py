#!/usr/bin/env python3
"""Loopback-only HTTP asset fixture and MQTT ACK peer. No persistence or forwarding."""
import json
import socketserver
import struct
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

COLLECTORS = [dict(id=1, code='DAQ_RACK_01', name='DAQ 测试采集器', type='daq'),
              dict(id=2, code='PLC_DEMO_01', name='PLC 测试采集器', type='plc')]
POINTS = [dict(id=1, collectorId=1, code='CD_MOTOR1_CUR_U', name='U相电流', dataType='float', unit='A'),
          dict(id=2, collectorId=2, code='PLC_MOTOR1_TEMP', name='电机温度', dataType='float', unit='℃'),
          dict(id=3, collectorId=2, code='PLC_MOTOR1_RUN', name='运行状态', dataType='float', unit='')]

class Assets(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.split('?')[0] == '/api/v1/collectors/list':
            data = COLLECTORS
        elif self.path.split('?')[0] == '/api/v1/points/list':
            data = POINTS
        else:
            self.send_error(404)
            return
        body = json.dumps(dict(code=200, message='success', data=data)).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

class Mqtt(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            while True:
                header = self.rfile.read(1)
                if not header:
                    return
                size, multiplier = 0, 1
                while True:
                    byte = self.rfile.read(1)
                    if not byte:
                        return
                    value = byte[0]
                    size += (value & 127) * multiplier
                    multiplier *= 128
                    if not value & 128:
                        break
                if size > 16000000:
                    return
                body = self.rfile.read(size)
                kind = header[0] >> 4
                if kind == 1:
                    self.wfile.write(b'\x20\x02\x00\x00')
                elif kind == 3:
                    topic_len = struct.unpack('!H', body[:2])[0]
                    pos = 2 + topic_len
                    payload = json.loads(body[pos+2:])
                    print('ACK', body[2:pos].decode(), 'ts=', payload.get('ts'), flush=True)
                    self.wfile.write(b'\x40\x02' + body[pos:pos+2])
                elif kind == 12:
                    self.wfile.write(b'\xd0\x00')
                elif kind == 14:
                    return
                self.wfile.flush()
        except (OSError, ValueError):
            return

class Peer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

if __name__ == '__main__':
    http = ThreadingHTTPServer(('127.0.0.1', 19091), Assets)
    mqtt = Peer(('127.0.0.1', 19092), Mqtt)
    threading.Thread(target=mqtt.serve_forever, daemon=True).start()
    print('Test assets: http://127.0.0.1:19091 | MQTT ACK peer: 127.0.0.1:19092', flush=True)
    print('TEST ONLY: ACK means receipt by this peer, not PHM ingestion.', flush=True)
    try:
        http.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        http.server_close()
        mqtt.shutdown()
        mqtt.server_close()
