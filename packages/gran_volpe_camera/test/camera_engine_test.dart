import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gran_volpe_camera/gran_volpe_camera.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const methods = MethodChannel('camera-engine-test/methods');

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(methods, null);
  });

  test(
    'native operation reports NOT_IMPLEMENTED without claiming capture',
    () async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(methods, (call) async {
            if (call.method == 'start') {
              return {
                'status': 'NOT_IMPLEMENTED',
                'operation': 'start',
                'message': 'CameraX engine is not connected.',
              };
            }
            return null;
          });
      final engine = MethodChannelCameraEngine(
        methodChannel: methods,
        eventChannel: const EventChannel('camera-engine-test/events'),
      );

      final result = await engine.start();
      expect(result.status, CameraOperationStatus.notImplemented);
      expect(result.operation, 'start');
      expect(result.message, contains('not connected'));
    },
  );

  test('capability map keeps API compatibility separate from engine implementation', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
          methods,
          (call) async => {
            'apiLevel': 27,
            'minimumCameraApi': 28,
            'cameraFeaturePresent': true,
            'platformSupported': false,
            'engineImplementation': 'BRIDGE_ONLY',
            'preview': 'NOT_IMPLEMENTED',
            'liveDetection': 'NOT_IMPLEMENTED',
            'photoCapture': 'NOT_IMPLEMENTED',
          },
        );
    final engine = MethodChannelCameraEngine(
      methodChannel: methods,
      eventChannel: const EventChannel('camera-engine-test/events'),
    );

    final capabilities = await engine.getCapabilities();
    expect(capabilities?.apiLevel, 27);
    expect(capabilities?.platformSupported, isFalse);
    expect(capabilities?.liveDetection, 'NOT_IMPLEMENTED');
  });
}
