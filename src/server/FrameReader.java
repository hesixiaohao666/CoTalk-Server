package server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** NDJSON 的行长按 UTF-8 字节计算，不计入 CR、LF 或 CRLF。 */
final class FrameReader {
    static final class TooLarge extends IOException {}

    private final InputStream input;
    private final int limit;
    private final byte[] buffer = new byte[8192];
    private int position;
    private int end;
    private boolean skipLf;

    FrameReader(InputStream input, int avatarBytes) {
        this.input = input;
        // Base64 每三字节四字符，兼容每个斜杠都转义的旧端，另留 64 KiB 元数据。
        long avatarFrame = 8L * ((avatarBytes + 2L) / 3L) + 65536L;
        limit = (int) Math.min(Integer.MAX_VALUE - 8L, Math.max(4L << 20, avatarFrame));
    }

    String readLine() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(256);
        while (true) {
            if (position >= end) {
                end = input.read(buffer);
                position = 0;
                if (end < 0) {
                    return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
                }
                if (end == 0) continue;
            }
            if (skipLf) {
                skipLf = false;
                if (buffer[position] == '\n') {
                    position++;
                    continue;
                }
            }
            int start = position;
            while (position < end && buffer[position] != '\r' && buffer[position] != '\n') {
                position++;
            }
            int count = position - start;
            if (count > limit - line.size()) {
                throw new TooLarge();
            }
            line.write(buffer, start, count);
            if (position < end) {
                skipLf = buffer[position++] == '\r';
                return line.toString(StandardCharsets.UTF_8);
            }
        }
    }
}
