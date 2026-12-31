#!/usr/bin/env python3
"""Rebuild quantitative replay summaries from device CSVs and immutable 16A traces."""
import argparse,csv,json,pathlib,struct

def frames(path):
    with path.open('rb') as f:
        if struct.unpack('>5i',f.read(20))!=(0x47564346,1,320,180,1):raise ValueError('bad color header')
        while True:
            z=f.read(2)
            if not z:return
            n=struct.unpack('>H',z)[0];sid=f.read(n).decode()
            fixed=f.read(61)
            if len(fixed)!=61:raise ValueError('short metadata')
            fid,ts,_=struct.unpack('>3q',fixed[:24])
            if fixed[-1]:f.read(24)
            size,crc=struct.unpack('>2I',f.read(8));f.seek(size,1)
            yield fid,ts,sid

def latest_plan(items,cycles):
    selected={};ci=0;gate=None;busy=-1;pending=None
    def cycle():
        nonlocal ci
        v=cycles[ci%len(cycles)];ci+=1;return v
    for fid,ts,_ in items:
        if gate is None:gate=ts
        if ts<gate:continue
        gate=ts+66_666_667
        while busy<=ts and pending is not None:
            pf,pt=pending;pending=None;lat=cycle();selected[pf]=lat;busy=max(busy,pt)+lat
        if busy<=ts:
            lat=cycle();selected[fid]=lat;busy=ts+lat
        else:pending=(fid,ts)
    while pending is not None:
        pf,pt=pending;pending=None;lat=cycle();selected[pf]=lat;busy=max(busy,pt)+lat
    return selected

def main():
    p=argparse.ArgumentParser();p.add_argument('recording',type=pathlib.Path);p.add_argument('--ssd-trace',type=pathlib.Path,required=True);p.add_argument('--efficient-trace',type=pathlib.Path,required=True);a=p.parse_args()
    r=a.recording.resolve();c=r/'comparison';items=list(frames(r/'frames_color_i420.bin'));n=len(items)
    detections=list(csv.DictReader((c/'detections.csv').open(encoding='utf-8-sig',newline='')))
    tracks=list(csv.DictReader((c/'tracks.csv').open(encoding='utf-8-sig',newline='')))
    crossings=list(csv.DictReader((c/'crossings.csv').open(encoding='utf-8-sig',newline='')))
    totals={'SSD_MOBILENET_V1':(42_466,69_750,a.ssd_trace),'EFFICIENTDET_LITE0_INT8':(96_456,114_350,a.efficient_trace)}
    plans={};summary=[];scheduler=[]
    for model,(same_total,live_total,trace_path) in totals.items():
        trace=json.loads(trace_path.read_text(encoding='utf-8'));cycles=[int(x['cycleNs']) for x in trace['records'] if int(x.get('cycleNs',0))>0]
        plan=latest_plan(items,cycles);plans[model]=plan
        same_ms=same_total if model=='SSD_MOBILENET_V1' else same_total-69_750
        live_ms=live_total-same_total if model=='SSD_MOBILENET_V1' else live_total-96_456
        person_by_mode={mode:sum(1 for d in detections if d['model']==model and d['mode']==mode and int(d['class_id'])==1) for mode in ('same_frames','simulated_live')}
        for mode,processed,elapsed in [('same_frames',n,same_ms),('simulated_live',len(plan),live_ms)]:
            for tracker in ('STANDARD','H'):
                ids={t['track_id'] for t in tracks if t['model']==model and t['tracker']==tracker and t['mode']==mode and t['track_id']}
                cs=[x for x in crossings if x['model']==model and x['tracker']==tracker and x['mode']==mode]
                summary.append([model,tracker,mode,n,processed,person_by_mode[mode],len(ids),len(cs),sum(x.get('uncertain','').lower()=='true' for x in cs),elapsed,'measured Redmi replay' if mode=='same_frames' else '16A latest-frame trace'])
        mean_cycle=int((same_ms*1_000_000)/max(n,1))
        for fid,ts,_ in items:
            scheduler.append([model,'same_frames',fid,ts,'true',mean_cycle,'measured_average_offline_run'])
            cyc=plan.get(fid);scheduler.append([model,'simulated_live',fid,ts,str(cyc is not None).lower(),cyc or 0,'16A latest-frame cycleNs'])
    with (c/'summary.csv').open('w',newline='',encoding='utf-8') as f:
        w=csv.writer(f);w.writerow(['model','tracker','mode','frames_available','frames_processed','person_class_candidates','tracks_created','crossings','crossings_uncertain','elapsed_ms','latency_profile']);w.writerows(summary)
    with (c/'scheduler.csv').open('w',newline='',encoding='utf-8') as f:
        w=csv.writer(f);w.writerow(['model','mode','frame_id','timestamp_ns','selected','cycle_ns','profile']);w.writerows(scheduler)
    report={'schemaVersion':1,'sourceSessionId':items[0][2] if items else None,'framesColorValidated':n,'offline':True,'sameFramesCycle':'measured aggregate mean per frame','simulatedLiveLatency':'full accepted cycleNs arrays from Redmi 16A','groundTruthAvailable':False,'accuracyClaims':False,'models':['SSD_MOBILENET_V1','EFFICIENTDET_LITE0_INT8'],'trackers':['STANDARD','H'],'modes':['same_frames','simulated_live']}
    (c/'report.json').write_text(json.dumps(report,indent=2),encoding='utf-8')
    print(f'finalized {n} frames; simulated selected '+', '.join(f'{m}={len(v)}' for m,v in plans.items()))

if __name__=='__main__':main()
