package com.societix.migration.source;

import java.io.FilterReader;
import java.io.IOException;
import java.io.PushbackReader;
import java.io.Reader;

/**
 * Removes numeric character references to control characters, such as Tally's {@code &#4;} before
 * {@code Primary}. XML 1.0 forbids them, so a strict parser would otherwise reject the whole export.
 * Tab, line feed and carriage return references are kept.
 */
final class ControlReferenceFilter extends FilterReader {

    private static final int LOOKAHEAD = 8;
    private final PushbackReader source;

    ControlReferenceFilter(Reader in) {
        this(new PushbackReader(new java.io.BufferedReader(in), LOOKAHEAD));
    }

    private ControlReferenceFilter(PushbackReader in) {
        super(in);
        this.source = in;
    }

    @Override
    public int read() throws IOException {
        while (true) {
            int c = source.read();
            if (c != '&') {
                return c;
            }
            char[] ahead = new char[LOOKAHEAD];
            int n = 0;
            while (n < LOOKAHEAD) {
                int next = source.read();
                if (next < 0) {
                    break;
                }
                ahead[n++] = (char) next;
                if (next == ';' || next == '<' || next == '&') {
                    break;
                }
            }
            if (n > 0 && isControlReference(ahead, n)) {
                int end = indexOf(ahead, n, ';');
                if (end + 1 < n) {
                    source.unread(ahead, end + 1, n - end - 1);
                }
                continue;
            }
            if (n > 0) {
                source.unread(ahead, 0, n);
            }
            return c;
        }
    }

    @Override
    public int read(char[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        int count = 0;
        while (count < length) {
            int c = read();
            if (c < 0) {
                return count == 0 ? -1 : count;
            }
            buffer[offset + count++] = (char) c;
            if (!source.ready()) {
                break;
            }
        }
        return count;
    }

    private static boolean isControlReference(char[] ahead, int n) {
        if (n < 3 || ahead[0] != '#') {
            return false;
        }
        int end = indexOf(ahead, n, ';');
        if (end < 2) {
            return false;
        }
        boolean hex = ahead[1] == 'x' || ahead[1] == 'X';
        String digits = new String(ahead, hex ? 2 : 1, end - (hex ? 2 : 1));
        if (digits.isEmpty()) {
            return false;
        }
        int value;
        try {
            value = Integer.parseInt(digits, hex ? 16 : 10);
        } catch (NumberFormatException notNumeric) {
            return false;
        }
        return value < 0x20 && value != 0x9 && value != 0xA && value != 0xD;
    }

    private static int indexOf(char[] chars, int n, char wanted) {
        for (int i = 0; i < n; i++) {
            if (chars[i] == wanted) {
                return i;
            }
        }
        return -1;
    }
}
