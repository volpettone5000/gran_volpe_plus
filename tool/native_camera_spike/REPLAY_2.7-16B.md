# Replay 2.7-16B

## Formato

I420 version 1, 320×180, 86.400 byte/frame. Il campionamento colore è indipendente dal detector; la sorgente Y continua a 30 FPS quando il recorder è abilitato. Metadata e payload colore sono scritti in coda bounded e validati con CRC32. Gli archive Y preesistenti restano leggibili dagli strumenti precedenti.

## Replay

Nel pannello Risultati usa **CONFRONTO AI OFFLINE · 4 VARIANTI**. Il runner Android carica un frame colore alla volta, inferisce con i modelli di produzione SSD MobileNet V1 ed EfficientDet-Lite0 INT8, quindi passa la stessa lista di detection ai tracker STANDARD e H.

`same_frames` processa tutti i frame colore. `simulated_live` usa latest-frame e distribuzioni complete `cycleNs` dai trace reali 16A. Questa modalità è una simulazione temporale. CSV e report sono nella directory `comparison` dell’export.

## Video sul PC

```powershell
python scripts/render_replay_16b.py <cartella-replay> --out <cartella-video> --ffmpeg <percorso-ffmpeg.exe>
```

FFmpeg deve poter essere eseguito dal processo PowerShell. I video sono H.264 `yuv420p` e seguono la rotazione registrata. Per sorgente portrait (90/270°): originale 180×320, confronti affiancati 360×320 e matrice quattro varianti 360×640; per sorgente landscape restano 320×180, 640×180 e 640×360. Verificare codec, durata, dimensioni e rotazione con FFprobe dopo ogni render.

Per spazio, misure e limiti vedere [il report 16B](../../dist/mission-010.4.16B-report.md).

## Chiusura 2.7-spike (16C)

La registrazione colore usa scadenze cumulative monotone. Il primo frame disponibile soddisfa la prima scadenza; ogni frame CameraX successivo può soddisfarne al massimo una. Scadenze trascorse senza un frame vengono contate in `colorDeadlinesMissed` e non generano frame duplicati. `manifest.json` distingue frame CameraX disponibili, eleggibili, saltati dal piano, scritti, persi per backpressure e persi per errore di copia; i contatori Y sono separati.

Il preset operativo 16C usa I420 320x180 a 15/s e Y 320x180 a ogni frame CameraX. Questa resta la risoluzione di replay compatibile; 640x360 non è stata adottata senza una misura comparativa affidabile. In Results, **ESPORTA COLLAUDO COMPLETO** verifica il manifest/hash di ogni file, scrive sessione, configurazione, replay e foto in un singolo ZIP, quindi rilegge l'archivio e confronta dimensioni e SHA-256 prima di dichiarare successo.

I report 16C devono separare benchmark live, replay `same_frames` e replay `simulated_live`. I quattro casi SSD/EfficientDet × STANDARD/H usano la stessa registrazione colore. I video derivati devono mantenere i timestamp sorgente, la rotazione portrait/landscape registrata e superare il controllo FFprobe.
