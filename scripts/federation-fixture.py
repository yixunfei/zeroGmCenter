from http.server import BaseHTTPRequestHandler, HTTPServer
import json

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == '/players':
            body = json.dumps({'rows': [
                {'id': 1, 'nickname': 'neo'},
                {'id': 2, 'nickname': 'trinity'},
                {'id': 3, 'nickname': 'morpheus'},
            ]}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == '/health':
            body = b'{"status":"UP"}'
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()
    def log_message(self, *_):
        pass

HTTPServer(('127.0.0.1', 18081), Handler).serve_forever()
