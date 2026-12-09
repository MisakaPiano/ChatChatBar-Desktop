import subprocess,time,sys
from pathlib import Path
time.sleep(90)
out=Path(sys.argv[1]);out.mkdir(parents=True,exist_ok=True)
try:
 for row in subprocess.check_output(['jps','-l'],text=True).splitlines():
  parts=row.split(maxsplit=1)
  if len(parts)==2 and 'GradleWorkerMain' in parts[1]:
   p=subprocess.run(['jcmd',parts[0],'Thread.print','-l'],capture_output=True,text=True,timeout=15)
   (out/('own-test-worker-'+parts[0]+'-threads.txt')).write_text(p.stdout+p.stderr)
except Exception as error:(out/'watchdog-error.txt').write_text(type(error).__name__+': '+str(error))
