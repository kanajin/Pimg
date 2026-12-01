"""Independent lossy-content correlation. No metadata duration edits or waveform truncation."""
import array,json,math,pathlib,sys,wave
root=pathlib.Path(sys.argv[1])
def samples(name):
    with wave.open(str(root/name),'rb') as f:
        assert (f.getnchannels(),f.getsampwidth(),f.getframerate())==(2,2,48000)
        data=array.array('h',f.readframes(f.getnframes()))
        if sys.byteorder!='little': data.byteswap()
        return data
source=samples('aac-input.wav'); output=samples('aac-independent-decoded.wav')
def corr(start,count,lag,channel,stride=1):
    a=b=ab=0
    for n in range(start,start+count,stride):
        x=source[n*2+channel];y=output[(n+lag)*2+channel];a+=x*x;b+=y*y;ab+=x*y
    return ab/math.sqrt(a*b) if a and b else 0
# Fix acceptance before reading results: <=100ms overhead, one delay shared by all windows.
assert 0<=len(output)//2-len(source)//2<=4800
# Joint, non-periodic stereo chirp windows avoid single-tone phase aliases.
# Search is independent of output padding; do not constrain delay to available tail.
lag=max(range(4097),key=lambda v:sum(corr(start,1920,v,ch,16) for start,ch in [(0,0),(144000,1),(240000,0)]))
assert lag+len(source)//2<=len(output)//2,('audible tail missing',lag,len(source)//2,len(output)//2)
checks=[]
for start,count,label in [(0,1920,'first40ms'),(144000,4800,'middle100ms'),(286080,1920,'last40ms')]:
    for channel in range(2):
        score=corr(start,count,lag,channel)
        checks.append(dict(window=label,channel=channel,correlation=score))
        assert score>.90,(label,channel,score,lag)
result=dict(source_frames=len(source)//2,decoded_frames=len(output)//2,delay_frames=lag,delay_ms=lag/48,extra_ms=(len(output)-len(source))/96,checks=checks)
(root/'aac-content-results.json').write_text(json.dumps(result,indent=2)+'\n')
print('PASS independent decoded first/middle/last stereo content',json.dumps(result))

# The pre-existing ffmpeg-produced AAC has negative-time priming/edit-list metadata.
# The device must preserve start=0 content without shifting or filling samples.
source_reference=samples('aac-source-independent.wav')
source_android=samples('aac-source-android.wav')
assert len(source_android)//2==144000
assert len(source_reference)>=len(source_android)
source_checks=[]
for start,count,label in [(0,1920,'primed-first40ms'),(72000,4800,'primed-middle100ms'),(142080,1920,'primed-last40ms')]:
    a=b=ab=0
    for n in range(start,start+count):
        x=source_reference[n*2];y=source_android[n*2];a+=x*x;b+=y*y;ab+=x*y
    score=ab/math.sqrt(a*b)
    assert score>.98,(label,score)
    source_checks.append(dict(window=label,correlation=score,alignment_frames=0))
(root/'aac-priming-results.json').write_text(json.dumps(source_checks,indent=2)+'\n')
print('PASS zero-start AAC priming independently decoded without sample shift',json.dumps(source_checks))
