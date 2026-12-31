#!/usr/bin/env python3
"""Render 16B I420 replay and synchronized four-way comparison using local FFmpeg."""
import argparse, csv, json, pathlib, shutil, struct, subprocess, tempfile, zlib

W, H = 320, 180
FONT={'0':0b111101101101111,'1':0b010110010010111,'2':0b111001111100111,'3':0b111001111001111,'4':0b101101111001001,'5':0b111100111001111,'6':0b111100111101111,'7':0b111001001001001,'8':0b111101111101111,'9':0b111101111001111,'.':0b000000000000010,'F':0b111100111100100,'T':0b111010010010010,'C':0b111100100100111}

def read_i420(path, raw):
    with path.open('rb') as f:
        magic, version, w, h, pixel = struct.unpack('>5i', f.read(20))
        if (magic, version, w, h, pixel) != (0x47564346, 1, W, H, 1): raise ValueError('unsupported I420 replay header')
        index=0
        while True:
            pair=f.read(2)
            if not pair: return
            if len(pair)!=2: raise ValueError('truncated UTF length')
            n=struct.unpack('>H',pair)[0];sid=f.read(n).decode('utf-8')
            fixed=f.read(61)
            if len(fixed)!=61: raise ValueError('truncated metadata')
            frame_id,ts,elapsed=struct.unpack('>3q',fixed[:24]); rotation=struct.unpack('>i',fixed[40:44])[0];has_transform=fixed[-1]
            if has_transform: f.read(24)
            hdr=f.read(8)
            if len(hdr)!=8: raise ValueError('truncated payload header')
            size,crc=struct.unpack('>2I',hdr);payload=f.read(size)
            if len(payload)!=size: raise ValueError('truncated I420 payload')
            if zlib.crc32(payload)&0xffffffff != crc: raise ValueError(f'CRC32 mismatch at color frame {frame_id}')
            raw.write(payload);yield index,frame_id,ts,sid,rotation;index+=1

def rect(buf,x1,y1,x2,y2,rgba):
    x1=max(0,min(W-1,x1));x2=max(0,min(W-1,x2));y1=max(0,min(H-1,y1));y2=max(0,min(H-1,y2))
    if x2<x1 or y2<y1:return
    for x in range(x1,x2+1):
        for y in (y1,y2):
            i=(y*W+x)*4;buf[i:i+4]=rgba
    for y in range(y1,y2+1):
        for x in (x1,x2):
            i=(y*W+x)*4;buf[i:i+4]=rgba

def label(buf,x,y,text,rgba,scale=1):
    for ch in text:
        bits=FONT.get(ch)
        if bits is not None:
            for gy in range(5):
                for gx in range(3):
                    if bits & (1 << (14-(gy*3+gx))):
                        for sy in range(scale):
                            for sx in range(scale):
                                xx=x+gx*scale+sx;yy=y+gy*scale+sy
                                if 0<=xx<W and 0<=yy<H:
                                    i=(yy*W+xx)*4;buf[i:i+4]=rgba
        x+=4*scale

def main():
    ap=argparse.ArgumentParser();ap.add_argument('recording',type=pathlib.Path);ap.add_argument('--out',type=pathlib.Path);ap.add_argument('--ffmpeg',default='ffmpeg')
    a=ap.parse_args();ff=str(pathlib.Path(a.ffmpeg).resolve()) if pathlib.Path(a.ffmpeg).is_file() else shutil.which(a.ffmpeg)
    if not ff:raise SystemExit('FFmpeg non trovato nel PATH')
    rec=a.recording.resolve();out=(a.out or rec/'videos').resolve();out.mkdir(parents=True,exist_ok=True);comp=rec/'comparison'
    manifest=json.loads((rec/'manifest.json').read_text(encoding='utf-8'))
    with tempfile.TemporaryDirectory(prefix='replay16b-') as td:
        td=pathlib.Path(td);rawpath=td/'source.i420'
        with rawpath.open('wb') as raw:rows=list(read_i420(rec/'frames_color_i420.bin',raw))
        if not rows: raise ValueError('empty color replay')
        rotations={row[4] for row in rows}
        if len(rotations)!=1: raise ValueError(f'rotation changes inside replay: {rotations}')
        rotation=rotations.pop()
        source_ts=[row[2] for row in rows]; first_ts=source_ts[0]
        # Use timestamped one-frame rawvideo segments. This preserves the
        # CameraX sensor timestamp spacing without oversized setpts expressions.
        chunk_dir=td/'timestamped-frames';chunk_dir.mkdir()
        delta_ns=[source_ts[i+1]-source_ts[i] for i in range(len(source_ts)-1)]
        last_duration=(sorted(delta_ns)[len(delta_ns)//2] if delta_ns else 33_333_333)/1e9
        def raw_frames(path,bytes_per_frame):
            with path.open('rb') as f:
                for _ in rows:
                    frame=f.read(bytes_per_frame)
                    if len(frame)!=bytes_per_frame: raise ValueError(f'truncated raw frames: {path}')
                    yield frame
        def write_concat(path,frames,pixel_format,bytes_per_frame):
            lines=['ffconcat version 1.0']
            for i,frame in enumerate(frames):
                part=chunk_dir/f'{path.stem}-{i:05d}.raw';part.write_bytes(frame)
                duration=(source_ts[i+1]-source_ts[i])/1e9 if i+1<len(source_ts) else last_duration
                lines.extend((f"file '{part.as_posix()}'",'option f rawvideo',f'option video_size {W}x{H}',f'option pixel_format {pixel_format}','option framerate 30',f'duration {duration:.9f}'))
            path.write_text('\n'.join(lines)+'\n',encoding='utf-8')
        source_concat=td/'source.ffconcat'
        write_concat(source_concat,raw_frames(rawpath,W*H*3//2),'yuv420p',W*H*3//2)
        detections=list(csv.DictReader((comp/'detections.csv').open(encoding='utf-8-sig',newline='')))
        tracks=list(csv.DictReader((comp/'tracks.csv').open(encoding='utf-8-sig',newline='')))
        config=json.loads((rec/'configuration.json').read_text(encoding='utf-8'));g=config['geometry'];a0=g['finishLineA'];b0=g['finishLineB']
        ax,ay=int(a0[0]*W),int(a0[1]*H);bx,by=int(b0[0]*W),int(b0[1]*H)
        def overlay(model,tracker,mode,path):
            ds={};ts={}
            for r in detections:
                if r['model']==model and r['mode']==mode:ds.setdefault(int(r['frame_id']),[]).append(r)
            for r in tracks:
                if r['model']==model and r['tracker']==tracker and r['mode']==mode:ts.setdefault(int(r['frame_id']),[]).append(r)
            with path.open('wb') as f:
                start_ts=rows[0][2]
                for _,fid,frame_ts,_,_ in rows:
                    b=bytearray(W*H*4)
                    # The source finish line is shown on every frame; no crossing is inferred from another time.
                    dx=abs(bx-ax);sx=1 if ax<bx else -1;dy=-abs(by-ay);sy=1 if ay<by else -1;err=dx+dy;x=ax;y=ay
                    while True:
                        i=(y*W+x)*4;b[i:i+4]=bytes((255,210,0,220))
                        if x==bx and y==by:break
                        e2=2*err
                        if e2>=dy:err+=dy;x+=sx
                        if e2<=dx:err+=dx;y+=sy
                    label(b,4,25,f'F{fid}T{(frame_ts-start_ts)/1e9:.1f}',bytes((255,255,255,255)),1)
                    for r in ds.get(fid,[]):
                        x1=int(float(r['left'])*W);y1=int(float(r['top'])*H);x2=int(float(r['right'])*W);y2=int(float(r['bottom'])*H)
                        rect(b,x1,y1,x2,y2,bytes((30,230,60,220)));label(b,x1,max(0,y1-7),'C'+f"{float(r['confidence']):.2f}",bytes((30,255,80,255)),1)
                    for r in ts.get(fid,[]):
                        x1=int(float(r['left'])*W);y1=int(float(r['top'])*H);x2=int(float(r['right'])*W);y2=int(float(r['bottom'])*H)
                        rect(b,x1,y1,x2,y2,bytes((245,40,40,240)));label(b,x1,max(0,y1-7),'T'+str(r['track_id']),bytes((255,80,80,255)),1)
                    f.write(b)
        variants=[('SSD_MOBILENET_V1','STANDARD'),('SSD_MOBILENET_V1','H'),('EFFICIENTDET_LITE0_INT8','STANDARD'),('EFFICIENTDET_LITE0_INT8','H')]
        overlay_paths={}
        for m,t in variants:
            p=td/(m+'-'+t+'.rgba');overlay(m,t,'same_frames',p);overlay_paths[m,t]=p
        overlay_concats={}
        for key,p in overlay_paths.items():
            c=td/(p.stem+'.ffconcat');write_concat(c,raw_frames(p,W*H*4),'rgba',W*H*4);overlay_concats[key]=c
        def render(panels,filename):
            n=len(panels);cmd=[ff,'-hide_banner','-loglevel','error','-y']
            for _ in panels:cmd+=['-f','concat','-safe','0','-i',str(source_concat)]
            for m,t in panels:cmd+=['-f','concat','-safe','0','-i',str(overlay_concats[m,t])]
            chain=[]
            for i in range(n*2): chain.append(f'[{i}:v]settb=AVTB[s{i}]')
            for i,(m,t) in enumerate(panels):
                chain.append(f"[s{i}][s{n+i}]overlay=shortest=1[tmp{i}]")
                chain.append(f"[tmp{i}]drawtext=fontfile='C\\:/Windows/Fonts/arial.ttf':text='{m} / {t} / same frames':x=4:y=3:fontsize=9:fontcolor=white:box=1:boxcolor=black@0.7[lab{i}]")
                rotate={90:'transpose=clock',270:'transpose=cclock',180:'hflip,vflip'}.get(rotation,'null')
                chain.append(f'[lab{i}]{rotate}[v{i}]')
            if n==1:chain.append('[v0]null[vout]')
            elif n==2:chain.append('[v0][v1]hstack=inputs=2[vout]')
            else:chain.extend(['[v0][v1]hstack=inputs=2[top]','[v2][v3]hstack=inputs=2[bottom]','[top][bottom]vstack=inputs=2[vout]'])
            cmd+=['-filter_complex',';'.join(chain),'-map','[vout]','-fps_mode','vfr','-c:v','libx264','-preset','veryfast','-crf','20','-pix_fmt','yuv420p','-metadata:s:v:0','rotate=0',str(out/filename)]
            subprocess.run(cmd,check=True)
        render([variants[0]],'replay-colore-originale.mp4')
        render([variants[0],variants[2]],'confronto-detector.mp4')
        render([variants[0],variants[1]],'confronto-tracking.mp4')
        render(variants,'confronto-quattro-varianti.mp4')
    duration=(rows[-1][2]-rows[0][2])/1e9 if len(rows)>1 else 0
    print(f'Video scritti in {out}; {len(rows)} frame a timestamp sorgente variabile, durata sorgente {duration:.3f}s, rotazione applicata {rotation} gradi')

if __name__=='__main__':main()
