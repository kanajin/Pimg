#!/usr/bin/env python3
"""Observe only the dedicated test AVD; never root it or inspect another device."""
import json,pathlib,subprocess,sys,time
adb,destination,stop=sys.argv[1:4]
once=len(sys.argv)>4 and sys.argv[4]=="once"
stop=pathlib.Path(stop)
def shell(command):
 try:
  r=subprocess.run([adb,'-P','5038','-s','emulator-5566','shell',command],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,timeout=5)
  return {'exit':r.returncode,'text':r.stdout}
 except subprocess.TimeoutExpired:return {'timeout':True}
with open(destination,'w') as output:
 for sequence in range(120):
  row={'sequence':sequence,'wall_time':time.time(),'scope':'API34 disposable AVD; sampled observations, not guaranteed peak or OnePlus benchmark'}
  ps=shell('ps -A -o PID,NAME');row['processes']=ps;selected=[]
  for line in ps.get('text','').splitlines():
   fields=line.split()
   if len(fields)!=2 or not fields[0].isdigit():continue
   pid,name=fields
   if name=='dev.pimg.android' or name.startswith(('media.codec','media.swcodec','media.extractor','mediaserver')):
    selected.append({'pid':int(pid),'name':name,'memory':shell('dumpsys meminfo '+pid),'status':shell('cat /proc/'+pid+'/status'),'fds':shell('ls -l /proc/'+pid+'/fd')})
  row['selected']=selected;output.write(json.dumps(row,ensure_ascii=False)+'\n');output.flush()
  if once or stop.exists():break
  for _ in range(16):
   if stop.exists():break
   time.sleep(.5)
