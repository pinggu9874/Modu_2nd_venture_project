"""Serve a built SPA alongside the normal API for a loopback-only integration deployment."""
import mimetypes,os
from pathlib import Path
from .wsgi import application as api
ROOT=Path(os.environ.get('FIELD_WEB_ROOT','/field-web')).resolve()
def application(environ,start_response):
    path=environ.get('PATH_INFO','/')
    if path.startswith('/api/'):return api(environ,start_response)
    if environ.get('REQUEST_METHOD') not in ('GET','HEAD'):
        start_response('405 Method Not Allowed',[('Allow','GET, HEAD')]);return [b'']
    f=(ROOT/('index.html' if path=='/' else path.lstrip('/'))).resolve()
    if not f.is_relative_to(ROOT) or not f.is_file():start_response('404 Not Found',[]);return [b'']
    raw=f.read_bytes();start_response('200 OK',[('Content-Type',mimetypes.guess_type(f.name)[0] or 'application/octet-stream'),('Content-Length',str(len(raw))),('X-Content-Type-Options','nosniff'),('X-Frame-Options','DENY'),('Referrer-Policy','same-origin'),('Cache-Control','no-store')]);return [] if environ['REQUEST_METHOD']=='HEAD' else [raw]
