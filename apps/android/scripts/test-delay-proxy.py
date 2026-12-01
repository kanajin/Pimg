# Isolated synthetic acceptance only: no logging headers, bodies, cookies or keys.
import http.server,http.client,time
class Handler(http.server.BaseHTTPRequestHandler):
 def log_message(self,*args): pass
 def forward(self):
  length=int(self.headers.get('Content-Length','0'))
  if length>5*1024*1024:self.send_error(413);return
  body=self.rfile.read(length) if length else None
  if self.command=='PUT' and self.path.startswith('/api/uploads/'):time.sleep(1)
  upstream=http.client.HTTPConnection('127.0.0.1',19517,timeout=60)
  try:
   headers={k:v for k,v in self.headers.items() if k.lower() not in ['connection','transfer-encoding']}
   upstream.request(self.command,self.path,body,headers);response=upstream.getresponse();data=response.read()
   self.send_response(response.status)
   for k,v in response.getheaders():
    if k.lower() not in ['connection','transfer-encoding','content-length']:self.send_header(k,v)
   self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)
  finally:upstream.close()
 do_GET=do_POST=do_PUT=do_PATCH=do_DELETE=forward
http.server.ThreadingHTTPServer(('127.0.0.1',19518),Handler).serve_forever()
