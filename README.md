# gran_volpe_plus

A new Flutter project.

## Native camera integration (010.5.0)

The first local Flutter integration lives in [`packages/gran_volpe_camera`](packages/gran_volpe_camera) and shares its Android Kotlin core with the independent Camera Lab app. A debug-only diagnostics screen exercises the typed Flutter/Kotlin bridge with explicitly simulated events. CameraX operations remain `NOT_IMPLEMENTED` in the plugin until the native lifecycle is extracted. See the [integration architecture](tool/native_camera_spike/FLUTTER_INTEGRATION.md) and [mission report](dist/mission-010.5.0-report.md) for boundaries, timestamp policy, validation, and remaining work.

## Sviluppo Web con origine stabile

Per mantenere gli stessi dati SQLite Web tra un avvio e l'altro, usa sempre
l'origine `http://localhost:8082`. IndexedDB separa i dati per origine: non
alternare `localhost` e `127.0.0.1` o porte diverse. I dati salvati sulle
origini usate in precedenza non vengono cancellati né trasferiti.

### Avvio da VS Code

Seleziona la configurazione **Gran Volpe Plus (Chrome localhost:8082)** nel
pannello Run and Debug e avviala.

### Avvio da terminale

```sh
flutter run -d chrome --web-hostname localhost --web-port 8082
```

Per riavviare l'app, arresta completamente Flutter con `Ctrl+C` e ripeti la
stessa configurazione o lo stesso comando. Se la porta 8082 è occupata, libera
la porta e riprova: non usare una porta diversa, altrimenti il browser vedrà
un'altra origine e un archivio IndexedDB distinto.

Questa configurazione riguarda solo l'avvio Web; non modifica l'avvio Android.

## Associazione locale tra dispositivi Android

Apri **Connessione dispositivi** dalla schermata iniziale. Sul telefono host
inserisci il suo IPv4 Wi-Fi e avvia la sessione; il client deve essere connesso
alla stessa rete e scansionare il QR dall'app. Prima dell'associazione, confronta
il codice mostrato su entrambi i telefoni: l'host deve accettare esplicitamente
ogni richiesta. Il QR scade dopo due minuti e il pairing usa HTTPS con certificate
pinning. Il pairing locale non è supportato sul Web.
Durante una sessione host Android, finché la schermata resta in primo piano,
l'app impedisce lo standby automatico dello schermo; il blocco manuale o la
terminazione del processo non sono impediti né garantiscono la continuità del
server.

## Getting Started

This project is a starting point for a Flutter application.

A few resources to get you started if this is your first Flutter project:

- [Learn Flutter](https://docs.flutter.dev/get-started/learn-flutter)
- [Write your first Flutter app](https://docs.flutter.dev/get-started/codelab)
- [Flutter learning resources](https://docs.flutter.dev/reference/learning-resources)

For help getting started with Flutter development, view the
[online documentation](https://docs.flutter.dev/), which offers tutorials,
samples, guidance on mobile development, and a full API reference.

## Camera Lab 2.4 replay and foot-reference experiment

The stand-alone Android camera lab is at `tool/native_camera_spike`, release `2.4-spike` (versionCode 18). The real replay comparison of local Y segmentation, connected components, temporal median and MAD outlier filtering, plus MP4 diagnostics and Redmi results, is documented in [the 010.4.13 report](dist/mission-010.4.13-report.md) and [the 2.4 replay guide](tool/native_camera_spike/REPLAY_2.4.md). The optional bounded Y/RGB recorder and PC Gradle/JVM replay workflow are described in [REPLAY_2.3.1.md](tool/native_camera_spike/REPLAY_2.3.1.md).
