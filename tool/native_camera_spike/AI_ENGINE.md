# Motore AI persone (spike 2.0)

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
