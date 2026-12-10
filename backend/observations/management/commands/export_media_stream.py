"""Operator-only local export. Never served as a public URL or sent to Drive."""
from pathlib import Path
import hashlib,json,uuid
from django.core.management.base import BaseCommand,CommandError
from observations.models import MediaChunk
from observations.media_wire import parse_packet

class Command(BaseCommand):
    def add_arguments(self,p):
        p.add_argument('source_id',type=uuid.UUID);p.add_argument('stream_id',type=uuid.UUID);p.add_argument('destination')
    def handle(self,*args,**opts):
        target=Path(opts['destination']);target.mkdir(mode=0o700,parents=False,exist_ok=False)
        entries=[];expected=0;terminal=False;total=0
        try:
            with (target/'native.hevc').open('xb') as out:
                for row in MediaChunk.objects.filter(source_id=opts['source_id'],stream_id=opts['stream_id']).order_by('sequence').iterator(chunk_size=32):
                    from fieldops.blobs import media_raw
                    raw=media_raw(row);stream,seq,end,frames=parse_packet(raw)
                    if terminal or seq!=expected or stream!=opts['stream_id'] or hashlib.sha256(raw).hexdigest()!=row.digest or len(raw)!=row.size: raise CommandError('Integrity/gap failure; partial export preserved.')
                    for pts,w,h,config,data in frames:
                        entries.append({'pts_us':pts,'width':w,'height':h,'config':config,'offset':total,'bytes':len(data)})
                        out.write(data);total+=len(data)
                    terminal=end;expected+=1
                out.flush()
            if not expected: raise CommandError('No packets; empty export preserved.')
            result={'protocol':'SSV1','source_id':str(opts['source_id']),'stream_id':str(opts['stream_id']),'packets':expected,'terminal':terminal,'frames':entries,'bytes':total,'native_sha256':hashlib.sha256((target/'native.hevc').read_bytes()).hexdigest(),'ai_processing':False,'transcoding':False}
            (target/'index.json').write_text(json.dumps(result,indent=2))
            self.stdout.write(json.dumps({k:v for k,v in result.items() if k!='frames'}))
        except Exception:
            (target/'INCOMPLETE.txt').write_text('Export did not complete. Files preserved for inspection. Do not treat as a complete stream.')
            raise
