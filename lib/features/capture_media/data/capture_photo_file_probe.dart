import 'dart:io';

Future<(int, int)?> readJpegDimensions(File file) async {
  RandomAccessFile? input;
  try {
    input = await file.open(mode: FileMode.read);
    final size = await input.length();
    final bytes = await input.read(size < 256 * 1024 ? size : 256 * 1024);
    if (bytes.length < 4 || bytes[0] != 0xff || bytes[1] != 0xd8) return null;
    var offset = 2;
    while (offset + 4 < bytes.length) {
      if (bytes[offset] != 0xff) {
        offset++;
        continue;
      }
      while (offset < bytes.length && bytes[offset] == 0xff) {
        offset++;
      }
      if (offset >= bytes.length) return null;
      final marker = bytes[offset++];
      if (marker == 0xd9 || marker == 0xda) return null;
      if (marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
      if (offset + 2 > bytes.length) return null;
      final segmentLength = (bytes[offset] << 8) | bytes[offset + 1];
      if (segmentLength < 2 || offset + segmentLength > bytes.length) {
        return null;
      }
      if (const {
            0xc0,
            0xc1,
            0xc2,
            0xc3,
            0xc5,
            0xc6,
            0xc7,
            0xc9,
            0xca,
            0xcb,
            0xcd,
            0xce,
            0xcf,
          }.contains(marker) &&
          segmentLength >= 7) {
        final height = (bytes[offset + 3] << 8) | bytes[offset + 4];
        final width = (bytes[offset + 5] << 8) | bytes[offset + 6];
        return width > 0 && height > 0 ? (width, height) : null;
      }
      offset += segmentLength;
    }
    return null;
  } on FileSystemException {
    return null;
  } finally {
    await input?.close();
  }
}
