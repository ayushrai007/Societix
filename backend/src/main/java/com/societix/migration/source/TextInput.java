package com.societix.migration.source;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Opens source bytes as text: detects a UTF-8 or UTF-16 byte order mark, and caps the size read. */
final class TextInput {

    private TextInput() {
    }

    /**
     * Returns a strict reader (malformed bytes fail instead of being replaced). Without a BOM, UTF-16
     * is recognised from a leading {@code <} encoded in two bytes; otherwise UTF-8 is assumed.
     */
    static Reader open(InputStream raw, long maxBytes) throws IOException {
        PushbackInputStream in = new PushbackInputStream(new LimitedInputStream(raw, maxBytes), 4);
        byte[] head = new byte[4];
        int read = in.readNBytes(head, 0, 4);
        Charset charset = StandardCharsets.UTF_8;
        int bom = 0;
        if (read >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB && (head[2] & 0xFF) == 0xBF) {
            bom = 3;
        } else if (read >= 2 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xFE) {
            charset = StandardCharsets.UTF_16LE;
            bom = 2;
        } else if (read >= 2 && (head[0] & 0xFF) == 0xFE && (head[1] & 0xFF) == 0xFF) {
            charset = StandardCharsets.UTF_16BE;
            bom = 2;
        } else if (read >= 2 && head[0] == '<' && head[1] == 0) {
            charset = StandardCharsets.UTF_16LE;
        } else if (read >= 2 && head[0] == 0 && head[1] == '<') {
            charset = StandardCharsets.UTF_16BE;
        }
        if (read > bom) {
            in.unread(head, bom, read - bom);
        }
        return new InputStreamReader(in, charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT));
    }

    static InputStream limited(InputStream raw, long maxBytes) {
        return new LimitedInputStream(raw, maxBytes);
    }

    /** Thrown when the input is larger than the configured cap. */
    static final class TooLargeException extends IOException {
        TooLargeException() {
            super("input exceeds the size limit");
        }
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private final long max;
        private long count;

        LimitedInputStream(InputStream in, long max) {
            super(in);
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        private void count(long n) throws TooLargeException {
            count += n;
            if (count > max) {
                throw new TooLargeException();
            }
        }
    }
}
