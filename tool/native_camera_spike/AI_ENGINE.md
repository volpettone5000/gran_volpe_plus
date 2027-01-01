# Motore AI persone (spike 2.0)

## Condivisione nativa (010.5.0)

Le primitive pure Kotlin di tracking e scheduling AI sono condivise con Gran Volpe Plus tramite `packages/gran_volpe_camera/android/core`; Camera Lab continua a usarle come dipendenza Gradle. I detector Android, gli asset SSD/EfficientDet, MediaPipe/TFLite, preprocessing frame e lifecycle restano nel laboratorio. Gli asset non sono stati duplicati né spostati. Il plugin Flutter dichiara le configurazioni e le capacità, ma le operazioni d'inferenza restituiscono `NOT_IMPLEMENTED` finché CameraX e i detector non vengono esposti da un servizio nativo condiviso.

## Detector sperimentale 2.6-spike

La SSD MobileNet V1 resta la baseline e il valore predefinito. È disponibile come selezione persistente per il prossimo avvio anche EfficientDet-Lite0 INT8, tramite MediaPipe Tasks Vision 1.5.0 (CPU) e il modello locale `efficientdet_lite0_int8.tflite`. L'asset è il file ufficiale Google MediaPipe Object Detector: input RGB `1×320×320 uint8`, normalizzazione quantizzata scale `0.0078125`, zero point `127`; output ancore grezze `[1,19206,4]` e punteggi `[1,19206,90]`; il task runtime decodifica le ancore. La classe viene scelta dal nome incorporato `person`, non dall'indice di output SSD. Il modello è circa 4.60 MB, SHA-256 `0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb`.

Il model card LiteRT Community dichiara Apache-2.0 per il modello distribuito con gli artifact MediaPipe. Google AI Edge documenta EfficientDet-Lite0 INT8 a 320×320 e il runtime Object Detector; i suoi benchmark pubblicati su Pixel 6 sono 29.31 ms medi CPU e nessuna misura GPU per INT8. Non sono misure Redmi. Per selezionare il modello aprire **Impostazioni avanzate AI e audio**, scegliere il detector e salvare; il cambio si applica al prossimo avvio dell'app. Il default resta SSD.

Il replay storico contiene frame Y monocromatici, quindi non consente un confronto di accuratezza equivalente fra i due detector RGB. L'asset è incluso nel bundle locale e non viene scaricato a runtime. Le 30 foto RGB archiviate sono state controllate visivamente per la ground truth, ma non costituiscono un benchmark detector A/B sincronizzato: manca una registrazione di input RGB originali per entrambe le versioni. Il benchmark sul Redmi va completato con replay RGB locale e con lo stesso set di immagini.

## Aggiornamenti 2.2-spike

La superficie del traguardo resta disponibile durante la preview sia in CLASSICO sia in AI. In AI, `MotionOverlayView` fornisce l'interazione geometrica e `AiPersonOverlayView` visualizza l'evidenza del tracker; la configurazione viene condivisa tramite `detector.config.finishLine`. I tocchi sono disabilitati durante l'acquisizione e riabilitati nella finalizzazione di STOP. Gli estremi hanno un bersaglio touch di almeno 48 dp di diametro e il segmento è trascinabile.

La linea AI usa contorno scuro, colore ciano, marcatori gialli e una freccia verde triangolare con indicazioni PROVENIENZA/ARRIVO. La geometria si valida al rilascio e viene salvata solo se valida. Le osservazioni predette restano escluse dalla generazione di crossing.

Il riferimento inferiore conserva una finestra di sette altezze reali per traccia. Se l'altezza del box cambia oltre 1,8× rispetto alla mediana recente e il bottom salta oltre `max(0,14, 0,4 × altezza mediana)`, il frame resta disponibile per il tracking ma non aggiorna velocità, traiettoria o crossing. Il precedente riferimento stabile viene mantenuto; l'export marca punto originale, punto stabile e anomalia. L'intervallo tra i due campioni reali che delimitano il crossing resta distinto dall'istante di conferma. La soglia è pensata per salti improvvisi del box e non certifica che il box SSD rappresenti i piedi: l'accettazione va verificata su filmati Redmi.

La raccolta 2.1 e tutte le 20 foto sono state esaminate; le evidenze sul probabile doppio evento e il replay comparativo delle detection sono riportati in `dist/mission-010.4.11-report.md`. Il file 1486.jpg non era disponibile.

Aggiornamento audit: il file `GranVolpePlus_20261229_072832_2.1-spike.zip` è stato aggiunto successivamente e contiene `session.json` e 20 JPEG. L'ispezione del JSON e delle foto indica un probabile doppio evento sul primo passaggio; le evidenze e le cautele sono riportate nel rapporto missione. `1486.jpg` resta assente.

## Modello e licenze

Il modello incluso è TensorFlow Detection Model Zoo **SSD MobileNet V1, COCO, TFLite** (`ssd_mobilenet_v1.tflite`), scaricato dal [model card Kaggle di TensorFlow](https://www.kaggle.com/models/tensorflow/ssd-mobilenet-v1/tfLite). Il model card riporta Apache-2.0. Dimensione: 4,183,312 byte. SHA-256: `e4b118e5e4531945de2e659742c7c590f7536f8d0ed26d135abcfe83b4779d13`. L’asset è incluso nell’APK e non richiede rete al primo avvio.

Il runtime Android è TensorFlow Lite Interpreter `org.tensorflow:tensorflow-lite:2.17.0` (Apache-2.0), API compatibile con il percorso LiteRT Interpreter. LiteRT 2.5.0 è stato provato, ma il suo metadata Kotlin 2.4 non è compatibile con il plugin Android/Kotlin del progetto; perciò questa build usa l’artefatto Java TFLite 2.17.0. Il modello è una conversione TFLite del modello COCO SSD MobileNet V1; la mappa COCO ufficiale assegna `person` all’ID 1. Fonti: [documentazione Google AI Edge](https://developers.google.com/edge/mediapipe/solutions/vision/object_detector), [mappa COCO ufficiale](https://github.com/tensorflow/models/blob/master/research/object_detection/data/mscoco_label_map.pbtxt).

EfficientDet-Lite0 è leggero e documentato da Google AI Edge, ma in questa scelta i termini di redistribuzione dei pesi non risultavano altrettanto espliciti. I pesi YOLO nano variano per repository e checkpoint, perciò non sono stati scelti senza una licenza dei pesi verificabile. SSD MobileNet V1 è qui una baseline conservativa: la licenza dichiarata dal model card consente di proseguire con una revisione legale del modello prima di un rilascio commerciale. Conservare il model card e i termini associati alla precisa revisione scaricata nella verifica di rilascio.

## Configurazione e pipeline

Il runtime usa CPU con due thread. Input NHWC RGB `1x300x300x3`, uint8, con scale `1/128` e zero point `128`. Le uscite standard del modello sono box, classe, score e numero di risultati. Nel modello TFLite esatto incluso nell’APK, `TFLite_Detection_PostProcess:1` restituisce indici contigui zero-based: `person` è l’indice di output **0**. Il `category_id` della label map COCO è invece **1**. Le due costanti restano distinte nel codice. Si conserva l’indice di output 0 con confidence almeno 0.35. Il modello incorpora il post-processing SSD/NMS, quindi non viene aggiunta un’altra soppressione aggressiva.

`AiPersonDetector` implementa il contratto nativo `DetectionEngine`. La via live `submitPlanes` copia i piani CameraX YUV_420_888 rispettando separatamente row stride e pixel stride in NV21 VU: non conserva `ImageProxy`. Lavoro seriale limitato a un’inferenza; i frame che arrivano mentre il worker è occupato vengono scartati e contati. La frequenza richiesta è regolabile da 1 a 15 Hz e inizialmente vale 8 Hz. La conversione usa RGB BT.601 e letterbox nello spazio canonico della preview. Il campionamento sorgente usa la matrice affine CameraX verso l’ImageProxy nativo, senza applicare di nuovo rotazione/crop. Il padding viene rimosso prima di restituire box normalizzati nella preview.

La regressione locale usa i crop preview utente 02/10/14/24/26 come positivi e 06/08 come negativi. I file non sono inclusi nel repository: vanno copiati nell’external-files `ai-debug` del dispositivo per eseguire il test strumentale `AiPersonPipelineDiagnosticTest`. La variante debug ha una Activity diagnostica locale solo in `src/debug`; esporta input RGB 300x300 e stampa output grezzi. Non è presente nella release.

Il tracking conserva soltanto box, timestamp e ID sequenziali locali alla sessione. L’associazione iniziale usa IoU con soglia 0.12 e mantiene una traccia fino a 700 ms. Non usa volto, texture o embedding e non crea identità persistenti. È un prototipo geometrico: incroci e occlusioni possono scambiare o dividere ID.

## Prestazioni e limiti

Backend implementato: CPU LiteRT. Nessuna misura Redmi è disponibile in questa build; non dichiarare FPS, latenza o accuratezza di campo. ADB non è disponibile nell’ambiente corrente. Il formato del modello viene controllato all’inizializzazione; gli errori sono esposti tramite `lastError`. GPU/NPU e fallback accelerator non sono abilitati.

Il motore AI è collegato alla modalità operativa F e viene selezionato per impostazione iniziale; il pulsante MOTORE nella schermata operativa consente di passare al rilevatore CLASSICO. Le inferenze partono dalla copia YUV posseduta dal worker e non trattengono `ImageProxy`. L’overlay mostra box, ID temporaneo e confidence. È disponibile la scelta 3/5/8/10/15 inferenze/s con pressione prolungata sul pulsante motore. Le fotografie diagnostiche AI, le statistiche AI strutturate nell’export e i replay AI non sono ancora implementati. I test sintetici del tracker non dimostrano l’accuratezza del modello.

## Sostituzione modello

Per sostituire il modello, mettere il nuovo `.tflite` in `app/src/main/assets`, aggiornare nome/hash/licenza/dimensioni, verificare input NHWC uint8 300x300 e gli indici semantici delle uscite boxes/classes/scores/count, quindi aggiornare il decoder e i test. Non presumere che `person` abbia ID 0.

## Protocollo Redmi

Con consenso dell’operatore, verificare prima il seriale `K79HQGZ9CEBAGI9T`, modello/Android/ABI/SoC/memoria. Installare con `adb install -r` mantenendo dati e certificato. Avviare preview e sessioni offline consecutive, osservare FPS CameraX, inferenze/s, percentile p95, salti occupato, heap, STOP e export. Non acquisire foto ambientali senza consenso. Registrare separatamente dati camera e AI. Accettare risultati soltanto con immagini di prova lecite e valutazione manuale di persone piccole, bambini, parzialmente occluse e affiancate.

## Motore AI, tracking e traguardo — 2.1-spike

La variante 2.1-spike conserva il modello SSD MobileNet V1 COCO TFLite incluso nella 2.0, l'indice tensoriale `person = 0`, input UINT8 1x300x300x3, sampling YUV CameraX/letterbox verificati e backend CPU. Il motore AI è indipendente dal rilevatore classico; il classico resta selezionabile.

Il tracking AI è geometrico, temporaneo e senza biometria. Usa soglie create/maintain/candidate configurabili, associazione uno-a-uno ordinata per costo con predizione di velocità basata sui timestamp sorgente, stati tentative/confirmed/temporarily lost/terminated, mantenimento configurabile e storico traiettoria limitato. Le box deboli annidate sono soppresse soltanto quando risultano piccole e nettamente meno confidenti; non si applica una soppressione universale alle persone sovrapposte. Confidence, box e motivazioni sono esportati.

Il crossing usa il punto configurabile BOTTOM_CENTER (predefinito), LOWER_BODY oppure TORSO_ESTIMATE, la distanza con segno dalla linea A-B, la verifica sul segmento finito e `validSide` della geometria. Due osservazioni AI reali delimitano il crossing; il timestamp viene interpolato linearmente dai timestamp sensore e dalle distanze firmate. Gli intervalli lunghi e le tracce a confidence moderata diventano eventi da verificare. Una predizione non genera un evento. Può essere emesso un nuovo evento della stessa traccia dopo ritorno stabile sull'altro lato; non c'è cooldown globale.

Gli eventi AI riusano lo storico e lo scheduler JPEG della sessione: il timestamp crossing è il riferimento degli offset; per il profilo RAPIDO sono -200, -100, 0, +100 e +200 ms. Il salvataggio centrale ha priorità. La conferma audio locale usa ToneGenerator sullo stream musicale, rispettando il volume di sistema, e offre ON/OFF, livello relativo, prova e doppio bip separato. L'audio non cambia il timestamp.

L'export locale JSON/ZIP include riepilogo, configurazione, metriche aggregate, campioni limitati di detection, tracce, crossing, fotografie e parametri audio. Non contiene immagini AI 300x300. Le foto personali e i log del Redmi restano artefatti locali ignorati da Git.

### Limiti da mantenere espliciti

La prova Redmi 2.0 ha misurato circa 5,37 inferenze/s a 15 richieste/s, circa 139 ms di latenza media e falsi positivi/duplicati su scena vuota. Le soglie e il tracker 2.1 riducono i casi isolati, ma non dimostrano accuratezza podistica. Il campo può sovrastimare le persone; bambini, sovrapposizioni, occlusioni e cambio ID richiedono sequenze controllate. L'interpolazione non certifica precisione al millisecondo. Un nuovo collaudo umano di attraversamento non è stato eseguito.

### Collaudo rapido

1. Avviare modalità F, selezionare AI PERSONE, confermare la linea A-B e controllare il verso della freccia.
2. Usare scena vuota: verificare inizializzazione TFLite, CameraX, FPS, inferenze e assenza di eventi.
3. Per un collaudo umano autorizzato, attraversare il segmento in entrambi i versi e controllare traccia, timestamp, bip e fotografie nel relativo storico.
4. Premere STOP, poi avviare una seconda sessione. Verificare che un'inferenza pendente non sia accettata nella sessione nuova.
5. Esportare JSON e ZIP dal pannello Risultati in `Download/GranVolpePlus/`; gli export restano disponibili anche senza arrivi.
6. Non usare screenshot o foto ambientali nei test automatici; il test strumentale con persone richiede autorizzazione esplicita.

## 2.3 hybrid association and temporal history

The default keeps the previous geometric association and crossing-confirmation policy. Advanced diagnostics can select exact global one-to-one assignment, tentative history replay, and sparse visual association on downsampled CameraX Y. Sparse visual association stores at most 72 quarter-resolution frames, runs only inside existing AI person boxes, and uses consistent local block displacement to predict association. It does not update a crossing from prediction. Inference source timestamps remain the decision domain; completion timestamps are diagnostic only. Tentative-history recovery requires real observations on both sides, but replay on the real 2.2 export expanded 8 crossings to 15, so it remains disabled pending duplicate-resolution evidence.

An optional tight outlier guard compares the recent stable height and reference jump; it is off by default because it drops several replayed 2.2 events. Replay and synthetic tests are documented in `HYBRID_TRACKING_REPLAY.md`. The archived exports lack intermediate pixels, so visual flow cannot be validated from the 2.1/2.2 ZIPs.

## Missione 010.4.13 — audit del riferimento inferiore

Nel replay reale della sessione `52defc08-c4a8-49db-8a7b-244643fa5c52`, i JPEG centrali mostrano i piedi prima della striscia nera in tutti e sette i crossing esportati. La proiezione della linea A–B nei JPEG è coerente con la striscia. Il punto del crossing deriva invece da BOTTOM_CENTER del box AI, il cui bordo inferiore può estendersi oltre i piedi. Nel caso 7 il punto cade matematicamente sul segmento finito ma il passaggio visibile è laterale e lontano dalla linea a terra.

Non è stato promosso un percentile fisso del box: l’archivio non contiene ground truth dei piedi frame per frame e non prova che tale riferimento preservi i tempi dei passaggi veri. Per l’esperimento su Y, tempi, coordinate e limiti di ricostruzione vedere `dist/mission-010.4.13-report.md` e `REPLAY_2.4.md`. La stima visiva resta uno strumento offline: il runtime conserva il riferimento geometrico selezionabile e il crossing non è stato ricalibrato sulla base di proxy non annotati.

## Camera Lab 2.7 validation status

The production tracker is shared by live capture and ReplayLab through `AiPersonTrackingCore`. `TRACKING DUE STADI · H` enables `byteTrackTwoStageEnabled` while retaining the same core and is an explicit experimental option; the default remains standard. The scheduler selector currently exposes `LEGACY 2.6` and `RATE GATE SU FRAME ACCETTATI`. Legacy retains the prior busy-attempt timestamp behavior for reproduction; accepted-only updates `lastAcceptedNs` only after a worker slot is acquired. The bounded `LatestFrameSlot` primitive is covered by JVM tests but is not yet connected to the camera submission worker. No throughput gain is claimed from that primitive.

The existing `ai_inputs.bin` remains a model-specific tensor recording (legacy 300x300 RGB bytes), not a common source-image replay. Do not compare detector accuracy from that file: the EfficientDet path uses a 320x320 input and the tensor coordinates are already detector-specific. A future common-RGB recording contract must preserve source geometry and must be sampled independently of detector completion.
# Replay colore comparativo 16B

La registrazione diagnostica colore usa un flusso I420 versionato a 320×180 (86.400 byte/frame), campionato dall’ImageProxy prima del preprocessing specifico dei modelli. Il replay Y resta compatibile e continua a 30 FPS quando il recorder è attivo. Entrambe le sorgenti mantengono sessionId, frameId e timestamp sensore; i record I420 verificano CRC32 in lettura. Il recorder usa code e pool bounded e non trattiene ImageProxy.

`ReplayComparativeRunner` esegue offline sul dispositivo i modelli SSD MobileNet V1 ed EfficientDet-Lite0 INT8 con preprocessing/decoder di produzione, poi invia le stesse detection a tracker STANDARD e H. Genera output per `same_frames` e `simulated_live`; quest’ultima usa array di `cycleNs` misurati sul Redmi nei trace 16A ed è una simulazione, non un benchmark fisico.

Limiti e procedura sono descritti in [mission-010.4.16B-report.md](../../dist/mission-010.4.16B-report.md). Il renderer MP4 locale è `scripts/render_replay_16b.py`.

La missione 010.4.17 ha installato il package diagnostico separato e completato SSD/EfficientDet × STANDARD/H su 1.794 frame umani a 320×180, sia `same_frames` sia simulazione latest-frame con cicli Redmi 16A. EfficientDet ha abbinato 10/10 passaggi annotati in questo set nelle quattro configurazioni; SSD ha avuto più crossing incerti e mancati. Il replay downscaled non è pixel-equivalente ai frame CameraX 1280×720: la fedeltà misura 66,67% di accordo sulla presenza persona e IoU mediana 0,933 per i box accoppiati. Si tratta di una singola scena, non di una misura generalizzabile. Report e artefatti: [missione 010.4.17](../../dist/mission-010.4.17/mission-010.4.17-report.md).

## 010.5.1B — shared EfficientDet implementation

`EfficientDetLite0Engine` now lives in `packages/gran_volpe_camera/android/core` and is consumed by both Camera Lab's `AiPersonDetector` and the Flutter CameraX plugin. The single model asset is packaged in the shared Android library at `android/core/src/main/assets/efficientdet_lite0_int8.tflite`; its size remains 4,602,795 bytes and SHA-256 remains `0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb`. The model card's Apache-2.0 notice is retained here. The runtime remains MediaPipe Tasks Vision 1.5.0 on CPU and applies the same category-name `person` filter, score threshold 0.20, and maximum 30 detections.

The plugin requests 15 Hz and uses `LatestFrameSlot` from the shared core: one running inference and at most one independently copied pending YUV frame, replaced by the newest accepted frame. Its CameraX analyzer copies YUV_420_888 planes using their individual row and pixel strides, then closes `ImageProxy`; the worker converts to RGB, letterboxes in canonical PreviewView coordinates, and maps samples through CameraX's `NORMALIZED_PREVIEW_TO_IMAGE_V3` transform. No pixels or tensor cross a Flutter channel. Camera Lab continues to use its existing NV21 copy and transform sampler, then calls the same shared detector adapter. The byte-copy mechanics therefore differ while the model, detector options, output person mapping, and tracker core are shared. Profile runs on the Redmi show that optimized preprocessing gets near 10 inferences/s but remains slightly below target; the analyzer callback also remains below the 29–30 FPS objective. See `dist/mission-010.5.1B-report.md` for exact measurements.

The Flutter plugin defaults to H (the Camera Lab trial preset's two-stage BYTETrack option), exposes STANDARD/H selection, and reuses the same `AiPersonTrackingCore` defaults and line/crossing rules. It does not import photos, audio, replay recording, or Camera Lab UI behavior. Crossing events carry the raw source sensor timestamp, interpolated crossing timestamp, separate confirmation sensor timestamp, and `ANDROID_SENSOR_UNKNOWN`; no UTC estimate is made. Event delivery is gated by the active session and de-duplicated by session sequence. Stop clears pending frames and rejects later callbacks.

MediaPipe Tasks Vision 1.5.0 declares API 28. Gran Volpe Plus's minSdk remains the existing Flutter value (24). The app manifest has a narrowly scoped `tools:overrideLibrary` for MediaPipe vision/core; the plugin loads the detector only on API 28+, while CameraX can remain available below that API. The Redmi used for this mission is API 35. This compatibility guard does not change the app's Android floor.
