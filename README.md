# gran_volpe_plus

A new Flutter project.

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

## Getting Started

This project is a starting point for a Flutter application.

A few resources to get you started if this is your first Flutter project:

- [Learn Flutter](https://docs.flutter.dev/get-started/learn-flutter)
- [Write your first Flutter app](https://docs.flutter.dev/get-started/codelab)
- [Flutter learning resources](https://docs.flutter.dev/reference/learning-resources)

For help getting started with Flutter development, view the
[online documentation](https://docs.flutter.dev/), which offers tutorials,
samples, guidance on mobile development, and a full API reference.
