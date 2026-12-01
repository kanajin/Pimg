#!/usr/bin/env python3
"""Independent FFmpeg decoder: timed RGB landmarks and sample-window A/V verification."""
import array,json,math,pathlib,subprocess,sys,tempfile,wave
out,fixtures=map(pathlib.Path,sys.argv[1:])
def run(args):
 return subprocess.run(['ffmpeg','-nostdin','-v','error']+args,check=True,stdout=subprocess.PIPE).stdout
def samples(path):
 with wave.open(str(path),'rb') as w:
  assert (w.getframerate(),w.getnchannels(),w.getsampwidth())==(48000,2,2)
  a=array.array('h',w.readframes(w.getnframes()))
  if sys.byteorder!='little':a.byteswap()
  return a
def corr(a,b):
 dot=sum(x*y for x,y in zip(a,b));aa=sum(x*x for x in a);bb=sum(y*y for y in b)
 return dot/math.sqrt(aa*bb) if aa and bb else (1 if aa==bb==0 else 0)
def pixel(name,time,x,y,expected):
 raw=run(['-ss',str(time),'-i',str(out/name),'-vf',f'crop=2:2:{x}:{y},format=rgb24','-frames:v','1','-f','rawvideo','-'])
 assert len(raw)==12,(name,len(raw))
 color=tuple(sum(raw[c::3])//4 for c in range(3));r,g,b=color
 ok={'white':min(color)>190,'red':r>150 and g<90 and b<90,'blue':b>150 and r<90 and g<90,'cyan':g>150 and b>150 and r<90,'yellow':r>150 and g>150 and b<90}[expected]
 assert ok,(name,time,color,expected)
 print('PASS RGB',name,time,color,expected)
for name,frames in [('video-crop.mp4',75),('video-concat.mp4',60),('video-vfr.mp4',180),('video-offset-cut.mp4',30)]:
 info=json.loads(subprocess.run(['ffprobe','-v','error','-select_streams','v','-count_frames','-show_entries','stream=nb_read_frames,duration','-of','json',str(out/name)],check=True,stdout=subprocess.PIPE).stdout)['streams'][0]
 assert int(info['nb_read_frames'])==frames,(name,info)
 assert abs(float(info['duration'])-frames/30)<.001,(name,info)
 print('PASS independently decoded frame count/time',name,info)
for time in [.1,1.2,2.3]:pixel('video-crop.mp4',time,80,60,'white')
pixel('video-rotation.mp4',.5,60,80,'blue');pixel('video-rotation.mp4',.5,180,80,'red')
pixel('video-av.mp4',.1,40,30,'red');pixel('video-av.mp4',.9,40,30,'red');pixel('video-av.mp4',1.1,160,120,'cyan');pixel('video-av.mp4',1.9,160,120,'cyan')
pixel('video-vfr.mp4',1.4,40,30,'red');pixel('video-vfr.mp4',3,40,30,'yellow');pixel('video-vfr.mp4',5,40,30,'red')
with tempfile.TemporaryDirectory(prefix='video-content-',dir=out) as tmp:
 tmp=pathlib.Path(tmp)
 for name in ['quad24','audio-offset','audio-short']:
  target=tmp/(name+'.wav')
  run(['-copyts','-i',str(fixtures/(name+'.mp4')),'-map','0:a','-af','aresample=async=1:first_pts=0,apad','-t','6','-ac','2','-ar','48000','-c:a','pcm_s16le',str(target)])
  reference=samples(target);actual=samples(out/('video-audio-'+name+'.wav'))
  assert len(reference)==len(actual)==576000
  values=[]
  for start in [0,4800,14400,144000,278400]:
   for ch in range(2):
    a=reference[start*2+ch:(start+4800)*2:2];b=actual[start*2+ch:(start+4800)*2:2]
    value=corr(a,b);assert value>.98,(name,start,ch,value);values.append(round(value,7))
  print('PASS actual timeline/first-middle-tail PCM',name,values)
 for movie,source,windows in [
  ('video-av.mp4','video-concat.wav',[(4800,4096),(24000,4096),(87808,4096)]),
  ('video-offset-av.mp4','video-audio-audio-offset.wav',[(14400,4096),(144000,4096),(278400,4096)])]:
  target=tmp/(movie+'.wav');run(['-i',str(out/movie),'-map','0:a','-ac','2','-ar','48000','-c:a','pcm_s16le',str(target)])
  actual=samples(target);reference=samples(out/source);frames=len(reference)//2
  # Joint nonrepeating windows; one alignment for the whole track, never one per segment.
  best=(-2,0)
  for shift in range(4097):
   if shift+frames>len(actual)//2:continue
   score=sum(corr(reference[2*s:2*(s+n):16],actual[2*(s+shift):2*(s+shift+n):16]) for s,n in windows)
   if score>best[0]:best=(score,shift)
  delay=best[1];assert delay<=4096 and delay+frames<=len(actual)//2
  values=[]
  starts=[0,frames//2,frames-4096] if movie=='video-av.mp4' else [14400,frames//2,frames-4096]
  for start in starts:
   for ch in range(2):
    value=corr(reference[start*2+ch:(start+4096)*2:2],actual[(start+delay)*2+ch:(start+delay+4096)*2:2]);assert value>.90,(movie,start,ch,value);values.append(round(value,7))
  print('PASS AAC complete first/middle/tail inside muxed video',movie,json.dumps({'delay_frames':delay,'delay_ms':delay/48,'tail_frames':len(actual)//2-frames-delay,'correlations':values}))
print('PASS independent video/color/audio timing checks')
