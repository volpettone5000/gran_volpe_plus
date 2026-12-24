import 'package:material_ui/material_ui.dart';

import 'camera_stream_spike/stream_spike_screen.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const CameraStreamSpikeApp());
}

class CameraStreamSpikeApp extends StatelessWidget {
  const CameraStreamSpikeApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'Camera stream spike',
    theme: ThemeData(colorSchemeSeed: Colors.teal, useMaterial3: true),
    home: const StreamSpikeScreen(),
  );
}
